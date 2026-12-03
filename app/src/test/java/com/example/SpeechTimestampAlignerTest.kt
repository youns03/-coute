package com.example

import com.example.domain.SpeechTimestampAligner
import com.example.domain.WordTimingSource
import com.example.domain.WordTimestampRange
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SpeechTimestampAlignerTest {

    @Test
    fun `expanded French abbreviation and number map back to original tokens`() {
        val original = "M. Dupont a 12 ans."
        val spoken = "Monsieur Dupont a douze ans."
        val timestamps = spokenWords(spoken)

        val aligned = SpeechTimestampAligner.align(original, spoken, timestamps)

        assertEquals(listOf("M", "Dupont", "a", "12", "ans"), aligned.map { it.word })
        assertEquals(original.indexOf("M."), aligned[0].startChar)
        assertEquals(original.indexOf("12"), aligned[3].startChar)
        assertEquals(original.indexOf("12") + 2, aligned[3].endChar)
        aligned.forEach { timestamp ->
            assertTrue(timestamp.startChar >= 0)
            assertTrue(timestamp.endChar <= original.length)
            assertTrue(timestamp.endChar > timestamp.startChar)
        }
    }

    @Test
    fun `English expansion keeps later words synchronized`() {
        val original = "Dr. Smith has 12 books."
        val spoken = "Doctor Smith has twelve books."
        val timestamps = spokenWords(spoken)

        val aligned = SpeechTimestampAligner.align(original, spoken, timestamps)

        assertEquals(listOf("Dr", "Smith", "has", "12", "books"), aligned.map { it.word })
        assertEquals(original.indexOf("books"), aligned.last().startChar)
        assertEquals(original.indexOf("12"), aligned[3].startChar)
    }

    @Test
    fun `date and number expansions do not steal later repeated words`() {
        val original = "Le 12/05/2026 est deux fois plus long."
        val spoken = "Le douze mai deux mille vingt six est deux fois plus long."
        val timestamps = spokenWords(spoken)

        val aligned = SpeechTimestampAligner.align(original, spoken, timestamps)

        val literalDeuxStart = original.lastIndexOf("deux")
        assertTrue(
            "Literal 'deux' after 'est' must map to original 'deux', not inside '2026'",
            aligned.any { it.startChar == literalDeuxStart && it.word == "deux" }
        )
        val yearStart = original.indexOf("2026")
        val yearSpans = aligned.filter { it.startChar == yearStart }
        assertEquals(1, yearSpans.size)
        assertEquals("2026", yearSpans.first().word)
        assertEquals(original.indexOf("long"), aligned.last().startChar)
    }

    @Test
    fun `currencies Roman numerals and French abbreviations align monotonically`() {
        val original = "Chapitre IV coûte 1 250 € environ."
        val spoken = "Chapitre quatre coûte mille deux cent cinquante euros environ."
        val timestamps = spokenWords(spoken)

        val aligned = SpeechTimestampAligner.align(original, spoken, timestamps)

        assertEquals(original.indexOf("Chapitre"), aligned.first().startChar)
        assertEquals(original.indexOf("environ"), aligned.last().startChar)
        for (i in 1 until aligned.size) {
            assertTrue(aligned[i].startSec >= aligned[i - 1].startSec)
            assertTrue(aligned[i].startChar >= aligned[i - 1].startChar)
        }
    }

    @Test
    fun `unchanged text preserves exact source ranges`() {
        val text = "Bonjour tout le monde."
        val timestamps = spokenWords(text)

        val aligned = SpeechTimestampAligner.align(text, text, timestamps)

        assertEquals(timestamps.map { it.startChar }, aligned.map { it.startChar })
        assertEquals(timestamps.map { it.endChar }, aligned.map { it.endChar })
    }

    @Test
    fun `timeline holds brief inter-word gaps without flicker and preserves reached words on long pause`() {
        val original = "Bonjour, tout va bien."
        val timestamps = listOf(
            WordTimestampRange("Bonjour", 0, 7, 0.10f, 0.45f),
            WordTimestampRange("tout", 9, 13, 0.70f, 0.95f),
            WordTimestampRange("va", 14, 16, 1.65f, 1.85f),
            WordTimestampRange("bien", 17, 21, 1.90f, 2.30f)
        )
        val timeline = SpeechTimestampAligner.buildTimeline(original, original, timestamps)

        val preRoll = timeline.resolveAt(0.01f)
        assertEquals(0, preRoll.activeWordStartChar)
        assertEquals(7, preRoll.reachedWordEndChar)

        val shortGap = timeline.resolveAt(0.58f)
        assertEquals(0, shortGap.activeWordStartChar)
        assertEquals(7, shortGap.activeWordEndChar)
        assertEquals(7, shortGap.reachedWordEndChar)

        val longGap = timeline.resolveAt(1.50f)
        assertEquals(-1, longGap.activeWordStartChar)
        assertEquals(13, longGap.reachedWordEndChar)

        val clamped = timeline.resolveAt(0.20f, minWordIndex = 2)
        assertEquals(14, clamped.activeWordStartChar)
        assertEquals(16, clamped.activeWordEndChar)
    }

    @Test
    fun `prosodic fallback scales duration by word length and punctuation pauses`() {
        val original = "Ah, extraordinarily quiet evening."
        val timeline = SpeechTimestampAligner.buildProsodicFallbackTimeline(original, original, 3.0f)

        assertEquals(WordTimingSource.PROSODIC_FALLBACK, timeline.timingSource)
        assertEquals(listOf("Ah", "extraordinarily", "quiet", "evening"), timeline.alignedWords.map { it.word })

        val ah = timeline.alignedWords[0]
        val extra = timeline.alignedWords[1]
        val quiet = timeline.alignedWords[2]
        assertTrue(
            "Long word 'extraordinarily' must take longer than short 'quiet'",
            (extra.endSec - extra.startSec) > (quiet.endSec - quiet.startSec)
        )
        assertTrue(
            "Trailing comma after 'Ah,' must introduce a pause gap before 'extraordinarily'",
            (extra.startSec - ah.endSec) > 0.1f
        )
    }

    @Test
    fun `stream timestamp merger handles chunk-relative and cumulative replacement outputs`() {
        val spoken = "Bonjour tout le monde."
        val chunk1 = listOf(WordTimestampRange("Bonjour", 0, 7, 0.0f, 0.35f))
        val chunk2Relative = listOf(
            WordTimestampRange("tout", 0, 4, 0.02f, 0.25f),
            WordTimestampRange("le", 5, 7, 0.26f, 0.40f)
        )

        val merged = SpeechTimestampAligner.mergeStreamChunkTimestamps(
            existing = chunk1,
            incoming = chunk2Relative,
            priorAudioDurationSec = 0.40f,
            spokenText = spoken
        )
        assertEquals(3, merged.size)
        assertTrue(merged[1].startSec >= 0.41f)
        assertEquals(spoken.indexOf("tout"), merged[1].startChar)

        val fullSummary = listOf(
            WordTimestampRange("Bonjour", 0, 7, 0.0f, 0.35f),
            WordTimestampRange("tout", 8, 12, 0.42f, 0.65f),
            WordTimestampRange("le", 13, 15, 0.66f, 0.80f),
            WordTimestampRange("monde", 16, 21, 0.82f, 1.15f)
        )
        val replaced = SpeechTimestampAligner.mergeStreamChunkTimestamps(
            existing = merged,
            incoming = fullSummary,
            priorAudioDurationSec = 1.20f,
            spokenText = spoken
        )
        assertEquals(4, replaced.size)
        assertEquals("monde", replaced.last().word)
    }

    private fun spokenWords(text: String): List<WordTimestampRange> {
        val regex = Regex("""[\p{L}\p{N}]+(?:['’\-][\p{L}\p{N}]+)*""")
        return regex.findAll(text).mapIndexed { index, match ->
            WordTimestampRange(
                word = match.value,
                startChar = match.range.first,
                endChar = match.range.last + 1,
                startSec = index.toFloat(),
                endSec = index + 0.5f
            )
        }.toList()
    }
}
