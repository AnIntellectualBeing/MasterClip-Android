package com.anintellectualcompany.masterclip.engine

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

class HlsTest {
    private fun id3(payload: Int): ByteArray {
        // "ID3" v2.3, no flags, syncsafe size, then [payload] bytes of frames.
        val head = byteArrayOf('I'.code.toByte(), 'D'.code.toByte(), '3'.code.toByte(), 3, 0, 0, 0, 0, 0, payload.toByte())
        return head + ByteArray(payload) { 0x50 }
    }
    private val adts = byteArrayOf(0xFF.toByte(), 0xF1.toByte(), 0x50, 0x80.toByte(), 0x2A, 0xBF.toByte(), 0xFC.toByte(), 1, 2, 3)

    @Test fun packedAudioPiecesLoseTheirTagSoTheyJoinIntoCleanAac() {
        // A real YouTube live piece starts: ID3 tag (63 bytes: the transport stream timestamp), then ADTS frames.
        assertArrayEquals(adts, Hls.stripId3(id3(63) + adts))
        // Two tags in a row are both removed.
        assertArrayEquals(adts, Hls.stripId3(id3(5) + id3(7) + adts))
        // A piece without a tag is left alone.
        assertArrayEquals(adts, Hls.stripId3(adts))
        // A broken, too-long tag never throws.
        assertEquals(0, Hls.stripId3(id3(20).copyOf(15)).size)
    }

    @Test fun liveSoundIsTheHighAacTrackNotTheLowHeAacOne() {
        fun a(id: String, note: String) = org.json.JSONObject().put("format_id", id).put("vcodec", "none").put("acodec", "mp4a")
            .put("protocol", "m3u8_native").put("format_note", note).put("url", "https://x/$id")
        // Real YouTube live list: no bit rates, "low" listed first.
        val list = org.json.JSONArray().put(a("233", "Default, low")).put(a("234", "Default, high"))
        assertEquals("https://x/234", Ytdl.liveAudio(list)!!.optString("url"))
        val video = org.json.JSONObject().put("format_id", "300").put("vcodec", "avc1").put("acodec", "mp4a").put("protocol", "m3u8_native")
        assertEquals(null, Ytdl.liveAudio(org.json.JSONArray().put(video)))
    }

    @Test fun adtsHeadersAreFoundOnlyWhenTheyAreReal() {
        // fff1 5080 2abf fc: the real header of a 341-byte frame from a YouTube live piece.
        val frame = ByteArray(341).also { byteArrayOf(0xFF.toByte(), 0xF1.toByte(), 0x50, 0x80.toByte(), 0x2A, 0xBF.toByte(), 0xFC.toByte()).copyInto(it) }
        assertEquals(7, Remux.adtsHeader(java.nio.ByteBuffer.wrap(frame), 341))
        // Same bytes but the frame is a different length: not a header, leave it.
        assertEquals(0, Remux.adtsHeader(java.nio.ByteBuffer.wrap(frame), 300))
        // A raw frame (already without header).
        assertEquals(0, Remux.adtsHeader(java.nio.ByteBuffer.wrap(byteArrayOf(0x21, 0x1A, 0x94.toByte(), 0x3D, 1, 2, 3, 4, 5, 6)), 10))
    }
}
