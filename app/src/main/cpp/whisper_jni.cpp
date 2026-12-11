#include <jni.h>
#include <android/log.h>
#include <algorithm>
#include <atomic>
#include <cmath>
#include <string>
#include <vector>
#include "whisper.h"
#include "ggml-backend.h"

#define TAG "MasterClipWhisper"

static void logCb(enum ggml_log_level level, const char *text, void *) {
    if (level >= GGML_LOG_LEVEL_WARN) __android_log_print(ANDROID_LOG_INFO, "MasterClipW", "%s", text);
}

static std::string jstr(JNIEnv *env, jstring s) {
    if (!s) return {};
    const char *c = env->GetStringUTFChars(s, nullptr);
    std::string out = c ? c : "";
    if (c) env->ReleaseStringUTFChars(s, c);
    return out;
}

static const int RATE = 16000;

/** Set by Stop: running recognitions end at their next step instead of finishing their piece (up to 30 s). */
static std::atomic<bool> gAbort{false};
static bool abortCb(void *) { return gAbort.load(); }

/** A stretch of speech, in ms of the clip. */
struct Region { int64_t a, b; };

/**
 * Where people talk, from the Silero voice detector. Empty when there is no detector or it fails
 * ([ok] false) or when nobody talks ([ok] true).
 */
static std::vector<Region> speechRegions(const std::string &vadPath, const std::vector<float> &s, int threads, bool &ok) {
    ok = false;
    std::vector<Region> out;
    if (vadPath.empty()) return out;
    whisper_vad_context_params cp = whisper_vad_default_context_params();
    cp.n_threads = threads;
    cp.use_gpu = false;
    whisper_vad_context *vctx = whisper_vad_init_from_file_with_params(vadPath.c_str(), cp);
    if (!vctx) return out;
    whisper_vad_params vp = whisper_vad_default_params();
    // Gameplay and music under speech: a lower bar keeps quiet talk, padding keeps word starts.
    vp.threshold = 0.35f;
    vp.min_speech_duration_ms = 200;
    vp.min_silence_duration_ms = 300;
    vp.speech_pad_ms = 80;
    whisper_vad_segments *segs = whisper_vad_segments_from_samples(vctx, vp, s.data(), (int) s.size());
    if (segs) {
        ok = true;
        int n = whisper_vad_segments_n_segments(segs);
        for (int i = 0; i < n; i++) {
            // The detector reports centiseconds.
            int64_t a = (int64_t) std::lround(whisper_vad_segments_get_segment_t0(segs, i) * 10.0);
            int64_t b = (int64_t) std::lround(whisper_vad_segments_get_segment_t1(segs, i) * 10.0);
            if (b > a) out.push_back({a, b});
        }
        whisper_vad_free_segments(segs);
    }
    whisper_vad_free(vctx);
    return out;
}

/**
 * Spoken language. Hindi and Urdu sound the same and Hinglish is often guessed as English (or
 * something else entirely by the small models), so a real Hindi/Urdu share of the vote means Hindi:
 * written in Devanagari, which the app turns into Roman Hinglish. "lang\tconfidence".
 */
static std::string detectLanguage(whisper_context *ctx, const std::vector<float> &samples, int threads, float &conf) {
    conf = 0;
    if (samples.size() < RATE / 2) return "";
    if (whisper_pcm_to_mel(ctx, samples.data(), (int) samples.size(), threads) != 0) return "";
    std::vector<float> probs(whisper_lang_max_id() + 1, 0.0f);
    int top = whisper_lang_auto_detect(ctx, 0, threads, probs.data());
    if (top < 0) return "";
    float hindi = probs[whisper_lang_id("hi")] + probs[whisper_lang_id("ur")];
    std::string lang = whisper_lang_str(top);
    conf = probs[top];
    __android_log_print(ANDROID_LOG_INFO, TAG, "language guess %s %.2f, hi+ur %.2f", lang.c_str(), conf, hindi);
    if (lang == "ur" || hindi >= 0.15f) { conf = std::max(conf, hindi); return "hi"; }
    return lang;
}

/** The speech, glued together (at most 30 s), for finding the language without music or silence in the way. */
static std::vector<float> speechSample(const std::vector<float> &s, const std::vector<Region> &regions) {
    if (regions.empty()) return std::vector<float>(s.begin(), s.begin() + std::min(s.size(), (size_t) RATE * 30));
    std::vector<float> out;
    for (auto &r : regions) {
        size_t a = (size_t) std::min<int64_t>(r.a * RATE / 1000, s.size());
        size_t b = (size_t) std::min<int64_t>(r.b * RATE / 1000, s.size());
        out.insert(out.end(), s.begin() + a, s.begin() + b);
        if (out.size() >= (size_t) RATE * 30) { out.resize(RATE * 30); break; }
    }
    return out;
}

/**
 * Pieces of the clip to recognise one at a time: speech close together (gaps under 1.5 s) shares
 * a piece of up to 28 s. Long breaks (music, silence) are left out, and the sound is never cut up
 * and glued: glued sound sends whisper into loops ("aapko aapko aapko ...") on real streams.
 */
static std::vector<Region> windows(const std::vector<Region> &regions, int64_t totalMs) {
    std::vector<Region> out;
    for (auto &r : regions) {
        if (!out.empty() && r.a - out.back().b <= 1500 && r.b - out.back().a <= 28000) out.back().b = r.b;
        else out.push_back(r);
    }
    for (auto &w : out) { w.a = std::max<int64_t>(0, w.a - 200); w.b = std::min<int64_t>(totalMs, w.b + 200); }
    return out;
}

struct TimedWord { int64_t t0, t1; std::string text; };

/**
 * DTW (matching each token to the sound through the model's attention) marks a word this long after
 * it starts to be heard: about 260 ms on speech with known word times (base, small and Hinglish
 * models), about 100 ms on game audio compared with a larger model. This sits between the two.
 * Whisper's own token times were typically 0.5 s or more off.
 */
static const int64_t DTW_LEAD_MS = 200;

/** Recognises samples [fromMs, toMs) and adds whole words (built from whisper's tokens) to [words]. */
static bool decode(whisper_context *ctx, const whisper_full_params &wp, const std::vector<float> &s,
                   int64_t fromMs, int64_t toMs, std::vector<TimedWord> &words) {
    size_t a = (size_t) std::min<int64_t>(fromMs * RATE / 1000, s.size());
    size_t b = (size_t) std::min<int64_t>(toMs * RATE / 1000, s.size());
    if (b <= a + RATE / 10) return true;
    if (whisper_full(ctx, wp, s.data() + a, (int) (b - a)) != 0) return false;
    const whisper_token eot = whisper_token_eot(ctx);
    int segs = whisper_full_n_segments(ctx);
    for (int i = 0; i < segs; i++) {
        TimedWord cur{-1, -1, ""};
        auto flush = [&]() {
            if (!cur.text.empty()) {
                // Words never go back in time.
                if (!words.empty()) cur.t0 = std::max(cur.t0, words.back().t0 + 1);
                cur.t1 = std::max(cur.t1, cur.t0 + 120);
                words.push_back(cur);
            }
            cur = {-1, -1, ""};
        };
        int nt = whisper_full_n_tokens(ctx, i);
        for (int k = 0; k < nt; k++) {
            if (whisper_full_get_token_id(ctx, i, k) >= eot) continue; // timestamps and other special tokens
            const char *t = whisper_full_get_token_text(ctx, i, k);
            if (!t || !*t) continue;
            // A token starting with a space starts a new word. Hindi letters can span two tokens: the
            // bytes are joined first, so a letter is never cut in half.
            if (t[0] == ' ' && !cur.text.empty()) flush();
            const whisper_token_data data = whisper_full_get_token_data(ctx, i, k);
            int64_t t0 = data.t0 * 10 + fromMs;
            int64_t t1 = data.t1 * 10 + fromMs;
            if (data.t_dtw >= 0) {
                t0 = std::max(fromMs, data.t_dtw * 10 + fromMs - DTW_LEAD_MS);
                t1 = data.t_dtw * 10 + fromMs;
            }
            if (cur.t0 < 0) cur.t0 = t0;
            cur.t1 = std::max(cur.t1, t1);
            cur.text += t;
        }
        flush();
    }
    return true;
}

extern "C" {

JNIEXPORT jlong JNICALL
Java_com_anintellectualcompany_masterclip_engine_WhisperLib_init(JNIEnv *env, jobject, jstring path, jstring libDir,
                                                                jboolean smallModel) {
#ifdef GGML_BACKEND_DL
    std::string d = jstr(env, libDir);
    ggml_backend_load_all_from_path(d.c_str());
#endif
    std::string p = jstr(env, path);
    whisper_log_set(logCb, nullptr);
    whisper_context_params cp = whisper_context_default_params();
    cp.use_gpu = false;
    cp.flash_attn = true;
    // Word times come from DTW, so each caption shows when its word is said.
    cp.dtw_token_timestamps = true;
    cp.dtw_aheads_preset = smallModel ? WHISPER_AHEADS_SMALL : WHISPER_AHEADS_BASE;
    whisper_context *ctx = whisper_init_from_file_with_params(p.c_str(), cp);
    __android_log_print(ANDROID_LOG_INFO, "MasterClip", "whisper system: %s", whisper_print_system_info());
    return reinterpret_cast<jlong>(ctx);
}

JNIEXPORT void JNICALL
Java_com_anintellectualcompany_masterclip_engine_WhisperLib_abort(JNIEnv *, jobject, jboolean on) {
    gAbort.store(on == JNI_TRUE);
}

JNIEXPORT void JNICALL
Java_com_anintellectualcompany_masterclip_engine_WhisperLib_free(JNIEnv *, jobject, jlong h) {
    if (h) whisper_free(reinterpret_cast<whisper_context *>(h));
}

/** Only finds the spoken language (one pass over up to 30 s of speech): "lang\tconfidence\n". */
JNIEXPORT jbyteArray JNICALL
Java_com_anintellectualcompany_masterclip_engine_WhisperLib_detect(JNIEnv *env, jobject, jlong h, jfloatArray pcm,
                                                                  jint threads, jstring vadModel) {
    auto *ctx = reinterpret_cast<whisper_context *>(h);
    if (!ctx) return nullptr;
    jsize n = env->GetArrayLength(pcm);
    std::vector<float> samples(n);
    env->GetFloatArrayRegion(pcm, 0, n, samples.data());
    bool vadOk = false;
    std::vector<Region> regions = speechRegions(jstr(env, vadModel), samples, threads, vadOk);
    float conf = 0;
    std::string lang = (vadOk && regions.empty()) ? "" : detectLanguage(ctx, speechSample(samples, regions), threads, conf);
    char buf[64];
    snprintf(buf, sizeof buf, "%s\t%.2f\n", lang.c_str(), conf);
    std::string out = buf;
    jbyteArray arr = env->NewByteArray((jsize) out.size());
    env->SetByteArrayRegion(arr, 0, (jsize) out.size(), reinterpret_cast<const jbyte *>(out.data()));
    return arr;
}

/**
 * Returns "lang\tconfidence\n", one "startMs\tendMs\ttext" line per word, then (with the voice
 * detector) one "vad\tstartMs\tendMs" line per stretch of speech; null on failure.
 * [lang] "auto" finds the language first. [vadModel] (may be empty) finds the speech, so word
 * times stay on the words instead of spreading over music and silence, and quiet parts are skipped.
 */
JNIEXPORT jbyteArray JNICALL
Java_com_anintellectualcompany_masterclip_engine_WhisperLib_run(JNIEnv *env, jobject, jlong h, jfloatArray pcm,
                                                               jstring lang, jstring prompt, jint threads,
                                                               jint beam, jstring vadModel) {
    auto *ctx = reinterpret_cast<whisper_context *>(h);
    if (!ctx) return nullptr;
    jsize n = env->GetArrayLength(pcm);
    std::vector<float> samples(n);
    env->GetFloatArrayRegion(pcm, 0, n, samples.data());
    std::string language = jstr(env, lang), initial = jstr(env, prompt), vad = jstr(env, vadModel);
    const int64_t totalMs = (int64_t) n * 1000 / RATE;

    bool vadOk = false;
    std::vector<Region> regions = speechRegions(vad, samples, threads, vadOk);
    if (vadOk && regions.empty()) {
        __android_log_print(ANDROID_LOG_INFO, TAG, "no speech found");
        std::string none = (language == "auto" ? std::string() : language) + "\t0\n";
        jbyteArray arr = env->NewByteArray((jsize) none.size());
        env->SetByteArrayRegion(arr, 0, (jsize) none.size(), reinterpret_cast<const jbyte *>(none.data()));
        return arr;
    }

    float conf = 1.0f;
    if (language.empty() || language == "auto") {
        language = detectLanguage(ctx, speechSample(samples, regions), threads, conf);
        if (language.empty()) { language = "auto"; conf = 0; }
    }
    if (language == "ur") language = "hi";

    whisper_full_params wp = whisper_full_default_params(beam > 1 ? WHISPER_SAMPLING_BEAM_SEARCH : WHISPER_SAMPLING_GREEDY);
    wp.beam_search.beam_size = std::max(1, (int) beam);
    wp.greedy.best_of = 1;
    wp.n_threads = threads;
    wp.language = language.c_str();
    wp.detect_language = false;
    wp.translate = false;
    wp.print_progress = false;
    wp.print_realtime = false;
    wp.print_timestamps = false;
    wp.print_special = false;
    wp.no_context = true;
    wp.token_timestamps = true;
    wp.suppress_blank = true;
    wp.suppress_nst = true; // no [Music] / (laughs) tokens
    // A window that loops or makes no sense is decoded again, a little looser.
    wp.temperature = 0.0f;
    wp.temperature_inc = 0.4f;
    wp.entropy_thold = 2.4f;
    wp.logprob_thold = -1.0f;
    wp.no_speech_thold = 0.6f;
    if (!initial.empty()) wp.initial_prompt = initial.c_str();
    wp.abort_callback = abortCb;
    wp.abort_callback_user_data = nullptr;

    std::vector<Region> pieces = vadOk ? windows(regions, totalMs) : std::vector<Region>{{0, totalMs}};
    __android_log_print(ANDROID_LOG_INFO, TAG, "transcribe language=%s beam=%d threads=%d samples=%d speech=%d pieces=%d",
                        wp.language, (int) beam, (int) threads, n, (int) regions.size(), (int) pieces.size());
    std::vector<TimedWord> words;
    for (auto &p : pieces) {
        if (gAbort.load()) return nullptr;
        if (!decode(ctx, wp, samples, p.a, p.b, words)) {
            __android_log_print(ANDROID_LOG_WARN, TAG, "whisper_full failed");
            return nullptr;
        }
    }
    whisper_print_timings(ctx);

    char head[64];
    snprintf(head, sizeof head, "\t%.2f\n", conf);
    std::string out = (language == "auto" ? std::string() : language) + head;
    for (auto &w : words) out += std::to_string(w.t0) + "\t" + std::to_string(w.t1) + "\t" + w.text + "\n";
    // Where the voice detector heard speech, so words can be kept inside it.
    for (auto &r : regions) out += "vad\t" + std::to_string(r.a) + "\t" + std::to_string(r.b) + "\n";
    jbyteArray arr = env->NewByteArray((jsize) out.size());
    env->SetByteArrayRegion(arr, 0, (jsize) out.size(), reinterpret_cast<const jbyte *>(out.data()));
    return arr;
}

}
