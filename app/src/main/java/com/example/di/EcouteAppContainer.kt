package com.example.di

import android.content.Context
import android.content.Intent
import androidx.annotation.OptIn
import androidx.core.content.ContextCompat
import androidx.lifecycle.ViewModelProvider
import androidx.media3.common.util.UnstableApi
import com.example.MainActivity
import com.example.audio.AudioPlaybackController
import com.example.audio.AudioSamplePlayer
import com.example.audio.DiskAudioCacheGateway
import com.example.audio.PlaybackService
import com.example.contracts.AppContainer
import com.example.contracts.AudioSamplePlayerGateway
import com.example.contracts.BenchmarkReportGateway
import com.example.contracts.DeviceHardwareProbe
import com.example.contracts.ModelCatalogProvider
import com.example.contracts.ModelRecordStore
import com.example.contracts.PlaybackServiceStarter
import com.example.contracts.ReadingEngineContract
import com.example.contracts.TranslationJobStore
import com.example.data.AppDatabase
import com.example.data.BookImporter
import com.example.data.LibraryRepository
import com.example.data.RoomBenchmarkReportGateway
import com.example.data.RoomModelRecordStore
import com.example.data.RoomPlaybackPersistenceGateway
import com.example.data.RoomRecentActivityGateway
import com.example.data.RoomSentenceTranslationCacheStore
import com.example.data.RoomTranslationJobStore
import com.example.data.RoomVocabularyLookupStore
import com.example.data.SettingsRepository
import com.example.data.importengine.PdfDocumentParser
import com.example.domain.DeviceHardwareInfo
import com.example.domain.MemoryDiagnostics
import com.example.domain.PlaybackStatus
import com.example.models.ModelCatalog
import com.example.models.ModelRepository
import com.example.models.ModelStorageManager
import com.example.reading.ReadingSessionCoordinator
import com.example.runtime.AndroidDeviceHardwareProbe
import com.example.runtime.LocalTaskCoordinator
import com.example.runtime.RuntimeMemoryGovernor
import com.example.runtime.UnifiedLocalRuntime
import com.example.transcription.SpeechTranscriptionManager
import com.example.translation.FileTranslationRepository
import com.example.translation.TranslationEngineManager
import com.example.tts.TtsEngineManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * Composition root wiring all decoupled subsystems, persistence gateways, domain models,
 * unified lifecycle runtime kernel, and ViewModel factories into the [AppContainer] contract.
 */
@OptIn(UnstableApi::class)
class EcouteAppContainer(
    context: Context,
    private val appScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
) : AppContainer {

    private val appContext: Context = context.applicationContext

    val database: AppDatabase = AppDatabase.getInstance(appContext)
    override val settingsRepository: SettingsRepository = SettingsRepository(appContext)
    override val storageManager: ModelStorageManager = ModelStorageManager(appContext)
    override val modelCatalog: ModelCatalogProvider = ModelCatalog
    override val hardwareProbe: DeviceHardwareProbe = AndroidDeviceHardwareProbe(appContext)
    override val modelRecordStore: ModelRecordStore = RoomModelRecordStore(database.modelRecordDao())
    override val taskCoordinator: LocalTaskCoordinator = LocalTaskCoordinator(appScope)
    override val ttsEngineManager: TtsEngineManager = TtsEngineManager(
        context = appContext,
        storageManager = storageManager,
        modelCatalog = modelCatalog,
        hardwareProbe = hardwareProbe
    )

    private val recentActivityGateway = RoomRecentActivityGateway(database.recentActivityDao())
    private val playbackPersistenceGateway = RoomPlaybackPersistenceGateway(database.bookDao())
    private val sentenceCacheStore = RoomSentenceTranslationCacheStore(database.bookDao())
    private val vocabularyLookupStore = RoomVocabularyLookupStore(database.vocabularyDao())
    override val translationJobStore: TranslationJobStore = RoomTranslationJobStore(database.translationJobDao())
    override val benchmarkReportGateway: BenchmarkReportGateway = RoomBenchmarkReportGateway(database.benchmarkReportDao())
    override val audioSamplePlayer: AudioSamplePlayerGateway = AudioSamplePlayer()
    private val diskAudioCacheGateway = DiskAudioCacheGateway { storageManager.audioCacheRoot }
    private val bookImporter = BookImporter(appContext)

    override val libraryRepository: LibraryRepository = LibraryRepository(
        bookDao = database.bookDao(),
        vocabularyDao = database.vocabularyDao(),
        bookImporter = bookImporter,
        context = appContext,
        recentActivityGateway = recentActivityGateway
    )

    override val speechTranscriptionManager: SpeechTranscriptionManager = SpeechTranscriptionManager(
        context = appContext,
        storageManager = storageManager,
        modelCatalog = modelCatalog,
        libraryGateway = libraryRepository,
        recentActivityGateway = recentActivityGateway,
        taskCoordinator = taskCoordinator,
        settingsGateway = settingsRepository,
        hardwareProbe = hardwareProbe
    )

    override val modelRepository: ModelRepository = ModelRepository(
        context = appContext,
        modelRecordStore = modelRecordStore,
        storageManager = storageManager,
        modelCatalog = modelCatalog,
        verifiers = listOf(ttsEngineManager, speechTranscriptionManager),
        isModelActiveInRuntime = { modelId ->
            ttsEngineManager.runtimeState.value.loadedModelId == modelId ||
                speechTranscriptionManager.state.value.loadedAsrModelId == modelId
        },
        taskCoordinator = taskCoordinator,
        hardwareProbe = hardwareProbe
    )

    override val translationEngineManager: TranslationEngineManager = TranslationEngineManager(
        sentenceCacheStore = sentenceCacheStore,
        vocabularyLookupStore = vocabularyLookupStore
    )

    override val fileTranslationRepository: FileTranslationRepository = FileTranslationRepository(
        context = appContext,
        jobStore = translationJobStore,
        documentImportGateway = bookImporter,
        recentActivityGateway = recentActivityGateway,
        taskCoordinator = taskCoordinator
    )

    private val isTtsBusyCheck: () -> Boolean = {
        val st = playbackController.state.value.status
        st == PlaybackStatus.PLAYING ||
            st == PlaybackStatus.BUFFERING ||
            ttsEngineManager.runtimeState.value.isLoading
    }

    override val memoryGovernor: RuntimeMemoryGovernor = RuntimeMemoryGovernor(
        context = appContext,
        scope = appScope,
        isTtsBusyProvider = isTtsBusyCheck,
        isTtsLoadedProvider = { ttsEngineManager.isEngineLoaded },
        releaseTtsEngine = { ttsEngineManager.releaseActiveEngine() },
        isAsrBusyProvider = { speechTranscriptionManager.isTranscribing },
        isAsrLoadedProvider = { speechTranscriptionManager.isAsrLoaded },
        releaseAsrEngine = { speechTranscriptionManager.releaseActiveEngine() },
        hardwareProbe = hardwareProbe,
        isTranslationBusyProvider = { translationEngineManager.isBusy },
        isTranslationLoadedProvider = { translationEngineManager.isSessionLoaded },
        suspendTranslationEngine = { reason -> translationEngineManager.suspendEngine(reason) },
        suspendTtsEngine = { reason -> ttsEngineManager.suspendEngine(reason) },
        suspendAsrEngine = { reason -> speechTranscriptionManager.suspendEngine(reason) }
    )

    override val localRuntimeKernel: UnifiedLocalRuntime = UnifiedLocalRuntime(
        taskCoordinator = taskCoordinator,
        memoryGovernor = memoryGovernor,
        ttsLifecycle = ttsEngineManager,
        asrLifecycle = speechTranscriptionManager,
        translationLifecycle = translationEngineManager,
        hardwareProbe = hardwareProbe,
        isTtsBusyProvider = isTtsBusyCheck,
        isAsrBusyProvider = { speechTranscriptionManager.isTranscribing },
        isTranslationBusyProvider = { translationEngineManager.isBusy },
        scope = appScope
    )

    override val playbackController: AudioPlaybackController = AudioPlaybackController(
        context = appContext,
        persistenceGateway = playbackPersistenceGateway,
        settingsGateway = settingsRepository,
        audioCacheGateway = diskAudioCacheGateway,
        ttsRuntimeGateway = ttsEngineManager,
        recentActivityGateway = recentActivityGateway,
        taskCoordinator = taskCoordinator,
        playbackServiceStarter = PlaybackServiceStarter {
            val intent = Intent(appContext, PlaybackService::class.java)
            ContextCompat.startForegroundService(appContext, intent)
        },
        runtimeKernel = localRuntimeKernel
    )

    override val hardwareInfo: DeviceHardwareInfo by lazy {
        hardwareProbe.getDeviceHardwareInfo()
    }

    override val readingCoordinatorFactory: (CoroutineScope) -> ReadingEngineContract = { vmScope ->
        ReadingSessionCoordinator(
            scope = vmScope,
            libraryContentGateway = libraryRepository,
            settingsGateway = settingsRepository,
            translationGateway = translationEngineManager,
            playbackGateway = playbackController,
            runtimeKernel = localRuntimeKernel
        )
    }

    override val viewModelFactory: ViewModelProvider.Factory by lazy {
        EcouteViewModelFactory(
            container = this,
            evaluateModelCompatibility = { spec ->
                MemoryDiagnostics.evaluateModelCompatibility(spec, hardwareProbe.getDeviceHardwareInfo())
            }
        )
    }

    init {
        ttsEngineManager.attachRuntimeKernel(localRuntimeKernel)
        speechTranscriptionManager.attachRuntimeKernel(localRuntimeKernel)
        translationEngineManager.attachRuntimeKernel(localRuntimeKernel)
        ttsEngineManager.setOnActivityCallback { memoryGovernor.markTtsActivity() }
        speechTranscriptionManager.setOnActivityCallback { memoryGovernor.markAsrActivity() }
        memoryGovernor.startMonitoring()
    }

    fun initializePdfSubsystem() {
        PdfDocumentParser.ensurePdfBoxInitialized(appContext)
    }

    fun startBackgroundMaintenance() {
        appScope.launch {
            diskAudioCacheGateway.pruneIfOversized()
            libraryRepository.seedStarterBooksIfEmpty()
            modelRepository.reconcileStorageOnStartup()
            fileTranslationRepository.reconcileOnStartup()
            translationEngineManager.refreshAllStatuses()
        }
    }

    fun handleTrimMemory(level: Int) {
        appScope.launch {
            localRuntimeKernel.onMemoryPressure(level)
        }
    }

    override fun createMainActivityLaunchIntent(): Intent =
        Intent(appContext, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
}
