package com.example.ui.screens

import android.app.Application
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.AndroidUiDispatcher
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import androidx.compose.ui.unit.dp
import com.example.ui.components.LocalAcousticWaveAnimationEnabled
import com.example.domain.Book
import com.example.domain.Chapter
import com.example.domain.PlaybackStatus
import com.example.domain.PlaybackUiState
import com.example.domain.ReaderUiState
import com.example.domain.ReadingTrackingState
import com.example.domain.Sentence
import com.example.domain.TranslationManagerUiState
import com.example.domain.UserSettings
import com.example.domain.WordTimingSource
import com.example.ui.theme.EcouteTheme
import kotlin.coroutines.ContinuationInterceptor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain
import org.junit.rules.TestRule
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class ReaderTrackingUiTest {

    private val logComposeMainDispatchFlagsRule = TestRule { base, description ->
        object : org.junit.runners.model.Statement() {
            override fun evaluate() {
                val mainContext = AndroidUiDispatcher.Main
                val dispatcher = mainContext[ContinuationInterceptor] as? AndroidUiDispatcher
                    ?: error("Compose Main context has no AndroidUiDispatcher")
                val scheduledTrampolineDispatch =
                    ReflectionHelpers.getField<Boolean>(dispatcher, "scheduledTrampolineDispatch")
                val scheduledFrameDispatch =
                    ReflectionHelpers.getField<Boolean>(dispatcher, "scheduledFrameDispatch")

                println(
                    "COMPOSE_MAIN_DISPATCH_FLAGS " +
                        "test=${description.methodName} " +
                        "scheduledTrampolineDispatch=$scheduledTrampolineDispatch " +
                        "scheduledFrameDispatch=$scheduledFrameDispatch"
                )
                base.evaluate()
            }
        }
    }

    private val composeRule = createComposeRule()

    @get:Rule
    val ruleChain: TestRule = RuleChain
        .outerRule(logComposeMainDispatchFlagsRule)
        .around(composeRule)

    @Test
    fun `cumulative orange highlights stay on already read words freeze on pause and clear on stop`() {
        val book = Book(
            id = "ui_book",
            title = "UI Sync Book",
            author = "Écoute",
            sourceType = "TXT",
            sourceLanguage = "en",
            totalChapters = 1,
            totalSentences = 3
        )
        val sentences = listOf(
            Sentence(1L, "ui_book", 0, 0, 0, "Bonjour monde.", "Bonjour monde."),
            Sentence(2L, "ui_book", 0, 1, 0, "Encore une belle phrase.", "Encore une belle phrase."),
            Sentence(3L, "ui_book", 0, 2, 1, "Second paragraph begins.", "Second paragraph begins.")
        )
        var playback by mutableStateOf(
            PlaybackUiState(
                status = PlaybackStatus.PLAYING,
                bookId = book.id,
                chapterIndex = 0,
                sentenceIndex = 1,
                paragraphIndex = 0,
                totalSentencesInChapter = 3,
                currentSentenceText = sentences[1].originalText,
                activeWordStartChar = sentences[1].originalText.indexOf("belle"),
                activeWordEndChar = sentences[1].originalText.indexOf("belle") + 5,
                tracking = ReadingTrackingState(
                    sessionId = 10L,
                    bookId = book.id,
                    chapterIndex = 0,
                    sessionStartSentenceIndex = 0,
                    activeParagraphIndex = 0,
                    activeSentenceIndex = 1,
                    activeWordStartChar = sentences[1].originalText.indexOf("belle"),
                    activeWordEndChar = sentences[1].originalText.indexOf("belle") + 5,
                    reachedWordEndCharInSentence = sentences[1].originalText.indexOf("belle") + 5,
                    timingSource = WordTimingSource.ENGINE_NATIVE,
                    isActivelySpeaking = true
                )
            )
        )

        composeRule.setContent {
            CompositionLocalProvider(LocalAcousticWaveAnimationEnabled provides false) {
                EcouteTheme(darkTheme = false) {
                    ReaderScreen(
                    state = ReaderUiState(
                        book = book,
                        chapters = listOf(Chapter(1L, book.id, 0, "Ch 1", 3)),
                        activeChapterIndex = 0,
                        sentences = sentences
                    ),
                    settings = UserSettings(nightMode = false),
                    playbackState = playback,
                    translationManagerState = TranslationManagerUiState(),
                    wordLookupSheet = null,
                    onSelectChapter = {},
                    onToggleBookLanguage = {},
                    onPlayFromSentence = {},
                    onTogglePlayChapter = {},
                    onNextSentence = {},
                    onPrevSentence = {},
                    onSpeedSelected = {},
                    onToggleInlineTranslations = {},
                    onTranslateOrToggleSentence = {},
                    onTranslateOrToggleParagraph = { _, _ -> },
                    onSaveSentenceVocab = { _, _ -> },
                    onWordTapped = { _, _ -> },
                    onPronounceWord = {},
                    onSaveWordVocab = {},
                    onDismissWordSheet = {},
                    onToggleSearch = {},
                    onSearchQueryChange = {},
                    onJumpToSearchResult = {},
                    onFontSizeChange = {},
                    onLineHeightChange = {},
                    onNightModeChange = {},
                    onDownloadTranslationPack = {},
                    onDismissTranslationError = {},
                    onOpenFullPlayer = {},
                    isImmersive = false,
                    onToggleImmersive = {}
                    )
                }
            }
        }

        composeRule.mainClock.advanceTimeBy(250)
        composeRule.onNode(
            SemanticsMatcher.expectValue(
                ReadHighlightedWordsKey,
                listOf("Bonjour", "monde", "Encore", "une")
            )
        ).assertExists()
        composeRule.onNode(
            SemanticsMatcher.expectValue(CurrentHighlightedWordKey, "belle")
        ).assertExists()

        composeRule.runOnIdle {
            playback = playback.copy(
                status = PlaybackStatus.PAUSED,
                tracking = playback.tracking.copy(isActivelySpeaking = false)
            )
        }
        composeRule.mainClock.advanceTimeBy(250)
        composeRule.onNode(
            SemanticsMatcher.expectValue(
                ReadHighlightedWordsKey,
                listOf("Bonjour", "monde", "Encore", "une")
            )
        ).assertExists()
        composeRule.onNode(
            SemanticsMatcher.expectValue(CurrentHighlightedWordKey, "belle")
        ).assertExists()

        composeRule.runOnIdle {
            playback = PlaybackUiState(status = PlaybackStatus.IDLE)
        }
        composeRule.mainClock.advanceTimeBy(250)
        val p0Node = composeRule.onNodeWithTag("reader_paragraph_text_0").fetchSemanticsNode()
        assertEquals(emptyList<String>(), p0Node.config[ReadHighlightedWordsKey])
        assertNull(p0Node.config.getOrNull(CurrentHighlightedWordKey))
    }

    @Test
    fun `smart auto scroll follows paragraph transitions during playing and halts on pause`() {
        val book = Book(
            id = "scroll_book",
            title = "Scroll Book",
            author = "Écoute",
            sourceType = "TXT",
            sourceLanguage = "en",
            totalChapters = 1,
            totalSentences = 10
        )
        val sentences = (0 until 10).map { idx ->
            Sentence(
                id = (idx + 1).toLong(),
                bookId = book.id,
                chapterIndex = 0,
                sentenceIndex = idx,
                paragraphIndex = idx,
                originalText = "Paragraph $idx carries enough calm explanatory text to fill multiple vertical lines cleanly on a phone screen.",
                spokenText = "Paragraph $idx carries enough calm explanatory text to fill multiple vertical lines cleanly on a phone screen."
            )
        }

        var playback by mutableStateOf(
            PlaybackUiState(
                status = PlaybackStatus.PLAYING,
                bookId = book.id,
                chapterIndex = 0,
                sentenceIndex = 0,
                paragraphIndex = 0,
                totalSentencesInChapter = sentences.size,
                currentSentenceText = sentences[0].originalText,
                activeWordStartChar = 0,
                activeWordEndChar = 9,
                tracking = ReadingTrackingState(
                    sessionId = 20L,
                    bookId = book.id,
                    chapterIndex = 0,
                    sessionStartSentenceIndex = 0,
                    activeParagraphIndex = 0,
                    activeSentenceIndex = 0,
                    activeWordStartChar = 0,
                    activeWordEndChar = 9,
                    reachedWordEndCharInSentence = 9,
                    timingSource = WordTimingSource.ENGINE_NATIVE,
                    isActivelySpeaking = true
                )
            )
        )

        composeRule.setContent {
            CompositionLocalProvider(LocalAcousticWaveAnimationEnabled provides false) {
                EcouteTheme(darkTheme = true) {
                    Box(modifier = Modifier.size(width = 360.dp, height = 520.dp)) {
                        ReaderScreen(
                        state = ReaderUiState(
                            book = book,
                            chapters = listOf(Chapter(1L, book.id, 0, "Ch 1", sentences.size)),
                            activeChapterIndex = 0,
                            sentences = sentences
                        ),
                        settings = UserSettings(nightMode = true),
                        playbackState = playback,
                        translationManagerState = TranslationManagerUiState(),
                        wordLookupSheet = null,
                        onSelectChapter = {},
                        onToggleBookLanguage = {},
                        onPlayFromSentence = {},
                        onTogglePlayChapter = {},
                        onNextSentence = {},
                        onPrevSentence = {},
                        onSpeedSelected = {},
                        onToggleInlineTranslations = {},
                        onTranslateOrToggleSentence = {},
                        onTranslateOrToggleParagraph = { _, _ -> },
                        onSaveSentenceVocab = { _, _ -> },
                        onWordTapped = { _, _ -> },
                        onPronounceWord = {},
                        onSaveWordVocab = {},
                        onDismissWordSheet = {},
                        onToggleSearch = {},
                        onSearchQueryChange = {},
                        onJumpToSearchResult = {},
                        onFontSizeChange = {},
                        onLineHeightChange = {},
                        onNightModeChange = {},
                        onDownloadTranslationPack = {},
                        onDismissTranslationError = {},
                        onOpenFullPlayer = {},
                        isImmersive = false,
                        onToggleImmersive = {}
                        )
                    }
                }
            }
        }

        composeRule.runOnIdle {
            playback = playback.copy(
                sentenceIndex = 7,
                paragraphIndex = 7,
                currentSentenceText = sentences[7].originalText,
                tracking = playback.tracking.copy(
                    activeParagraphIndex = 7,
                    activeSentenceIndex = 7
                )
            )
        }
        composeRule.mainClock.advanceTimeBy(2_000)
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("reader_paragraph_text_7").assertIsDisplayed()

        composeRule.runOnIdle {
            playback = playback.copy(
                status = PlaybackStatus.PAUSED,
                sentenceIndex = 0,
                paragraphIndex = 0,
                currentSentenceText = sentences[0].originalText,
                tracking = playback.tracking.copy(
                    activeParagraphIndex = 0,
                    activeSentenceIndex = 0,
                    isActivelySpeaking = false
                )
            )
        }
        composeRule.mainClock.advanceTimeBy(500)
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("reader_paragraph_text_7").assertIsDisplayed()

        composeRule.runOnIdle {
            playback = playback.copy(
                status = PlaybackStatus.PLAYING,
                sentenceIndex = 7,
                paragraphIndex = 7,
                currentSentenceText = sentences[7].originalText,
                tracking = playback.tracking.copy(
                    activeParagraphIndex = 7,
                    activeSentenceIndex = 7,
                    isActivelySpeaking = true
                )
            )
        }
        composeRule.mainClock.advanceTimeBy(2_000)
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("reader_paragraph_text_7").performTouchInput {
            swipeDown(startY = top, endY = bottom + 220f, durationMillis = 180L)
        }
        composeRule.mainClock.advanceTimeBy(500)
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("reader_return_to_audio_button").assertIsDisplayed()
    }
}
