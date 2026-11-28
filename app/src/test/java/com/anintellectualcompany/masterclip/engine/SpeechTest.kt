package com.anintellectualcompany.masterclip.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SpeechTest {
    @Test fun commonEnglishTermsWrittenInHindiUseTheirEnglishSpelling() {
        assertEquals("video editing game ready clip save round captions",
            Speech.parse("hi\n0\t4000\tवीडियो एडिटिंग गेम रेडी क्लिप सेव राउंड कैप्शन्स\n").words.single().text)
    }

    @Test fun closelySpacedHindiWordsDoNotOverlap() {
        val words = Speech.parse("hi\n2500\t2580\tहम\n2550\t3050\tvideo\n").words
        assertEquals(2550L, words.first().endMs)
        assertTrue(words.zipWithNext().all { (a, b) -> a.endMs <= b.startMs })
    }

    @Test fun identicalWordTimestampsStayInOneHighlightGroup() {
        val words = Speech.parse("hi\n5160\t5280\tयह\n5160\t5740\tvideo\n5740\t6250\tबहुत\n").words
        assertEquals(listOf("yeh video", "bahut"), words.map { it.text })
        assertTrue(words.zipWithNext().all { (a, b) -> a.endMs <= b.startMs })
    }

    @Test fun conversionHandlesUnknownWordsNuktaDigitsAndPunctuation() {
        assertEquals("namaste, karna samajhna film 123.",
            Speech.parse("hi\n0\t2000\tनमस्ते, करना समझना फ़िल्म १२३।\n").words.single().text)
    }

    @Test fun existingRomanHinglishAndEnglishStayUnchanged() {
        assertEquals("Bhai GTA 6 is amazing!", Speech.parse("en\n0\t1000\tBhai GTA 6 is amazing!\n").words.single().text)
    }

    @Test fun hindiSpeechBecomesHinglishWithoutChangingEnglishOrTimes() {
        val result = Speech.parse("hi\n100\t500\tभाई\n500\t900\tआज\n900\t1300\tvideo\n1300\t1800\tअच्छा\n1800\t2200\tहै।\n")
        assertEquals(listOf("bhai", "aaj", "video", "accha", "hai."), result.words.map { it.text })
        assertEquals(100L, result.words.first().startMs)
        assertEquals(2200L, result.words.last().endMs)
        assertEquals("hi", result.language)
    }

    @Test fun hindiScriptIsConvertedEvenWhenLanguageWasDetectedAsEnglish() {
        assertEquals("main ready hoon!", Speech.parse("en\n0\t900\tमैं ready हूँ!\n").words.single().text)
    }

    @Test fun wordsAreParsedAndNoiseIsDropped() {
        val raw = "en\n0\t400\t Hello\n400\t900\t [Music]\n900\t1300\t world.\n1300\t1500\t (laughs)\n1500\t1800\t ♪\n1800\t2000\t [_TT_50]\n"
        val r = Speech.parse(raw)
        assertEquals("en", r.language)
        assertEquals(listOf("Hello", "world."), r.words.map { it.text })
        assertEquals(0L, r.words[0].startMs)
    }

    @Test fun wordsNeverOverlap() {
        val raw = "en\n0\t900\tone\n500\t1200\ttwo\n1200\t1300\tthree\n"
        val w = Speech.parse(raw).words
        assertTrue(w.zipWithNext().all { (a, b) -> a.endMs <= b.startMs })
    }

    @Test fun slowCoresAreNotCountedAsFast() {
        assertEquals(2, Device.countFast(List(6) { 1_804_800L } + List(2) { 2_304_000L }, 8))
        assertEquals(4, Device.countFast(listOf(3_200_000L, 2_800_000L, 2_800_000L, 2_800_000L) + List(4) { 2_000_000L }, 8))
        assertEquals(4, Device.countFast(emptyList(), 8))
    }

    @Test fun nullAndEmptyGiveNoWords() {
        assertTrue(Speech.parse(null).words.isEmpty())
        assertTrue(Speech.parse("en\n").words.isEmpty())
    }

    @Test fun aWordIsNotStretchedOverTheSilenceAfterIt() {
        // whisper gave "phone" 11.4 s .. 18.6 s across a music break.
        val w = Speech.parse("en\n11480\t18640\tphone,\n18640\t19160\tthe\n").words
        assertEquals(11480L + 1500L, w.first().endMs)
        assertEquals(18640L, w[1].startMs)
    }

    @Test fun repetitionLoopsAreCut() {
        val raw = "hi\n" + (0 until 12).joinToString("") { "${it * 300}\t${it * 300 + 250}\tहै\n" }
        assertEquals(3, Speech.parse(raw).words.size)
        val phrase = (0 until 8).flatMap { listOf("thank", "you") }.mapIndexed { i, t -> Word(t, i * 300L, i * 300L + 250) }
        assertEquals(listOf("thank", "you", "thank", "you", "thank", "you"), Speech.dropLoops(phrase).map { it.text })
    }

    @Test fun normalRepeatsStay() {
        val words = listOf("no", "no", "no", "please", "go", "go").mapIndexed { i, t -> Word(t, i * 300L, i * 300L + 250) }
        assertEquals(words, Speech.dropLoops(words))
    }

    @Test fun enginePicksForThePhone() {
        val gb = 1_000_000_000L
        assertEquals(SpeechModel.SMALL, Speech.engineFor(CaptionQuality.AUTO, 8 * gb, true, 4).model)
        assertEquals(SpeechModel.BASE, Speech.engineFor(CaptionQuality.AUTO, 4 * gb, true, 4).model)
        assertEquals(SpeechModel.BASE, Speech.engineFor(CaptionQuality.AUTO, 8 * gb, false, 8).model)
        assertEquals(SpeechModel.BASE, Speech.engineFor(CaptionQuality.AUTO, 8 * gb, true, 2).model)
        assertEquals(SpeechModel.BASE, Speech.engineFor(CaptionQuality.FAST, 12 * gb, true, 8).model)
        assertEquals(1, Speech.engineFor(CaptionQuality.FAST, 12 * gb, true, 8).beam)
        assertEquals(SpeechModel.SMALL, Speech.engineFor(CaptionQuality.ACCURATE, 3 * gb, false, 2).model)
        assertEquals(5, Speech.engineFor(CaptionQuality.ACCURATE, 8 * gb, true, 4).beam)
    }

    @Test fun wordsAreKeptInsideTheSpeechTheVoiceDetectorHeard() {
        // Real whisper base output on a clip with a 6 s music break (speech resumes at 18.51 s).
        val raw = "en\n11180\t11400\tthis\n11400\t14490\tphone.\n14490\t18650\tThe\n18650\t18990\tfinal\n" +
            "vad\t9140\t11820\nvad\t18510\t21040\n"
        val w = Speech.parse(raw).words
        assertEquals(listOf("this", "phone.", "The", "final"), w.map { it.text })
        assertEquals(11820L + 150, w[1].endMs) // "phone." no longer stays up through the music
        assertEquals(18510L, w[2].startMs)      // "The" no longer shows 4 s early
        assertTrue(w.zipWithNext().all { (a, b) -> a.endMs <= b.startMs })
    }

    @Test fun withoutVoiceDetectorWordsAreUnchanged() {
        val words = listOf(Word("a", 0, 300), Word("b", 5000, 5300))
        assertEquals(words, Speech.snapToSpeech(words, emptyList()))
    }

    @Test fun hindiAlwaysGetsTheHinglishModel() {
        val gb = 1_000_000_000L
        for (q in CaptionQuality.entries) {
            assertEquals(SpeechModel.HINGLISH, Speech.engineFor(q, 3 * gb, false, 2, "hi").model)
            assertEquals(SpeechModel.HINGLISH, Speech.engineFor(q, 12 * gb, true, 8, "ur").model)
        }
        assertEquals(SpeechModel.BASE, Speech.engineFor(CaptionQuality.AUTO, 4 * gb, true, 4, "en").model)
        assertEquals(SpeechModel.SMALL, Speech.engineFor(CaptionQuality.AUTO, 4 * gb, true, 4, "ta").model)
        assertEquals(1, Speech.engineFor(CaptionQuality.FAST, 4 * gb, true, 4, "hi").beam)
    }

    @Test fun everydayHinglishSpellingsKeepCapitalsAndPunctuation() {
        assertEquals("Yeh gaadi nahi, wahan woh wala!", Hinglish.tidy("Yah gaadi nahin, vahaan vah vaala!"))
        assertEquals("Savah yahoo vahaanga", Hinglish.tidy("Savah yahoo vahaanga"))
    }

    @Test fun hindiVideosAreListenedToEvenWithSubtitles() {
        assertTrue(Captions.listenFirst(CaptionLanguage.HINGLISH, "en", emptySet()))
        assertTrue(Captions.listenFirst(CaptionLanguage.AUTO, "hi-IN", emptySet()))
        assertTrue(Captions.listenFirst(CaptionLanguage.AUTO, "en", setOf("hi-orig", "en")))
        assertTrue(!Captions.listenFirst(CaptionLanguage.AUTO, "en", setOf("en-orig", "hi")))
        assertTrue(!Captions.listenFirst(CaptionLanguage.ENGLISH, "hi", setOf("hi-orig")))
    }

    @Test fun listeningWinsOverSubtitlesButSubtitlesAreTheFallback() = kotlinx.coroutines.runBlocking {
        val subs = listOf(Word("subtitle", 0, 500))
        val heard = Captions.chunks(listOf(Word("suna", 0, 500)))
        assertEquals("suna", Captions.forClip(subs, 0, 1000, true) { heard }.single().words.single().text)
        assertEquals("subtitle", Captions.forClip(subs, 0, 1000, true) { emptyList() }.single().words.single().text)
        assertEquals("subtitle", Captions.forClip(subs, 0, 1000) { heard }.single().words.single().text)
    }

    @Test fun aStuckSubtitleWordIsCut() = kotlinx.coroutines.runBlocking {
        val stuck = (0 until 30).map { Word("Oh!", it * 1000L, it * 1000L + 900) }
        assertEquals(3, Captions.forClip(stuck, 0, 30_000) { emptyList() }.size)
    }

    @Test fun headerWithConfidenceAndBrokenHindiLetters() {
        val r = Speech.parse("hi\t0.95\n0\t400\tमुँँँँँँँ\n400\t800\tतागा�\n800\t1200\tभाई\n")
        assertEquals("hi", r.language)
        assertEquals(listOf("mun", "taga", "bhai"), r.words.map { it.text })
    }

    @Test fun noSpeechHeaderGivesNoWords() {
        val r = Speech.parse("\t0\n")
        assertEquals("", r.language)
        assertTrue(r.words.isEmpty())
    }

    @Test
    fun bunchedWordsAreShownOneAfterAnother() {
        val bunched = listOf(
            Word("fuel", 3000, 3120), Word("to", 3001, 3121), Word("nahin", 3002, 3122), Word("ho", 4500, 4700),
        )
        val out = Speech.spreadBunched(bunched)
        assertEquals(bunched.map { it.text }, out.map { it.text })
        assertEquals(3000L, out[0].startMs)
        assertTrue(out.zipWithNext().all { (a, b) -> b.startMs - a.startMs >= 200 && a.endMs <= b.startMs })
        assertEquals(4500L, out[3].startMs)
    }

    @Test
    fun wordsWithTheirOwnTimeAreLeftAlone() {
        val words = listOf(Word("ek", 100, 300), Word("do", 400, 600))
        assertEquals(words, Speech.spreadBunched(words))
    }
}
