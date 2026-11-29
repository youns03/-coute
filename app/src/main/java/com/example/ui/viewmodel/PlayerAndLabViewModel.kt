package com.example.ui.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.example.contracts.AudioSamplePlayerGateway
import com.example.contracts.BenchmarkReportGateway
import com.example.contracts.LibraryContentGateway
import com.example.contracts.ModelCatalogProvider
import com.example.contracts.ModelRepositoryGateway
import com.example.contracts.ModelStorageGateway
import com.example.contracts.PlaybackGateway
import com.example.contracts.SettingsGateway
import com.example.contracts.TtsRuntimeGateway
import com.example.domain.BenchmarkCorpus
import com.example.domain.BenchmarkItem
import com.example.domain.BenchmarkLabUiState
import com.example.domain.BenchmarkReport
import com.example.domain.Book
import com.example.domain.EngineRuntimeState
import com.example.domain.ModelCompatibilityReport
import com.example.domain.ModelSpec
import com.example.domain.ModelUiEntry
import com.example.domain.PlaybackUiState
import com.example.domain.UserSettings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

class PlayerAndLabViewModel(
    private val playbackController: PlaybackGateway,
    private val ttsEngineManager: TtsRuntimeGateway,
    private val benchmarkGateway: BenchmarkReportGateway,
    private val settingsRepo: SettingsGateway,
    private val libraryRepo: LibraryContentGateway,
    private val modelRepo: ModelRepositoryGateway,
    private val storageManager: ModelStorageGateway,
    private val modelCatalog: ModelCatalogProvider,
    private val audioSamplePlayer: AudioSamplePlayerGateway,
    private val evaluateModelCompatibility: (ModelSpec) -> ModelCompatibilityReport
) : ViewModel() {

    val playbackState: StateFlow<PlaybackUiState> = playbackController.state
    val engineRuntimeState: StateFlow<EngineRuntimeState> = ttsEngineManager.runtimeState
    val settings: StateFlow<UserSettings> = settingsRepo.settingsFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), UserSettings())

    @OptIn(ExperimentalCoroutinesApi::class)
    val activeBook: StateFlow<Book?> = playbackState
        .map { it.bookId }
        .distinctUntilChanged()
        .flatMapLatest { id ->
            if (id.isNullOrBlank() || id == "_standalone_") flowOf(null)
            else libraryRepo.observeBook(id)
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)

    val installedModels: StateFlow<List<ModelUiEntry>> = modelRepo
        .observeModels(settingsRepo.settingsFlow.map { it.activeModelId })
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val benchmarkReports: StateFlow<List<BenchmarkReport>> = benchmarkGateway.observeAll()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    private val _labState = MutableStateFlow(BenchmarkLabUiState())
    val labState: StateFlow<BenchmarkLabUiState> = _labState.asStateFlow()

    private var wavPlayJob: Job? = null

    fun togglePlayPause() = playbackController.togglePlayPause()
    fun stop() = playbackController.stop()
    fun nextSentence() = playbackController.nextSentence()
    fun previousSentence() = playbackController.previousSentence()
    fun nextParagraph() = playbackController.nextParagraph()
    fun previousParagraph() = playbackController.previousParagraph()
    fun seekRelativeSeconds(deltaSeconds: Int) = playbackController.seekRelativeSeconds(deltaSeconds)
    fun replaySentence() = playbackController.replayCurrentSentence()
    fun toggleRepeatSentence() = playbackController.toggleRepeatCurrentSentence()
    fun setPlaybackSpeed(speed: Float) = playbackController.setPlaybackSpeed(speed)
    fun setActiveVoice(voiceId: String) = playbackController.setActiveVoice(voiceId)
    fun startSleepTimerMinutes(minutes: Int) = playbackController.startSleepTimerMinutes(minutes)
    fun startEndOfChapterSleepTimer() = playbackController.startEndOfChapterSleepTimer()
    fun cancelSleepTimer() = playbackController.cancelSleepTimer()

    fun runSingleBenchmark(modelId: String, item: BenchmarkItem, speed: Float = 1.0f) {
        if (_labState.value.isRunning) return
        val spec = modelCatalog.findById(modelId) ?: return
        viewModelScope.launch {
            playbackController.stop()
            _labState.value = BenchmarkLabUiState(
                isRunning = true,
                currentStepLabel = "جاري اختبار ${spec.displayName} على: ${item.categoryAr}"
            )
            val res = ttsEngineManager.runBenchmarkItem(
                spec = spec,
                item = item,
                acceleratorMode = settings.value.acceleratorMode,
                speedFactor = speed
            )
            res.onSuccess { report ->
                benchmarkGateway.insert(report)
                _labState.value = BenchmarkLabUiState(isRunning = false)
            }.onFailure { err ->
                _labState.value = BenchmarkLabUiState(
                    isRunning = false,
                    lastError = err.message ?: "فشل تشغيل الاختبار المرجعي"
                )
            }
        }
    }

    fun runFullSuiteOnInstalledModels() {
        if (_labState.value.isRunning) return
        viewModelScope.launch {
            playbackController.stop()
            val readyModels = modelCatalog.ttsModels.filter {
                storageManager.verifyInstalledPackage(it, verifyIntegrity = true) &&
                    evaluateModelCompatibility(it).isSupported
            }
            if (readyModels.isEmpty()) {
                _labState.value = BenchmarkLabUiState(
                    lastError = "لا يوجد أي نموذج صوتي مثبت بعد. نزّل Kokoro أو Piper من إدارة النماذج أولاً."
                )
                return@launch
            }
            _labState.value = BenchmarkLabUiState(isRunning = true, currentStepLabel = "بدء اختبار المرحلة صفر...")
            for (spec in readyModels) {
                for (item in BenchmarkCorpus.items) {
                    _labState.value = BenchmarkLabUiState(
                        isRunning = true,
                        currentStepLabel = "${spec.displayName} — ${item.categoryFr}"
                    )
                    val res = ttsEngineManager.runBenchmarkItem(
                        spec = spec,
                        item = item,
                        acceleratorMode = settings.value.acceleratorMode,
                        speedFactor = 1.0f
                    )
                    res.onSuccess { benchmarkGateway.insert(it) }
                        .onFailure { err ->
                            _labState.value = _labState.value.copy(lastError = "${spec.id}: ${err.message}")
                        }
                }
            }
            _labState.value = _labState.value.copy(isRunning = false, currentStepLabel = "")
        }
    }

    fun playSavedWavSample(path: String) {
        wavPlayJob?.cancel()
        val file = File(path)
        if (!file.exists() || !file.isFile) {
            _labState.value = _labState.value.copy(lastError = "ملف العينة الصوتية غير موجود.")
            return
        }
        wavPlayJob = viewModelScope.launch {
            _labState.value = _labState.value.copy(playingSamplePath = path, lastError = null)
            try {
                audioSamplePlayer.playWavFile(path)
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                _labState.value = _labState.value.copy(
                    lastError = t.message ?: "تعذر تشغيل ملف العينة"
                )
            } finally {
                withContext(NonCancellable) {
                    if (_labState.value.playingSamplePath == path) {
                        _labState.value = _labState.value.copy(playingSamplePath = null)
                    }
                }
            }
        }
    }

    fun clearBenchmarkReports() {
        viewModelScope.launch {
            benchmarkGateway.clearAll()
        }
    }

    fun releaseEngineFromRam() {
        viewModelScope.launch {
            playbackController.stop()
            ttsEngineManager.releaseActiveEngine()
        }
    }
}
