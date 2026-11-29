package com.example.ui.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.example.contracts.ReadingEngineContract
import com.example.domain.PlaybackUiState
import com.example.domain.ReaderUiState
import com.example.domain.Sentence
import com.example.domain.TranslationManagerUiState
import com.example.domain.UserSettings
import com.example.domain.WordLookupSheetState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.StateFlow

class ReaderViewModel(
    readingCoordinatorFactory: (CoroutineScope) -> ReadingEngineContract
) : ViewModel() {

    private val coordinator: ReadingEngineContract = readingCoordinatorFactory(viewModelScope)

    val wordLookupSheet: StateFlow<WordLookupSheetState?> = coordinator.wordLookupSheet
    val settings: StateFlow<UserSettings> = coordinator.settings
    val playbackState: StateFlow<PlaybackUiState> = coordinator.playbackState
    val translationManagerState: StateFlow<TranslationManagerUiState> = coordinator.translationManagerState
    val readerState: StateFlow<ReaderUiState> = coordinator.readerState

    fun openBook(bookId: String) = coordinator.openBook(bookId)
    fun selectChapter(chapterIndex: Int) = coordinator.selectChapter(chapterIndex)
    fun toggleBookSourceLanguage() = coordinator.toggleBookSourceLanguage()
    fun playFromSentence(sentence: Sentence) = coordinator.playFromSentence(sentence)
    fun togglePlayCurrentChapter() = coordinator.togglePlayCurrentChapter()
    fun toggleInlineTranslations() = coordinator.toggleInlineTranslations()
    fun toggleOrTranslateSentence(sentence: Sentence) = coordinator.toggleOrTranslateSentence(sentence)
    fun translateOrToggleParagraph(paragraphIndex: Int, paragraphSentences: List<Sentence>) =
        coordinator.translateOrToggleParagraph(paragraphIndex, paragraphSentences)
    fun onWordTapped(rawWord: String, sentence: Sentence) = coordinator.onWordTapped(rawWord, sentence)
    fun pronounceSelectedWord(word: String) = coordinator.pronounceSelectedWord(word)
    fun saveSelectedWordToVocab() = coordinator.saveSelectedWordToVocab()
    fun saveSentenceToVocab(sentence: Sentence, arabic: String) =
        coordinator.saveSentenceToVocab(sentence, arabic)
    fun saveParagraphToVocab(paragraphSentences: List<Sentence>, arabic: String) =
        coordinator.saveParagraphToVocab(paragraphSentences, arabic)
    fun dismissWordLookup() = coordinator.dismissWordLookup()
    fun dismissTranslationError() = coordinator.dismissTranslationError()
    fun toggleSearch() = coordinator.toggleSearch()
    fun updateSearchQuery(query: String) = coordinator.updateSearchQuery(query)
    fun jumpToSearchResult(sentence: Sentence) = coordinator.jumpToSearchResult(sentence)
    fun setPlaybackSpeed(speed: Float) = coordinator.setPlaybackSpeed(speed)
    fun setFontSize(sizeSp: Float) = coordinator.setFontSize(sizeSp)
    fun setLineHeight(mult: Float) = coordinator.setLineHeight(mult)
    fun setNightMode(enabled: Boolean) = coordinator.setNightMode(enabled)
    fun downloadActiveBookTranslationPack() = coordinator.downloadActiveBookTranslationPack()
}
