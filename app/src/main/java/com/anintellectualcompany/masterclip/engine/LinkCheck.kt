package com.anintellectualcompany.masterclip.engine

import java.net.HttpURLConnection
import java.net.URL

/** What the start screen shows about a pasted or shared link before any work starts. */
data class LinkInfo(val title: String, val durationSec: Int, val live: Boolean, val upcoming: Boolean)

/**
 * A quick look at a YouTube link (about a second, no yt-dlp): its title, its length, and whether it is
 * live right now. Shared links look the same for videos and live streams (youtu.be/ID), so without
 * this the live choices (clip what already happened / record the next minutes) never showed for them.
 */
object LinkCheck {
    private val idPattern = Regex(
        """(?:youtube\.com/(?:watch\?(?:.*&)?v=|shorts/|live/|embed/)|youtu\.be/)([A-Za-z0-9_-]{11})""",
        RegexOption.IGNORE_CASE,
    )
    private const val UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0 Safari/537.36"
    private val cache = java.util.concurrent.ConcurrentHashMap<String, LinkInfo>()

    /** The 11-character YouTube video id in a link, or null. */
    fun youtubeId(link: String?): String? = link?.let { idPattern.find(it)?.groupValues?.get(1) }

    /** Null when the link isn't a YouTube video or the page couldn't be read (the job still works then). */
    fun check(link: String?): LinkInfo? {
        val id = youtubeId(link) ?: return null
        cache[id]?.let { return it }
        return runCatching {
            val c = URL("https://www.youtube.com/watch?v=$id&hl=en").openConnection() as HttpURLConnection
            c.connectTimeout = 6_000
            c.readTimeout = 6_000
            c.setRequestProperty("User-Agent", UA)
            c.setRequestProperty("Accept-Language", "en")
            try {
                if (c.responseCode != 200) return null
                val page = c.inputStream.use { input ->
                    // InputStream.readNBytes needs Android 13; read by hand, at most 3 MB.
                    val out = java.io.ByteArrayOutputStream()
                    val buf = ByteArray(64 * 1024)
                    while (out.size() < 3_000_000) {
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                    }
                    out.toString("UTF-8")
                }
                parse(page)
            } finally {
                c.disconnect()
            }
        }.getOrNull()?.also { cache[id] = it }
    }

    /** Reads the bits we need out of a watch page. */
    fun parse(page: String): LinkInfo? {
        val title = Regex("""<meta name="title" content="([^"]*)"""").find(page)?.groupValues?.get(1)?.let(::unescape)
            ?: return null
        if (title.isBlank()) return null
        val seconds = Regex(""""lengthSeconds":"(\d+)"""").find(page)?.groupValues?.get(1)?.toIntOrNull() ?: 0
        val live = """"isLiveNow":true""" in page || (""""isLive":true""" in page && """"isLiveNow":false""" !in page)
        val upcoming = """"isUpcoming":true""" in page && !live
        return LinkInfo(title, seconds, live, upcoming)
    }

    private fun unescape(s: String) = s
        .replace("&quot;", "\"").replace("&#39;", "'").replace("&#x27;", "'")
        .replace("&lt;", "<").replace("&gt;", ">").replace("&amp;", "&")
}
