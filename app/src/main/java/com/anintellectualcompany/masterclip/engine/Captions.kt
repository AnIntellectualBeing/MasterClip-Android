package com.anintellectualcompany.masterclip.engine

import org.json.JSONObject
import kotlin.math.max
import kotlin.math.min

data class Word(val text: String, val startMs: Long, val endMs: Long)

/** A few words shown together on screen. */
data class Chunk(val words: List<Word>) {
    val startMs get() = words.first().startMs
    val endMs get() = words.last().endMs
}

/** YouTube captions (json3 with word timings, or plain WebVTT) -> timed words -> short on-screen chunks. */
object Captions {
    /**
     * Prefer subtitle words for this clip, otherwise listen to the clip's own sound. With
     * [listenFirst] it is the other way round: subtitles only when listening gives nothing.
     */
    suspend fun forClip(
        words: List<Word>, fromMs: Long, toMs: Long, listenFirst: Boolean = false, speech: suspend () -> List<Chunk>,
    ): List<Chunk> {
        val selected = slice(words, fromMs, toMs)
        val heard = if (listenFirst || selected.isEmpty()) speech().flatMap { it.words } else emptyList()
        val result = heard.ifEmpty { selected }
        // Subtitles can get stuck on one word ("Oh! Oh! Oh! ...") for a whole clip.
        return chunks(Speech.dropLoops(result.map { it.copy(text = Hinglish.romanize(it.text)) }))
    }

    /**
     * Whether to caption by listening even though the video has subtitles. YouTube's Hindi subtitles
     * are in Hindi letters and mangle the English words; the Hinglish model does much better.
     */
    fun listenFirst(chosen: CaptionLanguage, videoLanguage: String?, autoTracks: Set<String>): Boolean = when (chosen) {
        CaptionLanguage.HINGLISH -> true
        CaptionLanguage.ENGLISH -> false
        CaptionLanguage.AUTO -> Speech.isHindi(videoLanguage?.lowercase()?.substringBefore('-')) ||
            autoTracks.any { it.lowercase() == "hi-orig" || it.lowercase() == "ur-orig" }
    }

    private val noise = Regex("""^\[.*]$|^\(.*\)$""") // [Music], [Applause], (laughs)
    private val invisible = Regex("[\u200b-\u200f\u2060\ufeff\u00ad]")
    private val tags = Regex("""\[[^\]]*]|\([^)]*\)|[♪♫♬]""") // [Mr. Beast], (upbeat music)
    private val dashes = Regex("""(^|\s)(-|--|>>)(?=\s|$)""")

    /** Caption text without invisible padding, speaker labels, sound tags or dialogue dashes. */
    fun cleanText(text: String): String =
        text.replace(invisible, "").replace(tags, " ").replace(dashes, " ").split(Regex("\\s+")).filter { it.isNotBlank() }.joinToString(" ")

    fun parseJson3(text: String): List<Word> {
        val root = JSONObject(text)
        val events = root.optJSONArray("events") ?: return emptyList()
        val raw = ArrayList<Pair<String, Long>>() // text, start
        val eventEnds = ArrayList<Long>()
        val seen = HashSet<String>()
        for (i in 0 until events.length()) {
            val ev = events.optJSONObject(i) ?: continue
            val segs = ev.optJSONArray("segs") ?: continue
            val t0 = ev.optLong("tStartMs", 0)
            val dur = ev.optLong("dDurationMs", 0)
            val pieces = (0 until segs.length()).mapNotNull { segs.optJSONObject(it) }
            val whole = cleanText(pieces.joinToString("") { it.optString("utf8", "") })
            if (whole.isEmpty()) continue
            // Styled caption files send every line two or more times (shadow/outline layers): keep one.
            if (!seen.add("$t0|$whole")) continue
            val timed = pieces.any { it.has("tOffsetMs") }
            if (!timed) {
                // A whole caption (one or two lines, maybe in several untimed pieces): share its time
                // between the words in reading order.
                val parts = whole.split(" ")
                val each = if (parts.size > 1 && dur > 0) dur / parts.size else 0
                parts.forEachIndexed { k, w -> raw += w to (t0 + each * k); eventEnds += t0 + dur }
                continue
            }
            for (seg in pieces) {
                // YouTube's speech captions: each piece has its own time.
                val words = cleanText(seg.optString("utf8", "").replace('\n', ' '))
                if (words.isEmpty()) continue
                val start = t0 + seg.optLong("tOffsetMs", 0)
                val parts = words.split(" ")
                parts.forEachIndexed { k, w -> raw += w to (start + 100L * k); eventEnds += t0 + dur }
            }
        }
        return finish(raw, eventEnds)
    }

    fun parseVtt(text: String): List<Word> {
        val raw = ArrayList<Pair<String, Long>>()
        val ends = ArrayList<Long>()
        val lines = text.replace("\r", "").split("\n")
        var i = 0
        val seen = HashSet<String>()
        while (i < lines.size) {
            val line = lines[i]
            if ("-->" in line) {
                val (a, b) = line.split("-->").map { parseTime(it.trim().split(" ").first()) }
                val body = ArrayList<String>()
                i++
                while (i < lines.size && lines[i].isNotBlank()) { body += lines[i]; i++ }
                // YouTube's auto VTT repeats the previous line in every cue: keep only new lines.
                val cleanLines = body.map { cleanText(it.replace(Regex("<[^>]+>"), "")) }.filter { it.isNotEmpty() }
                val fresh = cleanLines.filter { it !in seen }
                seen.clear(); seen.addAll(cleanLines)
                val words = fresh.joinToString(" ").split(Regex("\\s+")).filter { it.isNotBlank() }
                if (words.isNotEmpty()) {
                    val each = max(1L, (b - a) / words.size)
                    words.forEachIndexed { k, w -> raw += w to (a + each * k); ends += b }
                }
            }
            i++
        }
        return finish(raw, ends)
    }

    private fun parseTime(s: String): Long {
        val p = s.split(":")
        val sec = p.last().replace(',', '.').toDouble()
        val min = if (p.size >= 2) p[p.size - 2].toLong() else 0
        val hr = if (p.size >= 3) p[p.size - 3].toLong() else 0
        return ((hr * 3600 + min * 60) * 1000 + sec * 1000).toLong()
    }

    private fun finish(raw: List<Pair<String, Long>>, ends: List<Long>): List<Word> {
        val sorted = raw.indices.sortedBy { raw[it].second }
        val out = ArrayList<Word>()
        for ((n, idx) in sorted.withIndex()) {
            val (rawText, start) = raw[idx]
            val text = rawText.replace(Regex("[♪♫♬]"), "").trim()
            if (text.isEmpty() || noise.matches(text)) continue
            val nextStart = if (n + 1 < sorted.size) raw[sorted[n + 1]].second else start + 600
            // A word lasts until the next word, but never past its caption line or 1.2 s.
            val end = min(min(nextStart, ends[idx].takeIf { it > start } ?: Long.MAX_VALUE), start + 1200)
            out += Word(text, start, max(end, start + 120))
        }
        return out
    }

    private fun norm(w: String) = w.lowercase().filter { it.isLetterOrDigit() }

    /**
     * Hand-made captions time whole lines only, so a word inside a line could show a second or more
     * early or late. YouTube's speech track ("-orig") times every word. Keep the hand-made words and
     * take each one's time from the same word in the speech track (searched near its line, in order);
     * words with no match are placed between their matched neighbours.
     */
    fun retime(manual: List<Word>, timed: List<Word>, slackMs: Long = 2500): List<Word> {
        if (manual.isEmpty() || timed.isEmpty()) return manual
        val keys = timed.map { norm(it.text) }
        val starts = LongArray(manual.size) { -1 }
        val ends = LongArray(manual.size) { -1 }
        var from = 0
        for ((i, w) in manual.withIndex()) {
            val key = norm(w.text)
            if (key.isEmpty()) continue
            // skip speech-track words that are long before this word's line
            while (from < timed.size && timed[from].startMs < w.startMs - slackMs * 2) from++
            var j = from
            while (j < timed.size && timed[j].startMs <= w.endMs + slackMs) {
                if (keys[j] == key && timed[j].startMs >= w.startMs - slackMs) {
                    starts[i] = timed[j].startMs; ends[i] = timed[j].endMs; from = j + 1
                    break
                }
                j++
            }
        }
        val matched = starts.indices.filter { starts[it] >= 0 }
        if (matched.size < manual.size / 3) return manual // too different (another language, an edit): keep the line times
        val out = ArrayList<Word>(manual.size)
        for ((i, w) in manual.withIndex()) {
            if (starts[i] >= 0) { out += Word(w.text, starts[i], max(ends[i], starts[i] + 120)); continue }
            val prev = matched.lastOrNull { it < i }
            val next = matched.firstOrNull { it > i }
            val start = when {
                prev != null && next != null ->
                    ends[prev] + (starts[next] - ends[prev]) * (i - prev) / (next - prev + 0L).coerceAtLeast(1)
                prev != null -> max(w.startMs, ends[prev])
                next != null -> min(w.startMs, starts[next] - 200)
                else -> w.startMs
            }
            out += Word(w.text, start, start + max(120, min(600, w.endMs - w.startMs)))
        }
        // never go backwards
        for (k in 1 until out.size) if (out[k].startMs < out[k - 1].startMs) {
            out[k] = out[k].copy(startMs = out[k - 1].startMs, endMs = max(out[k].endMs, out[k - 1].startMs + 120))
        }
        return out
    }

    /** The speech track to time hand-made captions with, or null. */
    fun timingTrack(language: String?, chosen: String?, manual: Set<String>, auto: Set<String>): String? {
        if (chosen == null || chosen !in manual) return null
        val lang = (language ?: chosen).lowercase().substringBefore('-')
        return auto.firstOrNull { it.lowercase() == "$lang-orig" }
    }

    /** Words inside [fromMs, toMs), shifted so fromMs becomes 0. */
    fun slice(words: List<Word>, fromMs: Long, toMs: Long): List<Word> =
        words.filter { it.endMs > fromMs && it.startMs < toMs }
            .map { Word(it.text, max(it.startMs, fromMs) - fromMs, min(it.endMs, toMs) - fromMs) }

    /** Groups of up to [maxWords] words / [maxChars] letters; a pause of 0.7 s also starts a new group. */
    fun chunks(words: List<Word>, maxWords: Int = 3, maxChars: Int = 18): List<Chunk> {
        val out = ArrayList<Chunk>()
        var cur = ArrayList<Word>()
        var chars = 0
        for (w in words) {
            val pause = cur.isNotEmpty() && w.startMs - cur.last().endMs > 700
            val endsSentence = cur.isNotEmpty() && cur.last().text.last() in ".?!"
            if (cur.isNotEmpty() && (cur.size >= maxWords || chars + w.text.length > maxChars || pause || endsSentence)) {
                out += Chunk(cur); cur = ArrayList(); chars = 0
            }
            cur += w
            chars += w.text.length + 1
        }
        if (cur.isNotEmpty()) out += Chunk(cur)
        return out
    }

    /**
     * Which caption track to ask yt-dlp for. Manual captions in the video's language win, then
     * YouTube's own speech-to-text ("-orig"), then English. Returns null when there is none.
     */
    fun pickTrack(language: String?, manual: Set<String>, auto: Set<String>): String? {
        val lang = language?.lowercase()?.substringBefore('-')
        if (lang != null) {
            manual.firstOrNull { it.lowercase() == lang || it.lowercase().startsWith("$lang-") }?.let { return it }
            auto.firstOrNull { it.lowercase() == "$lang-orig" }?.let { return it }
            auto.firstOrNull { it.lowercase() == lang }?.let { return it }
        }
        auto.firstOrNull { it.lowercase().endsWith("-orig") }?.let { return it }
        if (manual.size == 1) return manual.first()
        manual.firstOrNull { it.lowercase().startsWith("en") }?.let { return it }
        auto.firstOrNull { it.lowercase() == "en" }?.let { return it }
        return null
    }
}
