package com.anintellectualcompany.masterclip.engine

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.ByteArrayOutputStream

class PiecesTest {
    private fun box(type: String, payload: Int): ByteArray {
        val size = 8 + payload
        return byteArrayOf((size ushr 24).toByte(), (size ushr 16).toByte(), (size ushr 8).toByte(), size.toByte()) +
            type.toByteArray(Charsets.ISO_8859_1) + ByteArray(payload) { type[0].code.toByte() }
    }

    private fun piece(): ByteArray = ByteArrayOutputStream().apply {
        write(box("ftyp", 4)); write(box("moov", 10)); write(box("emsg", 6)); write(box("moof", 12)); write(box("mdat", 20))
    }.toByteArray()

    @Test fun keepsOneHeaderAndOnlyTheFragments() {
        val p = piece()
        assertEquals(listOf("ftyp", "moov", "emsg", "moof", "mdat"), Pieces.boxes(p).map { it.first })
        assertArrayEquals(box("ftyp", 4) + box("moov", 10), Pieces.header(p))
        assertArrayEquals(box("moof", 12) + box("mdat", 20), Pieces.body(p))
    }

    @Test fun pieceAddressHasOneSq() {
        assertEquals("https://h/vp?id=1&sq=7", Pieces.pieceUrl("https://h/vp?id=1", 7))
        assertEquals("https://h/vp?id=1&sq=9", Pieces.pieceUrl("https://h/vp?sq=3&id=1", 9))
    }

    @Test fun picksH264VideoAndOriginalSoundWithPieceLength() {
        fun f(id: String, v: String, a: String, h: Int, td: Double?, note: String = "") = JSONObject()
            .put("format_id", id).put("vcodec", v).put("acodec", a).put("height", h).put("abr", 128.0)
            .put("url", "https://x/$id").put("format_note", note).apply { if (td != null) put("target_duration", td) }
        val formats = JSONArray()
            .put(f("399", "av01", "none", 1080, 5.0)).put(f("137", "avc1.640028", "none", 1080, 5.0))
            .put(f("136", "avc1.4d401f", "none", 720, 5.0)).put(f("270", "avc1", "none", 1080, null))
            .put(f("140", "none", "mp4a.40.2", 0, 5.0, "original (default)"))
        val v = Pieces.pickVideo(formats)!!
        assertEquals("https://x/137", v.url); assertEquals(5.0, v.pieceSec, 0.0)
        assertEquals("https://x/140", Pieces.pickAudio(formats, small = false)!!.url)
        assertNull(Pieces.pickVideo(JSONArray().put(f("270", "avc1", "none", 1080, null))))
    }
}
