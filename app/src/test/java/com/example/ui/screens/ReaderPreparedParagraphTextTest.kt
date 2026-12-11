package com.example.ui.screens

import com.example.domain.Sentence
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ReaderPreparedParagraphTextTest {

    @Test
    fun `prepared paragraph text keeps normal font weight with zero underline or size overrides`() {
        val sentences = listOf(
            Sentence(
                id = 1L,
                bookId = "b1",
                chapterIndex = 0,
                sentenceIndex = 0,
                paragraphIndex = 0,
                originalText = "Quiet morning light fills the study room.",
                spokenText = "Quiet morning light fills the study room."
            )
        )
        val prepared = buildPreparedParagraphText(sentences)

        assertTrue(
            "Text must not embed SpanStyle size/weight/underline overrides that could alter layout metrics",
            prepared.annotatedString.spanStyles.isEmpty()
        )
        assertEquals(
            listOf("Quiet", "morning", "light", "fills", "the", "study", "room"),
            prepared.words.map { it.word }
        )
    }
}
