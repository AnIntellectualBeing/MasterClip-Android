package com.anintellectualcompany.masterclip.engine

import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import kotlin.coroutines.coroutineContext
import kotlin.math.ceil
import kotlin.math.max

/**
 * Streams that just ended. For an hour or more after a YouTube stream ends, YouTube is still processing
 * it ("post_live"): there are no normal files and no HLS, only the live pieces (…&sq=N, a few seconds
 * each). yt-dlp hands ffmpeg the bare piece address for a time range and ffmpeg fails, so these
 * videos errored. Each piece is a small self-contained mp4 (ftyp + moov + moof + mdat): we fetch the
 * pieces of the wanted seconds and keep one header, which makes one normal fragmented mp4.
 */
object Pieces {
    private const val TAG = "MasterClip"
    private const val UA = "Mozilla/5.0 (Linux; Android 12) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/130.0 Mobile Safari/537.36"

    class Track(val url: String, val pieceSec: Double, val height: Int, val kbps: Double)

    private fun piece(f: JSONObject): Double = f.optDouble("target_duration", 0.0).takeIf { !it.isNaN() } ?: 0.0

    private fun usable(f: JSONObject) = piece(f) > 0 && f.optString("url").startsWith("http")

    /** H.264 piece track, the sharpest whose short side is at most [maxSide]. */
    fun pickVideo(formats: JSONArray, maxSide: Int = 1080): Track? {
        var best: Track? = null
        var bestSide = 0
        for (i in 0 until formats.length()) {
            val f = formats.optJSONObject(i) ?: continue
            val h = f.optInt("height", 0)
            val side = Dash.shortSide(f)
            if (!usable(f) || !f.optString("vcodec", "none").startsWith("avc1") || side <= 0 || side > maxSide) continue
            if (best == null || side > bestSide) { best = Track(f.optString("url"), piece(f), h, f.optDouble("tbr", 0.0)); bestSide = side }
        }
        return best
    }

    /** AAC piece track in the stream's own language: the lightest when [small], else the best. */
    fun pickAudio(formats: JSONArray, small: Boolean): Track? {
        val list = (0 until formats.length()).mapNotNull { formats.optJSONObject(it) }
            .filter { usable(it) && it.optString("vcodec", "none") == "none" && it.optString("acodec", "none").startsWith("mp4a") }
        if (list.isEmpty()) return null
        val top = list.maxOf { Dash.languageRank(it) }
        val kbps = { f: JSONObject -> f.optDouble("abr", f.optDouble("tbr", 0.0)).takeIf { !it.isNaN() } ?: 0.0 }
        val chosen = list.filter { Dash.languageRank(it) == top }.let { l -> if (small) l.minByOrNull(kbps) else l.maxByOrNull(kbps) }
            ?: return null
        return Track(chosen.optString("url"), piece(chosen), 0, kbps(chosen))
    }

    /** The address of piece [seq] (replaces any sq already in the address). */
    fun pieceUrl(base: String, seq: Long): String {
        val clean = base.replace(Regex("([?&])sq=\\d+&?"), "$1").trimEnd('&', '?')
        return clean + (if ('?' in clean) "&" else "?") + "sq=$seq"
    }

    /** Box list of an mp4 piece: (type, start, size). */
    fun boxes(b: ByteArray): List<Triple<String, Int, Int>> {
        val out = ArrayList<Triple<String, Int, Int>>()
        var p = 0
        while (p + 8 <= b.size) {
            val size = ((b[p].toInt() and 0xff) shl 24) or ((b[p + 1].toInt() and 0xff) shl 16) or
                ((b[p + 2].toInt() and 0xff) shl 8) or (b[p + 3].toInt() and 0xff)
            if (size < 8 || p + size > b.size) break
            out += Triple(String(b, p + 4, 4, Charsets.ISO_8859_1), p, size)
            p += size
        }
        return out
    }

    /** The movie fragments of a piece (moof + mdat), without its own header. */
    fun body(b: ByteArray): ByteArray {
        val keep = boxes(b).filter { it.first == "moof" || it.first == "mdat" }
        val out = java.io.ByteArrayOutputStream(b.size)
        for ((_, at, size) in keep) out.write(b, at, size)
        return out.toByteArray()
    }

    /** Header of a piece (ftyp + moov). */
    fun header(b: ByteArray): ByteArray {
        val keep = boxes(b).filter { it.first == "ftyp" || it.first == "moov" }
        val out = java.io.ByteArrayOutputStream()
        for ((_, at, size) in keep) out.write(b, at, size)
        return out.toByteArray()
    }

    private fun get(url: String): ByteArray? {
        repeat(4) { attempt ->
            val c = URL(url).openConnection() as HttpURLConnection
            try {
                c.connectTimeout = 10_000
                c.readTimeout = 20_000
                c.setRequestProperty("User-Agent", UA)
                val code = c.responseCode
                if (code == 200) return c.inputStream.use { it.readBytes() }
                if ((code == 404 || code == 403) && attempt >= 1) return null // a hole at the end of the stream
            } catch (e: Exception) {
                Log.w(TAG, "piece fetch failed (${e.message})")
            } finally {
                c.disconnect()
            }
            Thread.sleep(800L * (attempt + 1))
        }
        return null
    }

    /**
     * Writes the pieces covering [start, end] seconds of [track] to [out] (a fragmented mp4).
     * Returns the real first and last second of what was written.
     */
    suspend fun fetch(track: Track, start: Double, end: Double, out: File, onProgress: (Float) -> Unit = {}): Pair<Double, Double> =
        withContext(Dispatchers.IO) {
            val first = max(0.0, start / track.pieceSec).toLong()
            val last = max(first + 1, ceil(end / track.pieceSec).toLong())
            val seqs = (first until last).toList()
            val parts = arrayOfNulls<ByteArray>(seqs.size)
            var done = 0
            val sem = Semaphore(4)
            coroutineScope {
                seqs.mapIndexed { i, seq ->
                    async {
                        sem.withPermit {
                            coroutineContext.ensureActive()
                            parts[i] = get(pieceUrl(track.url, seq))
                            synchronized(this@Pieces) { done++ }
                            onProgress(done.toFloat() / seqs.size)
                        }
                    }
                }.forEach { it.await() }
            }
            val got = parts.filterNotNull()
            if (got.size < max(1, seqs.size / 2)) {
                throw FriendlyError("YouTube didn't send this part of the stream that just ended. Try again in a few minutes.")
            }
            out.parentFile?.mkdirs()
            out.outputStream().buffered().use { o ->
                o.write(header(got.first()))
                for (p in got) o.write(body(p))
            }
            Log.i(TAG, "pieces ${first}-${last - 1} (${got.size}/${seqs.size}) -> ${out.length() / 1024} KB")
            (first * track.pieceSec) to (last * track.pieceSec)
        }
}
