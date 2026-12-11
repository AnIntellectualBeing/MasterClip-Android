package com.anintellectualcompany.masterclip.engine

import android.app.ActivityManager
import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.os.Build
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import kotlin.coroutines.coroutineContext
import kotlin.math.max
import kotlin.math.min

/** JNI side: whisper.cpp built with the NDK (see app/src/main/cpp). */
object WhisperLib {
    init { System.loadLibrary("mcwhisper") }
    /** [smallModel] picks which attention heads time the words: SMALL's, otherwise BASE's. */
    external fun init(path: String, libDir: String, smallModel: Boolean): Long
    external fun free(handle: Long)
    /** true = every running recognition stops at its next step (Stop was tapped); false before a new job. */
    external fun abort(on: Boolean)

    /** [vadModel] empty = listen to everything; [beam] 1 = greedy (fastest). */
    external fun run(handle: Long, pcm: FloatArray, lang: String, prompt: String, threads: Int, beam: Int, vadModel: String): ByteArray?

    /** "lang<TAB>confidence" for the speech in [pcm]; "<TAB>0" when nobody talks. */
    external fun detect(handle: Long, pcm: FloatArray, threads: Int, vadModel: String): ByteArray?
}

/** A speech model the app can download once. Sizes and SHA-256 are Hugging Face's published ones. */
enum class SpeechModel(val file: String, val bytes: Long, val sha256: String, private val source: String? = null) {
    /** 57 MiB, about 3.5x faster than SMALL. Very good for English, weaker for Hindi. */
    BASE("ggml-base-q5_1.bin", 59_707_625L, "422f1ae452ade6f30a004d7e5c6a43195e4433bc370bf23fac9cc591f01a8898"),
    /** 182 MiB. Clearly better for Hindi / Hinglish and noisy sound. */
    SMALL("ggml-small-q5_1.bin", 190_085_487L, "ae85e4a935d7a567bd102fe55afc16bb595bdb618e11b2fc7591bc08120411bb"),
    /**
     * Hindi / Hinglish, written straight in English letters. 57 MiB and as quick as BASE. It is
     * Oriserve's Whisper-Hindi2Hinglish-Swift (Apache 2.0), converted for whisper.cpp; the address is
     * pinned to one revision. Whisper must be told "en", or it writes Hindi letters again.
     * Listed last, so it is the last choice as a stand-in for the other two.
     */
    HINGLISH(
        "ggml-hinglish-swift-q5_1.bin", 59_707_625L, "30ba7b988bb0f7b3e3abc4b8aca1a5028cf56060d2142233d240c10f3d5b070a",
        "https://huggingface.co/rohitag13/whisper-hindi2hinglish-swift-GGUF/resolve/c630ccae346b7d84a809c9f758b72b2825d14aae",
    );

    val url get() = "${source ?: "https://huggingface.co/ggerganov/whisper.cpp/resolve/main"}/$file"
    val mb get() = ((bytes + 999_999) / 1_000_000).toInt()
}

/** What this phone can do, read once. */
object Device {
    fun totalRamBytes(c: Context): Long {
        val mi = ActivityManager.MemoryInfo()
        c.getSystemService(ActivityManager::class.java)?.getMemoryInfo(mi)
        return mi.totalMem
    }

    val is64Bit: Boolean get() = Build.SUPPORTED_64_BIT_ABIS.isNotEmpty()

    /**
     * CPU cores fast enough to help. Phones mix a few big cores with slow "little" ones; whisper's threads
     * wait for each other, so a thread on a little core slows everyone down. Falls back to half the cores
     * when the clock speeds can't be read.
     */
    val fastCores: Int by lazy {
        val n = Runtime.getRuntime().availableProcessors()
        val freqs = (0 until n).mapNotNull { i ->
            runCatching { File("/sys/devices/system/cpu/cpu$i/cpufreq/cpuinfo_max_freq").readText().trim().toLong() }.getOrNull()
        }
        countFast(freqs, n)
    }

    /**
     * Cores within 20% of the fastest one count. The line was 25% once: a Snapdragon 732G (2 x 2.3 GHz
     * and 6 slow x 1.8 GHz, 78%) then ran 6 threads and took 36 s for a 30 s clip instead of 14 s.
     */
    fun countFast(freqs: List<Long>, n: Int): Int {
        val counted = if (freqs.size == n && freqs.max() > 0) freqs.count { it >= freqs.max() * 0.8 } else (n + 1) / 2
        return counted.coerceIn(1, n)
    }

    /** Threads for whisper: the fast cores (at least 2 when the phone has them), never more than 6. */
    fun whisperThreads(): Int {
        val n = Runtime.getRuntime().availableProcessors()
        return fastCores.coerceAtLeast(min(2, n)).coerceAtMost(6)
    }
}

/** Speech to text on the phone, so every clip can have captions (live streams, phone videos, videos without subtitles). */
object Speech {
    const val VAD_FILE = "ggml-silero-v6.2.0.bin"

    /** Which model and how hard to search, for this phone and the person's choice. */
    data class Engine(val model: SpeechModel, val beam: Int)

    fun engineFor(context: Context, quality: CaptionQuality, language: String? = null): Engine = engineFor(
        quality, Device.totalRamBytes(context), Device.is64Bit, Device.fastCores, language,
    )

    /**
     * Pure, so it can be tested: [ram] in bytes, [language] as whisper names it (null = not known yet).
     * Hindi has its own small and quick model. The base model is only good for English, so any other
     * language gets the small model, even when FAST is picked.
     */
    fun engineFor(quality: CaptionQuality, ram: Long, is64: Boolean, fastCores: Int, language: String? = null): Engine {
        val gb = ram / 1_000_000_000.0
        val strong = is64 && gb >= 5.5 && fastCores >= 4
        val english = language == null || language == "en"
        if (isHindi(language)) {
            val beam = when (quality) {
                CaptionQuality.FAST, CaptionQuality.AUTO -> 1
                CaptionQuality.ACCURATE -> if (gb >= 5.5) 5 else 3
            }
            return Engine(SpeechModel.HINGLISH, beam)
        }
        return when (quality) {
            CaptionQuality.FAST -> if (english) Engine(SpeechModel.BASE, 1) else Engine(SpeechModel.SMALL, 1)
            CaptionQuality.ACCURATE -> Engine(SpeechModel.SMALL, if (english && gb >= 5.5) 5 else 2)
            // A strong phone does the better model in reasonable time; English on other phones gets the
            // fast one, because captions that take several minutes per clip are captions nobody waits for.
            CaptionQuality.AUTO -> when {
                !english -> Engine(SpeechModel.SMALL, if (strong) 2 else 1)
                strong -> Engine(SpeechModel.SMALL, 2)
                else -> Engine(SpeechModel.BASE, 1)
            }
        }
    }

    fun isHindi(language: String?) = language == "hi" || language == "ur"

    private val lock = Mutex()
    private var handle = 0L
    private var loaded: SpeechModel? = null
    @Volatile private var jobLang: String? = null

    /** Call at the start of every job: the next job may be in another language. */
    fun newJob(chosen: CaptionLanguage = CaptionLanguage.AUTO) {
        jobLang = when (chosen) {
            CaptionLanguage.AUTO -> null
            CaptionLanguage.HINGLISH -> "hi"
            CaptionLanguage.ENGLISH -> "en"
        }
    }

    /** The language found (or given) for this job, once it is known. */
    val jobLanguage: String? get() = jobLang

    /**
     * The video's own language tag (YouTube "hi", "en-US" ...), so finding it can be skipped. "en" is
     * not trusted: many Hindi channels leave their videos on the default English tag.
     */
    fun hintLanguage(tag: String?) {
        val l = tag?.lowercase()?.substringBefore('-')?.substringBefore('_')?.takeIf { it.length in 2..3 } ?: return
        if (l == "en") return
        if (jobLang == null) jobLang = if (l == "ur") "hi" else l
    }

    /**
     * Finds the spoken language of a clip with [model] (one quick pass over its speech). Remembered for
     * the rest of the job when whisper is fairly sure. Null when nobody talks.
     */
    suspend fun detectLanguage(context: Context, uri: Uri, fromMs: Long, toMs: Long, model: SpeechModel): String? {
        jobLang?.let { return it }
        val pcm = withContext(Dispatchers.IO) { Pcm.decode(context, uri, fromMs, toMs) }
        if (pcm.size < 16000) return null
        val vad = withContext(Dispatchers.IO) { vadFile(context) }
        val line = withModel(context, model) { h ->
            WhisperLib.detect(h, pcm, Device.whisperThreads(), vad?.absolutePath ?: "")?.toString(Charsets.UTF_8)
        } ?: return null
        val lang = line.substringBefore('\t').trim().ifEmpty { return null }
        val conf = line.substringAfter('\t').trim().toFloatOrNull() ?: 0f
        Log.i("MasterClip", "language $lang ($conf) with ${model.name}")
        if (conf >= 0.5f) jobLang = lang
        return lang
    }

    /** Runs [block] with [model] loaded (loading or swapping it first). */
    private suspend fun <T> withModel(context: Context, model: SpeechModel, block: (Long) -> T): T = lock.withLock {
        withContext(Dispatchers.Default) {
            if (handle != 0L && loaded != model) { WhisperLib.free(handle); handle = 0L; loaded = null }
            if (handle == 0L) {
                handle = WhisperLib.init(
                    modelFile(context, model).absolutePath, context.applicationInfo.nativeLibraryDir,
                    model == SpeechModel.SMALL,
                )
                if (handle == 0L) {
                    modelFile(context, model).delete() // a damaged file: fetch it again next time
                    throw FriendlyError("The caption model didn't load. Try again.")
                }
                loaded = model
            }
            block(handle)
        }
    }

    /** Frees the model's memory (a few hundred MB) once a job is over, so the phone stays responsive. */
    suspend fun release() = withContext(NonCancellable) {
        lock.withLock {
            if (handle != 0L) WhisperLib.free(handle)
            handle = 0L
            loaded = null
        }
    }

    private fun modelsDir(context: Context) = File(context.filesDir, "models").apply { mkdirs() }
    fun modelFile(context: Context, model: SpeechModel) = File(modelsDir(context), model.file)
    fun hasModel(context: Context, model: SpeechModel) = modelFile(context, model).let { it.exists() && it.length() == model.bytes }

    /** A model that can tell which language is spoken (the Hinglish one can't: it only writes English letters). */
    fun probeModel(context: Context): SpeechModel? =
        listOf(SpeechModel.BASE, SpeechModel.SMALL).firstOrNull { hasModel(context, it) }

    /** The model to use: the wanted one, or (offline, say) any other one already on the phone. */
    fun usable(context: Context, wanted: SpeechModel): SpeechModel? =
        if (hasModel(context, wanted)) wanted else SpeechModel.entries.firstOrNull { hasModel(context, it) }

    /** The voice detector (under 1 MB) ships inside the app; copied out once so whisper.cpp can open it. */
    @Synchronized // two clips start their captions together: only one may copy the file
    private fun vadFile(context: Context): File? = runCatching {
        val f = File(modelsDir(context), VAD_FILE)
        if (!f.exists() || f.length() < 100_000) {
            val tmp = File(f.parentFile, "$VAD_FILE.part")
            context.assets.open(VAD_FILE).use { ins -> tmp.outputStream().use { ins.copyTo(it) } }
            if (!tmp.renameTo(f)) error("rename")
        }
        f
    }.onFailure { Log.w("MasterClip", "no voice detector", it) }.getOrNull()

    /**
     * Downloads [model] once. [onProgress] gets 0..1. A cut-off download continues where it stopped,
     * and the finished file is checked against its published SHA-256 before it is used.
     */
    suspend fun ensureModel(context: Context, model: SpeechModel, onProgress: (Float) -> Unit) = withContext(Dispatchers.IO) {
        if (hasModel(context, model)) return@withContext
        val dst = modelFile(context, model)
        dst.delete()
        val tmp = File(dst.parentFile, "${model.file}.part")
        if (tmp.length() > model.bytes) tmp.delete()
        var attempt = 0
        while (true) {
            try {
                download(model, tmp, onProgress)
                break
            } catch (e: java.io.IOException) {
                // Mobile data drops out: keep what arrived and continue from there, a few times.
                if (++attempt >= 4) throw FriendlyError("Couldn't get the caption model. Check your internet and try again.")
                Log.w("MasterClip", "model download interrupted at ${tmp.length()} bytes, retrying", e)
                kotlinx.coroutines.delay(1500L * attempt)
            }
        }
        if (tmp.length() != model.bytes || sha256(tmp) != model.sha256) {
            tmp.delete()
            throw FriendlyError("The caption model download was damaged. Try again.")
        }
        if (!tmp.renameTo(dst)) throw FriendlyError("Couldn't save the caption model.")
    }

    private suspend fun download(model: SpeechModel, tmp: File, onProgress: (Float) -> Unit) {
        val have = tmp.length()
        if (have == model.bytes) return
        val c = URL(model.url).openConnection() as HttpURLConnection
        c.connectTimeout = 20_000
        c.readTimeout = 30_000
        if (have > 0) c.setRequestProperty("Range", "bytes=$have-")
        try {
            val code = c.responseCode
            val append = code == 206 && have > 0
            if (code != 200 && code != 206) throw java.io.IOException("HTTP $code")
            var done = if (append) have else 0L
            c.inputStream.use { ins ->
                FileOutputStream(tmp, append).use { outs ->
                    val buf = ByteArray(1 shl 16)
                    var tick = 0
                    while (true) {
                        val r = ins.read(buf)
                        if (r < 0) break
                        outs.write(buf, 0, r)
                        done += r
                        if (++tick % 32 == 0) {
                            coroutineContext.ensureActive()
                            onProgress(done.toFloat() / model.bytes)
                        }
                    }
                }
            }
            if (done < model.bytes) throw java.io.IOException("short read $done")
        } finally {
            c.disconnect()
        }
    }

    private fun sha256(f: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        f.inputStream().use { ins ->
            val buf = ByteArray(1 shl 16)
            while (true) {
                val r = ins.read(buf)
                if (r < 0) break
                md.update(buf, 0, r)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    class Result(val words: List<Word>, val language: String)

    /**
     * Words spoken in [fromMs, toMs) of the sound in [uri]. Times start at 0 at fromMs.
     * [language] null = the job's language, or find it.
     */
    suspend fun transcribe(
        context: Context, uri: Uri, fromMs: Long, toMs: Long,
        engine: Engine = engineFor(context, CaptionQuality.AUTO), language: String? = null,
    ): Result {
        val t0 = android.os.SystemClock.elapsedRealtime()
        val pcm = withContext(Dispatchers.IO) { Pcm.decode(context, uri, fromMs, toMs) }
        val tDecode = android.os.SystemClock.elapsedRealtime() - t0
        if (pcm.size < 16000) return Result(emptyList(), "")
        val model = usable(context, engine.model) ?: throw FriendlyError("The caption model isn't downloaded yet.")
        val vad = withContext(Dispatchers.IO) { vadFile(context) }
        val threads = Device.whisperThreads()
        val known = language ?: jobLang
        val t2 = android.os.SystemClock.elapsedRealtime()
        val hinglish = model == SpeechModel.HINGLISH
        val spoken = if (hinglish) "en" else known ?: "auto"
        fun once(h: Long, vadPath: String): Result {
            val r = parse(WhisperLib.run(h, pcm, spoken, "", threads, engine.beam, vadPath)?.toString(Charsets.UTF_8))
            return if (hinglish) Result(r.words.map { it.copy(text = Hinglish.tidy(it.text)) }, "hi") else r
        }
        var res = withModel(context, model) { h -> once(h, vad?.absolutePath ?: "") }
        // The voice detector can miss quiet talk under loud game sound: then listen to everything.
        if (res.words.isEmpty() && vad != null) {
            coroutineContext.ensureActive()
            res = withModel(context, model) { h -> once(h, "") }
        }
        if (jobLang == null && res.language.isNotBlank() && res.words.size >= 5) jobLang = res.language
        Log.i("MasterClip", "whisper ${model.name} beam ${engine.beam}: decode $tDecode ms, run ${android.os.SystemClock.elapsedRealtime() - t2} ms, $threads threads, ${pcm.size / 16000} s of sound, ${res.words.size} words, lang ${res.language}")
        return res
    }

    private val noise = Regex("""^\[.*]$|^\(.*\)$|^\*.*\*$""")

    private val stuckMark = Regex("([\\u0900-\\u097F])\\1{2,}")

    /**
     * One word as whisper wrote it -> what can go on screen: no music notes, no broken letters (U+FFFD),
     * and a Hindi letter or vowel sign whisper got stuck on ("मुँँँँँँँ") written once.
     */
    fun clean(raw: String): String =
        raw.replace(Regex("[♪♫♬\\uFFFD]"), "").replace(stuckMark, "$1").trim()

    /** A word is never shown for longer than this (whisper stretches a word over the silence after it). */
    private const val MAX_WORD_MS = 1500L

    /** whisper's "lang\nstart\tend\ttext" lines -> clean words. */
    fun parse(raw: String?): Result {
        if (raw == null) return Result(emptyList(), "")
        val lines = raw.split("\n")
        val lang = lines.firstOrNull()?.substringBefore("\t")?.trim() ?: ""
        val items = ArrayList<Word>()
        val speech = ArrayList<LongRange>()
        for (line in lines.drop(1)) {
            val p = line.split("\t", limit = 3)
            if (p.size < 3) continue
            if (p[0] == "vad") {
                val a = p[1].trim().toLongOrNull() ?: continue
                val b = p[2].trim().toLongOrNull() ?: continue
                if (b > a) speech += a..b
                continue
            }
            val text = clean(p[2])
            if (text.isEmpty() || noise.matches(text) || text.startsWith("[_")) continue
            if (text.none { it.isLetterOrDigit() }) continue
            val s = p[0].toLongOrNull() ?: continue
            val e = p[1].toLongOrNull() ?: continue
            items += Word(Hinglish.romanize(text), s, max(e, s + 120))
        }
        // Keep the words in order and never overlapping.
        val timed = snapToSpeech(spreadBunched(items), speech.sortedBy { it.first }).groupBy { it.startMs }.toSortedMap().map { (start, group) ->
            Word(group.joinToString(" ") { it.text }, start, group.maxOf { it.endMs })
        }
        val out = ArrayList<Word>()
        for ((i, w) in timed.withIndex()) {
            val next = timed.getOrNull(i + 1)?.startMs
            val longest = w.startMs + MAX_WORD_MS * w.text.split(' ').size
            val end = min(if (next != null) min(w.endMs, next) else w.endMs, longest)
            out += Word(w.text, w.startMs, end)
        }
        return Result(dropLoops(out), lang)
    }

    /**
     * In fast or noisy talk the word timer can put three or more words on the same instant, and they
     * would flash past unread. Such words share the time up to the next word (at most [msPerLetter]
     * a letter), longer words getting more of it.
     */
    fun spreadBunched(words: List<Word>, gapMs: Long = 60, msPerLetter: Long = 80): List<Word> {
        val out = ArrayList<Word>(words.size)
        var i = 0
        while (i < words.size) {
            var j = i
            while (j + 1 < words.size && words[j + 1].startMs - words[j].startMs in 0 until gapMs) j++
            if (j - i < 2) {
                // Alone, or a pair: a pair is shown together, so nothing is missed.
                for (n in i..j) out += words[n]
            } else {
                val first = words[i].startMs
                val total = (i..j).sumOf { words[it].text.length + 1 }
                val until = words.getOrNull(j + 1)?.startMs ?: (first + total * msPerLetter)
                val span = min(until - first, total * msPerLetter).coerceAtLeast(0)
                var done = 0
                for (n in i..j) {
                    val start = first + span * done / total
                    done += words[n].text.length + 1
                    val next = first + span * done / total
                    val end = if (n == j) max(words[n].endMs, next) else next
                    out += Word(words[n].text, start, max(end, start + 1))
                }
            }
            i = j + 1
        }
        return out
    }

    /**
     * Word times from whisper can land in the quiet between two stretches of speech (a word placed
     * 4 s early, inside a music break). The voice detector knows where speech really is: a word that
     * starts in a gap moves to the start of the speech it runs into, and no word runs on past the end
     * of its stretch of speech.
     */
    fun snapToSpeech(words: List<Word>, speech: List<LongRange>, slackMs: Long = 150): List<Word> {
        if (speech.isEmpty()) return words
        return words.map { w ->
            var start = w.startMs
            var region = speech.firstOrNull { start >= it.first - slackMs && start <= it.last + slackMs }
            if (region == null) {
                val next = speech.firstOrNull { it.first > start }
                if (next != null && w.endMs >= next.first - slackMs) {
                    start = next.first
                    region = next
                }
            }
            if (region == null) return@map w
            val end = min(max(w.endMs, start + 120), max(region.last + slackMs, start + 120))
            Word(w.text, start, end)
        }
    }

    /**
     * whisper sometimes gets stuck repeating itself ("hai hai hai hai hai ..." or a whole phrase again and
     * again). Real speech repeats a word or phrase a few times at most, so the 4th repeat onwards goes.
     */
    fun dropLoops(words: List<Word>, keep: Int = 3): List<Word> {
        fun key(w: Word) = w.text.lowercase().filter { it.isLetterOrDigit() }
        val out = ArrayList<Word>()
        for (w in words) {
            out += w
            for (n in 1..4) {
                // How many times the last n words repeat back to back at the end of out.
                if (out.size < n * (keep + 1)) continue
                var reps = 1
                while ((reps + 1) * n <= out.size &&
                    (0 until n).all { k -> key(out[out.size - 1 - k]) == key(out[out.size - 1 - k - reps * n]) }) reps++
                if (reps > keep) {
                    repeat(n) { out.removeAt(out.size - 1) }
                    break
                }
            }
        }
        return out
    }
}

/** Decodes a stretch of a file's sound to 16 kHz mono floats (what whisper wants). */
object Pcm {
    /** Time of the file's first picture, or null for sound-only files. */
    fun firstVideoUs(context: Context, uri: Uri): Long? {
        val ex = MediaExtractor()
        return try {
            ex.setDataSource(context, uri, null)
            val track = (0 until ex.trackCount).firstOrNull {
                ex.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true
            } ?: return null
            ex.selectTrack(track)
            ex.sampleTime.takeIf { it >= 0 }
        } catch (e: Exception) {
            null
        } finally {
            ex.release()
        }
    }

    suspend fun decode(context: Context, uri: Uri, fromMs: Long, toMs: Long): FloatArray {
        val ex = MediaExtractor()
        var codec: MediaCodec? = null
        try {
            ex.setDataSource(context, uri, null)
            val track = (0 until ex.trackCount).firstOrNull {
                ex.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
            } ?: return FloatArray(0)
            ex.selectTrack(track)
            val format = ex.getTrackFormat(track)
            val c = MediaCodec.createDecoderByType(format.getString(MediaFormat.KEY_MIME)!!)
            codec = c
            c.configure(format, null, null, 0)
            c.start()
            var rate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            var channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            var floatPcm = false
            // Clip times count from the start of the file (the first picture), as the renderer cuts it.
            // In stream recordings the sound often starts a little after the picture; counting from the
            // first sound sample made every caption early by that gap.
            val base = min(ex.sampleTime.coerceAtLeast(0), firstVideoUs(context, uri) ?: Long.MAX_VALUE)
            val fromUs = fromMs * 1000
            val toUs = toMs * 1000
            if (fromUs > 0) ex.seekTo(base + fromUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
            val chunksOut = ArrayList<FloatArray>()
            var total = 0
            val info = MediaCodec.BufferInfo()
            var inputDone = false
            var ended = false
            // Resampling to 16 kHz: each output sample is the average of the source frames it covers
            // (a simple low-pass), so 44.1/48 kHz sound doesn't fold hiss into the speech band.
            var acc = 0.0 // source frames still to skip (>0) before the clip starts
            var started = false
            var sum = 0.0
            var cnt = 0
            var phase = 0.0 // position inside the current output sample, in source frames
            var cur = FloatArray(16000 * 10)
            var curN = 0
            fun push(v: Float) {
                if (curN == cur.size) { chunksOut += cur; total += curN; cur = FloatArray(16000 * 10); curN = 0 }
                cur[curN++] = v
            }
            var ticks = 0
            while (!ended) {
                if (++ticks % 50 == 0) coroutineContext.ensureActive()
                var progressed = false
                while (!inputDone) {
                    val inIdx = c.dequeueInputBuffer(0)
                    if (inIdx < 0) break
                    val t = ex.sampleTime
                    // AAC priming may have a negative timestamp. Only a missing track means EOF.
                    val size = if (ex.sampleTrackIndex < 0 || t - base > toUs) -1 else ex.readSampleData(c.getInputBuffer(inIdx)!!, 0)
                    if (size < 0) {
                        c.queueInputBuffer(inIdx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                        inputDone = true
                    } else {
                        c.queueInputBuffer(inIdx, 0, size, t, 0)
                        ex.advance()
                    }
                    progressed = true
                }
                while (true) {
                    val outIdx = c.dequeueOutputBuffer(info, if (progressed) 0 else 3000)
                    if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        val of = c.outputFormat
                        rate = of.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                        channels = of.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                        floatPcm = of.containsKey(MediaFormat.KEY_PCM_ENCODING) &&
                            of.getInteger(MediaFormat.KEY_PCM_ENCODING) == AudioFormat.ENCODING_PCM_FLOAT
                        progressed = true
                    } else if (outIdx >= 0) {
                        progressed = true
                        val buf = c.getOutputBuffer(outIdx)!!.order(java.nio.ByteOrder.LITTLE_ENDIAN)
                        buf.position(info.offset)
                        buf.limit(info.offset + info.size)
                        val samples: FloatArray = if (floatPcm) {
                            val fb = buf.asFloatBuffer()
                            FloatArray(fb.remaining()).also { fb.get(it) }
                        } else {
                            val sb = buf.asShortBuffer()
                            val tmp = ShortArray(sb.remaining()); sb.get(tmp)
                            FloatArray(tmp.size) { tmp[it] / 32768f }
                        }
                        val frames = samples.size / channels
                        val step = rate / 16000.0
                        if (!started) {
                            // The first buffer starts at or before the clip start: skip the part before it.
                            val bufStartUs = info.presentationTimeUs - base
                            acc = (fromUs - bufStartUs).coerceAtLeast(0) * rate / 1_000_000.0
                            // Sound that starts after the clip does: silence first, so word times stay on the picture.
                            val gapUs = (bufStartUs - fromUs).coerceIn(0, 5_000_000)
                            repeat((gapUs * 16 / 1000).toInt()) { push(0f) }
                            started = true
                        }
                        var f = 0
                        if (acc > 0) {
                            val skip = min(frames.toDouble(), acc)
                            f = skip.toInt()
                            acc -= skip
                        }
                        while (f < frames) {
                            var s = 0f
                            for (ch in 0 until channels) s += samples[f * channels + ch]
                            sum += s / channels
                            cnt++
                            phase += 1.0
                            if (phase >= step) {
                                push((sum / cnt).toFloat())
                                sum = 0.0; cnt = 0
                                phase -= step
                            }
                            f++
                        }
                        c.releaseOutputBuffer(outIdx, false)
                        if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) { ended = true; break }
                    } else break
                }
            }
            chunksOut += cur.copyOf(curN)
            total += curN
            val maxSamples = (toMs - fromMs) * 16 + 16000
            val all = FloatArray(min(total.toLong(), maxSamples).toInt())
            var o = 0
            for (a in chunksOut) {
                val n = min(a.size, all.size - o)
                if (n <= 0) break
                System.arraycopy(a, 0, all, o, n)
                o += n
            }
            return all
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w("MasterClip", "pcm decode failed", e)
            return FloatArray(0)
        } finally {
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
            ex.release()
        }
    }
}
