package com.example

import android.content.ComponentCallbacks2
import android.content.Context
import android.media.AudioTrack
import android.net.Uri
import android.os.Build
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.audio.AudioPlaybackController
import com.example.audio.AudioTrackHandle
import com.example.audio.AudioTrackHandleFactory
import com.example.audio.DiskAudioCacheGateway
import com.example.contracts.DeviceHardwareProbe
import com.example.contracts.SpeechRecognitionEngine
import com.example.contracts.TaskControls
import com.example.contracts.TranslationEngine
import com.example.contracts.TtsEngine
import com.example.contracts.TtsEngineFactory
import com.example.data.AppDatabase
import com.example.data.BookImporter
import com.example.data.BookEntity
import com.example.data.ChapterEntity
import com.example.data.SentenceEntity
import com.example.data.LibraryRepository
import com.example.data.RoomPlaybackPersistenceGateway
import com.example.data.RoomRecentActivityGateway
import com.example.data.RoomSentenceTranslationCacheStore
import com.example.data.RoomTranslationJobStore
import com.example.data.RoomVocabularyLookupStore
import com.example.data.SettingsRepository
import com.example.domain.AcceleratorMode
import com.example.domain.BookImportOutcome
import com.example.domain.DeviceHardwareInfo
import com.example.domain.EngineLifecyclePhase
import com.example.domain.EngineType
import com.example.domain.LocalTaskPriority
import com.example.domain.LocalTaskStatus
import com.example.domain.LocalTaskType
import com.example.domain.ModelSpec
import com.example.domain.PlaybackStatus
import com.example.domain.RuntimeEngineKind
import com.example.domain.SourceLanguage
import com.example.domain.TranslationChunk
import com.example.domain.TranslationDirection
import com.example.domain.TranslationJob
import com.example.domain.TtsStreamChunk
import com.example.domain.TtsSynthesisResult
import com.example.domain.WordTimestampRange
import com.example.models.ModelCatalog
import com.example.models.ModelStorageManager
import com.example.reading.ReadingSessionCoordinator
import com.example.runtime.LocalTaskCoordinator
import com.example.runtime.RuntimeMemoryGovernor
import com.example.runtime.UnifiedLocalRuntime
import com.example.transcription.DecodedMonoAudio
import com.example.transcription.SpeechTranscriptionManager
import com.example.translation.TranslationEngineManager
import com.example.tts.TtsEngineManager
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers
import java.io.File
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class RuntimeClosureIntegrationTest {

    private lateinit var context: Context
    private lateinit var db: AppDatabase
    private lateinit var settingsRepo: SettingsRepository
    private lateinit var storageManager: ModelStorageManager
    private lateinit var originalSupportedAbis: Array<String>
    private lateinit var runtimeScope: CoroutineScope

    private var availableRamMb = 3_200L
    private val hardwareProbe = object : DeviceHardwareProbe {
        override fun getDeviceHardwareInfo(): DeviceHardwareInfo = DeviceHardwareInfo(
            deviceModel = "ClosureTestDevice",
            primaryAbi = "arm64-v8a",
            supportedAbis = listOf("arm64-v8a", "armeabi-v7a"),
            is64BitSupported = true,
            totalRamMb = 6_144L,
            availableRamMb = availableRamMb,
            androidVersion = "16",
            sdkInt = 36
        )

        override fun getProcessPssMb(): Float = 140f
    }

    @Before
    fun setup() {
        originalSupportedAbis = Build.SUPPORTED_ABIS
        ReflectionHelpers.setStaticField(
            Build::class.java,
            "SUPPORTED_ABIS",
            arrayOf("arm64-v8a", "armeabi-v7a")
        )
        availableRamMb = 3_200L
        context = ApplicationProvider.getApplicationContext()
        runtimeScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        settingsRepo = SettingsRepository(context)
        storageManager = ModelStorageManager(context)
    }

    @After
    fun teardown() {
        runtimeScope.cancel()
        db.close()
        ReflectionHelpers.setStaticField(Build::class.java, "SUPPORTED_ABIS", originalSupportedAbis)
    }

    @Test
    fun `composite offline pipeline imports book extracts text translates and plays synchronized TTS`() = runBlocking {
        val piperSpec = ModelCatalog.findById("piper-fr-siwis-medium")!!
        settingsRepo.setActiveModelId(piperSpec.id)

        val recentGateway = RoomRecentActivityGateway(db.recentActivityDao())
        val libraryRepo = LibraryRepository(
            bookDao = db.bookDao(),
            vocabularyDao = db.vocabularyDao(),
            bookImporter = BookImporter(context),
            context = context,
            recentActivityGateway = recentGateway
        )
        val taskCoordinator = LocalTaskCoordinator(runtimeScope)
        val ttsStreamGate = CompletableDeferred<Unit>()

        val ttsEngineManager = TtsEngineManager(
            context = context,
            storageManager = storageManager,
            modelCatalog = ModelCatalog,
            engineFactories = mapOf(
                EngineType.PIPER_SHERPA_ONNX to TtsEngineFactory { spec ->
                    StreamingFakeTtsEngine(spec, sampleRateHz = 22_050, streamGate = ttsStreamGate)
                }
            ),
            packageVerifier = { it.id == piperSpec.id },
            hardwareProbe = hardwareProbe
        )
        val asrManager = createFakeAsrManager(taskCoordinator)
        val translationManager = TranslationEngineManager(
            sentenceCacheStore = RoomSentenceTranslationCacheStore(db.bookDao()),
            vocabularyLookupStore = RoomVocabularyLookupStore(db.vocabularyDao()),
            engines = mapOf(
                TranslationDirection.FR_TO_AR to OfflineFakeTranslationEngine(TranslationDirection.FR_TO_AR),
                TranslationDirection.EN_TO_AR to OfflineFakeTranslationEngine(TranslationDirection.EN_TO_AR)
            )
        )

        lateinit var playbackController: AudioPlaybackController
        val memoryGovernor = RuntimeMemoryGovernor(
            context = context,
            scope = runtimeScope,
            isTtsBusyProvider = { playbackController.state.value.status == PlaybackStatus.PLAYING },
            isTtsLoadedProvider = { ttsEngineManager.isEngineLoaded },
            releaseTtsEngine = { ttsEngineManager.releaseActiveEngine() },
            isAsrBusyProvider = { asrManager.isTranscribing },
            isAsrLoadedProvider = { asrManager.isAsrLoaded },
            releaseAsrEngine = { asrManager.releaseActiveEngine() },
            hardwareProbe = hardwareProbe,
            isTranslationBusyProvider = { translationManager.isBusy },
            isTranslationLoadedProvider = { translationManager.isSessionLoaded },
            suspendTranslationEngine = { reason -> translationManager.suspendEngine(reason) },
            suspendTtsEngine = { reason -> ttsEngineManager.suspendEngine(reason) },
            suspendAsrEngine = { reason -> asrManager.suspendEngine(reason) }
        )
        val runtimeKernel = UnifiedLocalRuntime(
            taskCoordinator = taskCoordinator,
            memoryGovernor = memoryGovernor,
            ttsLifecycle = ttsEngineManager,
            asrLifecycle = asrManager,
            translationLifecycle = translationManager,
            hardwareProbe = hardwareProbe,
            isTtsBusyProvider = { playbackController.state.value.status == PlaybackStatus.PLAYING },
            isAsrBusyProvider = { asrManager.isTranscribing },
            isTranslationBusyProvider = { translationManager.isBusy },
            scope = runtimeScope
        )
        ttsEngineManager.attachRuntimeKernel(runtimeKernel)
        asrManager.attachRuntimeKernel(runtimeKernel)
        translationManager.attachRuntimeKernel(runtimeKernel)

        val tracks = Collections.synchronizedList(mutableListOf<RecordingAudioTrack>())
        playbackController = AudioPlaybackController(
            context = context,
            persistenceGateway = RoomPlaybackPersistenceGateway(db.bookDao()),
            settingsGateway = settingsRepo,
            audioCacheGateway = DiskAudioCacheGateway { storageManager.audioCacheRoot },
            ttsRuntimeGateway = ttsEngineManager,
            trackFactory = AudioTrackHandleFactory { RecordingAudioTrack().also { tracks += it } to false },
            recentActivityGateway = recentGateway,
            taskCoordinator = taskCoordinator,
            runtimeKernel = runtimeKernel
        )

        val tempBook = File.createTempFile("ecoute_composite_", ".txt", context.cacheDir).apply {
            writeText(
                """
                Chapitre 1: Le matin
                Bonjour tout le monde. La lecture commence maintenant.

                Chapitre 2: Le soir
                Bonsoir mes amis. Le calme revient.
                """.trimIndent()
            )
        }

        try {
            val importOutcome = libraryRepo.importBookChecked(Uri.fromFile(tempBook)).getOrThrow()
            val book = importOutcome.book

            val coordinator = ReadingSessionCoordinator(
                scope = runtimeScope,
                libraryContentGateway = libraryRepo,
                settingsGateway = settingsRepo,
                translationGateway = translationManager,
                playbackGateway = playbackController,
                runtimeKernel = runtimeKernel
            )
            // StateFlow uses WhileSubscribed; mirror the ReaderScreen collector in this integration test.
            val readerStateCollector = runtimeScope.launch { coordinator.readerState.collect { } }
            coordinator.openBook(book.id)
            awaitCondition(description = "Imported book reader state did not become ready") { coordinator.readerState.value.book?.id == book.id && coordinator.readerState.value.sentences.isNotEmpty() }

            // 1. Offline translation of the first sentence
            val firstSentence = coordinator.readerState.value.sentences.first()
            coordinator.toggleOrTranslateSentence(firstSentence)
            awaitCondition(description = "Offline sentence translation was not persisted") {
                db.bookDao().getChapterSentences(firstSentence.bookId, firstSentence.chapterIndex)
                    .firstOrNull { it.id == firstSentence.id }?.cachedArabicTranslation?.isNotBlank() == true
            }
            val translated = db.bookDao().getChapterSentences(firstSentence.bookId, firstSentence.chapterIndex)
                .first { it.id == firstSentence.id }.cachedArabicTranslation!!
            assertTrue(translated.startsWith("AR["))
            assertEquals(EngineLifecyclePhase.READY, translationManager.lifecycleSnapshot.value.phase)

            // 2. Synchronized TTS playback driven through LocalRuntimeKernel + AudioPlaybackController
            coordinator.playFromSentence(firstSentence)
            awaitCondition(description = "Composite pipeline did not enter observable TTS playback") {
                tracks.isNotEmpty() &&
                    tracks.first().framesWritten > 0 &&
                    playbackController.state.value.status == PlaybackStatus.PLAYING
            }
            ttsStreamGate.complete(Unit)
            assertEquals(book.id, playbackController.state.value.bookId)
            assertEquals(0, playbackController.state.value.chapterIndex)

            awaitCondition(description = "Composite TTS playback did not finish after stream release") { playbackController.state.value.status == PlaybackStatus.IDLE }
            assertEquals(EngineLifecyclePhase.READY, ttsEngineManager.lifecycleSnapshot.value.phase)
            assertTrue(runtimeKernel.runtimeState.value.ttsLifecycle.activeModelId == piperSpec.id)
        } finally {
            playbackController.stop()
        }
    }

    @Test
    fun `switching chapters mid-playback stops prior track cancels stale translation and plays new chapter cleanly`() = runBlocking {
        val piperSpec = ModelCatalog.findById("piper-fr-siwis-medium")!!
        settingsRepo.setActiveModelId(piperSpec.id)

        val libraryRepo = LibraryRepository(
            bookDao = db.bookDao(),
            vocabularyDao = db.vocabularyDao(),
            bookImporter = BookImporter(context),
            context = context
        )
        val taskCoordinator = LocalTaskCoordinator(runtimeScope)

        val chapter0Gate = CompletableDeferred<Unit>()
        val chapter0Streaming = CompletableDeferred<Unit>()
        val chapter1Gate = CompletableDeferred<Unit>()
        val chapter1Streaming = CompletableDeferred<Unit>()
        var expectedTestChapter = 0
        val observedSpeechTexts = Collections.synchronizedList(mutableListOf<String>())
        val ttsEngineManager = TtsEngineManager(
            context = context,
            storageManager = storageManager,
            modelCatalog = ModelCatalog,
            engineFactories = mapOf(
                EngineType.PIPER_SHERPA_ONNX to TtsEngineFactory { spec ->
                    object : TtsEngine {
                        override val engineType = spec.engineType
                        override val modelId = spec.id
                        override val sampleRateHz = 22_050
                        override var isLoaded = false
                        override val activeAccelerator = "CPU"
                        override val fellBackToCpu = false
                        override val fallbackReason: String? = null
                        override suspend fun initialize(spec: ModelSpec, modelDir: File, acceleratorMode: AcceleratorMode): Result<Long> {
                            isLoaded = true
                            return Result.success(1L)
                        }
                        override suspend fun synthesize(spokenText: String, voiceId: String, speed: Float, locale: String) =
                            Result.success(TtsSynthesisResult(FloatArray(512) { 0.1f }, sampleRateHz, emptyList(), 1L, "CPU", false))
                        override fun synthesizeStream(spokenText: String, voiceId: String, speed: Float, locale: String): Flow<TtsStreamChunk> = flow {
                            observedSpeechTexts += spokenText
                            emit(TtsStreamChunk(FloatArray(512) { 0.2f }, sampleRateHz, emptyList(), false))
                            when (expectedTestChapter) {
                                0 -> {
                                    chapter0Streaming.complete(Unit)
                                    chapter0Gate.await()
                                }
                                1 -> {
                                    chapter1Streaming.complete(Unit)
                                    chapter1Gate.await()
                                }
                            }
                            emit(TtsStreamChunk(FloatArray(512) { 0.2f }, sampleRateHz, emptyList(), true))
                        }
                        override fun cancel() {}
                        override fun release() { isLoaded = false }
                    }
                }
            ),
            packageVerifier = { it.id == piperSpec.id },
            hardwareProbe = hardwareProbe
        )

        val ch0TxGate = CompletableDeferred<Unit>()
        val slowFrEngine = object : TranslationEngine {
            override val direction = TranslationDirection.FR_TO_AR
            override val engineName = "SlowFakeFR"
            override suspend fun isModelReady() = true
            override suspend fun downloadModel() = Result.success(Unit)
            override suspend fun deleteSourcePack(deleteSharedArabicTarget: Boolean) = Result.success(Unit)
            override suspend fun translateText(text: String): Result<String> {
                if (text.contains("un")) {
                    ch0TxGate.await()
                }
                return Result.success("AR($text)")
            }
            override fun close() {}
        }
        val translationManager = TranslationEngineManager(
            sentenceCacheStore = RoomSentenceTranslationCacheStore(db.bookDao()),
            vocabularyLookupStore = RoomVocabularyLookupStore(db.vocabularyDao()),
            engines = mapOf(
                TranslationDirection.FR_TO_AR to slowFrEngine,
                TranslationDirection.EN_TO_AR to OfflineFakeTranslationEngine(TranslationDirection.EN_TO_AR)
            )
        )
        val asrManager = createFakeAsrManager(taskCoordinator)
        lateinit var playbackController: AudioPlaybackController
        val memoryGovernor = RuntimeMemoryGovernor(
            context = context,
            scope = runtimeScope,
            isTtsBusyProvider = { playbackController.state.value.status == PlaybackStatus.PLAYING },
            isTtsLoadedProvider = { ttsEngineManager.isEngineLoaded },
            releaseTtsEngine = { ttsEngineManager.releaseActiveEngine() },
            isAsrBusyProvider = { false },
            isAsrLoadedProvider = { false },
            releaseAsrEngine = {},
            hardwareProbe = hardwareProbe
        )
        val runtimeKernel = UnifiedLocalRuntime(
            taskCoordinator = taskCoordinator,
            memoryGovernor = memoryGovernor,
            ttsLifecycle = ttsEngineManager,
            asrLifecycle = asrManager,
            translationLifecycle = translationManager,
            hardwareProbe = hardwareProbe,
            isTtsBusyProvider = { playbackController.state.value.status == PlaybackStatus.PLAYING },
            isAsrBusyProvider = { false },
            scope = runtimeScope
        )
        val tracks = Collections.synchronizedList(mutableListOf<RecordingAudioTrack>())
        playbackController = AudioPlaybackController(
            context = context,
            persistenceGateway = RoomPlaybackPersistenceGateway(db.bookDao()),
            settingsGateway = settingsRepo,
            audioCacheGateway = DiskAudioCacheGateway { storageManager.audioCacheRoot },
            ttsRuntimeGateway = ttsEngineManager,
            trackFactory = AudioTrackHandleFactory { RecordingAudioTrack().also { tracks += it } to false },
            taskCoordinator = taskCoordinator,
            runtimeKernel = runtimeKernel
        )

        val bookId = "chapter_switch_test"
        db.bookDao().insertFullBook(
            book = BookEntity(
                id = bookId,
                title = "ecoute_chapters_test",
                author = "Test",
                sourceType = "TEXT",
                sourceLanguage = "fr",
                totalChapters = 2,
                totalSentences = 3
            ),
            chapters = listOf(
                ChapterEntity(bookId = bookId, chapterIndex = 0, title = "Chapitre 1", sentenceCount = 2),
                ChapterEntity(bookId = bookId, chapterIndex = 1, title = "Chapitre 2", sentenceCount = 1)
            ),
            sentences = listOf(
                SentenceEntity(
                    bookId = bookId,
                    chapterIndex = 0,
                    sentenceIndex = 0,
                    paragraphIndex = 0,
                    originalText = "Chapitre un commence ici.",
                    spokenText = "Chapitre un commence ici."
                ),
                SentenceEntity(
                    bookId = bookId,
                    chapterIndex = 0,
                    sentenceIndex = 1,
                    paragraphIndex = 1,
                    originalText = "Le lecteur poursuit sa lecture avec attention et patience.",
                    spokenText = "Le lecteur poursuit sa lecture avec attention et patience."
                ),
                SentenceEntity(
                    bookId = bookId,
                    chapterIndex = 1,
                    sentenceIndex = 0,
                    paragraphIndex = 0,
                    originalText = "Le chapitre deux arrive ensuite.",
                    spokenText = "Le chapitre deux arrive ensuite."
                )
            )
        )
        try {
            val imported = libraryRepo.getBook(bookId)!!
            val coordinator = ReadingSessionCoordinator(
                scope = runtimeScope,
                libraryContentGateway = libraryRepo,
                settingsGateway = settingsRepo,
                translationGateway = translationManager,
                playbackGateway = playbackController,
                runtimeKernel = runtimeKernel
            )
            // StateFlow uses WhileSubscribed; mirror the ReaderScreen collector in this integration test.
            val readerStateCollector = runtimeScope.launch { coordinator.readerState.collect { } }
            coordinator.openBook(imported.id)
            awaitCondition(description = "Chapter-switch reader state did not load sentences") { coordinator.readerState.value.sentences.isNotEmpty() }

            val ch0Sentence = coordinator.readerState.value.sentences.first()
            coordinator.playFromSentence(ch0Sentence)
            coordinator.toggleInlineTranslations()
            awaitCondition(description = "Chapter 1 TTS stream did not start") { chapter0Streaming.isCompleted }
            // The fake engine may signal its first streamed chunk before the playback collector
            // has opened the AudioTrack (the runtime stream can be buffered). Wait for the
            // observable playback state and track factory together instead of racing first().
            awaitCondition(description = "Chapter 1 did not enter observable playback") {
                tracks.isNotEmpty() &&
                    playbackController.state.value.status == PlaybackStatus.PLAYING
            }
            val trackCh0 = tracks.first()

            // Switch to chapter 1 mid-playback & mid-translation
            coordinator.selectChapter(1)
            awaitCondition(description = "Chapter 1 switch did not release the previous track") { trackCh0.released && coordinator.readerState.value.activeChapterIndex == 1 }
            chapter0Gate.complete(Unit)
            ch0TxGate.complete(Unit)

            // Mark the next fake-engine stream as chapter 2 explicitly; do not infer chapter identity
            // from translated, normalized, or title-stripped speech text.
            expectedTestChapter = 1
            coordinator.togglePlayCurrentChapter()
            // Keep chapter 1's first chunk blocked until PLAYING is observed. The fake
            // stream is otherwise short enough to move to IDLE between polling intervals.
            awaitCondition(description = "Chapter 2 playback neither started its TTS stream nor reported an error") {
                chapter1Streaming.isCompleted ||
                    playbackController.state.value.status == PlaybackStatus.ERROR ||
                    playbackController.state.value.status == PlaybackStatus.IDLE
            }
            assertTrue(
                "Chapter 2 TTS stream did not start. playbackState=${playbackController.state.value}; " +
                    "expectedTestChapter=${expectedTestChapter}; observedSpeechTexts=${observedSpeechTexts}",
                chapter1Streaming.isCompleted
            )
            awaitCondition(description = "Chapter 2 did not enter observable playback") {
                playbackController.state.value.chapterIndex == 1 &&
                    playbackController.state.value.status == PlaybackStatus.PLAYING
            }
            chapter1Gate.complete(Unit)
            awaitCondition(description = "Chapter 2 playback did not finish after stream release") { playbackController.state.value.status == PlaybackStatus.IDLE }

            // Stale chapter 0 paragraph translation must NOT have been saved after chapter switch
            val ch0Paragraphs = db.bookDao().observeParagraphTranslations(imported.id, 0, "fr").first()
            assertTrue("Stale chapter 0 translation must be ignored after chapter switch", ch0Paragraphs.isEmpty())
        } finally {
            tempBook.delete()
            playbackController.stop()
        }
    }

    @Test
    fun `unified engine lifecycle enforces states prevents duplicate loads and supports error recovery`() = runBlocking {
        val piperSpec = ModelCatalog.findById("piper-fr-siwis-medium")!!
        val initCount = AtomicInteger(0)
        var shouldFailInit = false

        val ttsEngineManager = TtsEngineManager(
            context = context,
            storageManager = storageManager,
            modelCatalog = ModelCatalog,
            engineFactories = mapOf(
                EngineType.PIPER_SHERPA_ONNX to TtsEngineFactory { spec ->
                    object : TtsEngine {
                        override val engineType = spec.engineType
                        override val modelId = spec.id
                        override val sampleRateHz = 22_050
                        override var isLoaded = false
                        override val activeAccelerator = "CPU"
                        override val fellBackToCpu = false
                        override val fallbackReason: String? = null
                        override suspend fun initialize(spec: ModelSpec, modelDir: File, acceleratorMode: AcceleratorMode): Result<Long> {
                            initCount.incrementAndGet()
                            if (shouldFailInit) {
                                return Result.failure(IllegalStateException("فشل تهيئة تجريبي"))
                            }
                            isLoaded = true
                            return Result.success(1L)
                        }
                        override suspend fun synthesize(spokenText: String, voiceId: String, speed: Float, locale: String) =
                            Result.success(TtsSynthesisResult(FloatArray(64) { 0.1f }, sampleRateHz, emptyList(), 1L, "CPU", false))
                        override fun synthesizeStream(spokenText: String, voiceId: String, speed: Float, locale: String): Flow<TtsStreamChunk> = flow {
                            emit(TtsStreamChunk(FloatArray(64) { 0.1f }, sampleRateHz, emptyList(), true))
                        }
                        override fun cancel() {}
                        override fun release() { isLoaded = false }
                    }
                }
            ),
            packageVerifier = { it.id == piperSpec.id },
            hardwareProbe = hardwareProbe
        )

        // Initial UNLOADED
        assertEquals(EngineLifecyclePhase.UNLOADED, ttsEngineManager.lifecycleSnapshot.value.phase)

        // First load -> READY, second ensureLoaded -> deduplicated (no duplicate initialize)
        ttsEngineManager.ensureLoaded(piperSpec.id, AcceleratorMode.CPU_ONLY).getOrThrow()
        ttsEngineManager.ensureLoaded(piperSpec.id, AcceleratorMode.CPU_ONLY).getOrThrow()
        assertEquals(1, initCount.get())
        assertEquals(EngineLifecyclePhase.READY, ttsEngineManager.lifecycleSnapshot.value.phase)

        // Suspend remembers modelId and sets SUSPENDED
        ttsEngineManager.suspendEngine("توقف لتوفير الذاكرة")
        assertEquals(EngineLifecyclePhase.SUSPENDED, ttsEngineManager.lifecycleSnapshot.value.phase)
        assertEquals(piperSpec.id, ttsEngineManager.lifecycleSnapshot.value.lastSuspendedModelId)
        assertFalse(ttsEngineManager.isEngineLoaded)

        // Simulate ERROR during recovery, then recover cleanly once condition clears
        shouldFailInit = true
        val failedRecover = ttsEngineManager.recoverFromError()
        assertTrue(failedRecover.isFailure)
        assertEquals(EngineLifecyclePhase.ERROR, ttsEngineManager.lifecycleSnapshot.value.phase)

        shouldFailInit = false
        val recovered = ttsEngineManager.recoverFromError()
        assertTrue(recovered.isSuccess)
        assertEquals(EngineLifecyclePhase.READY, ttsEngineManager.lifecycleSnapshot.value.phase)
        assertTrue(ttsEngineManager.isEngineLoaded)

        // Release transitions back to UNLOADED cleanly
        ttsEngineManager.releaseEngine()
        assertEquals(EngineLifecyclePhase.UNLOADED, ttsEngineManager.lifecycleSnapshot.value.phase)
        assertNull(ttsEngineManager.lifecycleSnapshot.value.activeModelId)
    }

    @Test
    fun `kernel suspends idle conflicting engines on low-memory headroom and trim events without stopping active TTS`() = runBlocking {
        val piperSpec = ModelCatalog.findById("piper-fr-siwis-medium")!!
        val taskCoordinator = LocalTaskCoordinator(runtimeScope)

        var ttsBusy = false
        val ttsEngineManager = TtsEngineManager(
            context = context,
            storageManager = storageManager,
            modelCatalog = ModelCatalog,
            engineFactories = mapOf(
                EngineType.PIPER_SHERPA_ONNX to TtsEngineFactory { spec -> StreamingFakeTtsEngine(spec, 22_050) }
            ),
            packageVerifier = { it.id == piperSpec.id },
            hardwareProbe = hardwareProbe
        )
        val asrManager = createFakeAsrManager(taskCoordinator, preloaded = true)
        val translationManager = TranslationEngineManager(
            sentenceCacheStore = RoomSentenceTranslationCacheStore(db.bookDao()),
            vocabularyLookupStore = RoomVocabularyLookupStore(db.vocabularyDao()),
            engines = mapOf(
                TranslationDirection.FR_TO_AR to OfflineFakeTranslationEngine(TranslationDirection.FR_TO_AR),
                TranslationDirection.EN_TO_AR to OfflineFakeTranslationEngine(TranslationDirection.EN_TO_AR)
            )
        )
        // Open translation session
        translationManager.translateRaw(TranslationDirection.FR_TO_AR, "Bonjour").getOrThrow()
        assertTrue(translationManager.isSessionLoaded)
        assertEquals(EngineLifecyclePhase.READY, translationManager.lifecycleSnapshot.value.phase)

        val memoryGovernor = RuntimeMemoryGovernor(
            context = context,
            scope = runtimeScope,
            isTtsBusyProvider = { ttsBusy },
            isTtsLoadedProvider = { ttsEngineManager.isEngineLoaded },
            releaseTtsEngine = { ttsEngineManager.releaseActiveEngine() },
            isAsrBusyProvider = { false },
            isAsrLoadedProvider = { asrManager.isAsrLoaded },
            releaseAsrEngine = { asrManager.releaseActiveEngine() },
            hardwareProbe = hardwareProbe,
            isTranslationBusyProvider = { translationManager.isBusy },
            isTranslationLoadedProvider = { translationManager.isSessionLoaded },
            suspendTranslationEngine = { reason -> translationManager.suspendEngine(reason) },
            suspendTtsEngine = { reason -> ttsEngineManager.suspendEngine(reason) },
            suspendAsrEngine = { reason -> asrManager.suspendEngine(reason) }
        )
        val kernel = UnifiedLocalRuntime(
            taskCoordinator = taskCoordinator,
            memoryGovernor = memoryGovernor,
            ttsLifecycle = ttsEngineManager,
            asrLifecycle = asrManager,
            translationLifecycle = translationManager,
            hardwareProbe = hardwareProbe,
            isTtsBusyProvider = { ttsBusy },
            isAsrBusyProvider = { false },
            isTranslationBusyProvider = { translationManager.isBusy },
            scope = runtimeScope
        )
        ttsEngineManager.attachRuntimeKernel(kernel)
        asrManager.attachRuntimeKernel(kernel)
        translationManager.attachRuntimeKernel(kernel)

        // Low-RAM headroom before interactive TTS suspends conflicting idle ASR and Translation engines
        availableRamMb = 310L
        val prep = kernel.prepareExecution(RuntimeEngineKind.TTS, piperSpec, isInteractive = true)
        assertTrue(prep.isSuccess)
        assertEquals(EngineLifecyclePhase.SUSPENDED, asrManager.lifecycleSnapshot.value.phase)
        assertEquals(EngineLifecyclePhase.SUSPENDED, translationManager.lifecycleSnapshot.value.phase)
        assertFalse(translationManager.isSessionLoaded)

        // Translation transparently resumes when needed again later
        val resumedTranslate = translationManager.translateRaw(TranslationDirection.FR_TO_AR, "Merci")
        assertTrue(resumedTranslate.isSuccess)
        assertEquals(EngineLifecyclePhase.READY, translationManager.lifecycleSnapshot.value.phase)

        // Load TTS and mark busy: TRIM_MEMORY_RUNNING_CRITICAL suspends idle Translation but keeps busy TTS alive
        ttsEngineManager.ensureLoaded(piperSpec.id, AcceleratorMode.CPU_ONLY).getOrThrow()
        ttsBusy = true
        kernel.onMemoryPressure(ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL)
        assertTrue("Active busy TTS must stay loaded on critical trim", ttsEngineManager.isEngineLoaded)
        assertEquals(EngineLifecyclePhase.SUSPENDED, translationManager.lifecycleSnapshot.value.phase)
    }

    @Test
    fun `priority task contention puts interactive ahead of background and yields background translation cleanly`() = runBlocking {
        val taskCoordinator = LocalTaskCoordinator(runtimeScope)
        val executionOrder = Collections.synchronizedList(mutableListOf<String>())
        val blockerStarted = CompletableDeferred<Unit>()
        val blockerRelease = CompletableDeferred<Unit>()
        val queuedReady = CompletableDeferred<Unit>()

        taskCoordinator.launchManagedTask(
            id = "bg_holder",
            type = LocalTaskType.FILE_TRANSLATION,
            title = "Holder",
            priority = LocalTaskPriority.BACKGROUND,
            requiresHeavyInferenceLock = true
        ) {
            blockerStarted.complete(Unit)
            blockerRelease.await()
            executionOrder += "bg_holder"
        }
        blockerStarted.await()

        taskCoordinator.launchManagedTask(
            id = "bg_waiter",
            type = LocalTaskType.BENCHMARK,
            title = "Background Waiter",
            priority = LocalTaskPriority.BACKGROUND,
            requiresHeavyInferenceLock = true
        ) {
            executionOrder += "bg_waiter"
        }

        taskCoordinator.launchManagedTask(
            id = "interactive_waiter",
            type = LocalTaskType.TTS_PLAYBACK,
            title = "Interactive Waiter",
            priority = LocalTaskPriority.INTERACTIVE,
            requiresHeavyInferenceLock = true
        ) {
            executionOrder += "interactive_waiter"
        }

        delay(40L)
        queuedReady.complete(Unit)
        blockerRelease.complete(Unit)
        awaitCondition { executionOrder.size == 3 }

        assertEquals(listOf("bg_holder", "interactive_waiter", "bg_waiter"), executionOrder)

        // Verify background yield + pauseTasksBelowPriority under tight RAM when interactive TTS is busy
        val piperSpec = ModelCatalog.findById("piper-fr-siwis-medium")!!
        val ttsEngineManager = TtsEngineManager(
            context = context,
            storageManager = storageManager,
            modelCatalog = ModelCatalog,
            packageVerifier = { it.id == piperSpec.id },
            hardwareProbe = hardwareProbe
        )
        val asrManager = createFakeAsrManager(taskCoordinator)
        val translationManager = TranslationEngineManager(
            sentenceCacheStore = RoomSentenceTranslationCacheStore(db.bookDao()),
            vocabularyLookupStore = RoomVocabularyLookupStore(db.vocabularyDao()),
            engines = mapOf(
                TranslationDirection.FR_TO_AR to OfflineFakeTranslationEngine(TranslationDirection.FR_TO_AR),
                TranslationDirection.EN_TO_AR to OfflineFakeTranslationEngine(TranslationDirection.EN_TO_AR)
            )
        )
        var ttsBusy = true
        val memoryGovernor = RuntimeMemoryGovernor(
            context = context,
            scope = runtimeScope,
            isTtsBusyProvider = { ttsBusy },
            isTtsLoadedProvider = { false },
            releaseTtsEngine = {},
            isAsrBusyProvider = { false },
            isAsrLoadedProvider = { false },
            releaseAsrEngine = {},
            hardwareProbe = hardwareProbe
        )
        val kernel = UnifiedLocalRuntime(
            taskCoordinator = taskCoordinator,
            memoryGovernor = memoryGovernor,
            ttsLifecycle = ttsEngineManager,
            asrLifecycle = asrManager,
            translationLifecycle = translationManager,
            hardwareProbe = hardwareProbe,
            isTtsBusyProvider = { ttsBusy },
            isAsrBusyProvider = { false },
            scope = runtimeScope
        )

        availableRamMb = 3_000L
        assertFalse("Plentiful RAM must allow background work alongside TTS", kernel.shouldYieldBackgroundWork(LocalTaskPriority.NORMAL))

        availableRamMb = 320L
        assertTrue("Tight RAM + active TTS must yield background work cleanly", kernel.shouldYieldBackgroundWork(LocalTaskPriority.NORMAL))

        // Register an active background translation job in Room + TaskCoordinator and verify interactive prepare pauses it cleanly
        val jobStore = RoomTranslationJobStore(db.translationJobDao())
        val job = TranslationJob(
            id = "yield_job",
            title = "Long Book",
            originalFileName = "long.txt",
            sourceType = "TXT",
            sourceLanguage = "fr",
            targetLanguage = "ar",
            status = "RUNNING",
            totalChunks = 2,
            completedChunks = 1
        )
        val chunks = listOf(
            TranslationChunk(id = 1L, jobId = "yield_job", chunkIndex = 0, paragraphIndex = 0, originalText = "A", translatedText = "أ", isCompleted = true),
            TranslationChunk(id = 2L, jobId = "yield_job", chunkIndex = 1, paragraphIndex = 1, originalText = "B", translatedText = null, isCompleted = false)
        )
        jobStore.insertJobWithChunks(job, chunks)

        var pausedCalled = false
        taskCoordinator.upsertExternalTask(
            entry = com.example.domain.LocalTaskEntry(
                id = "tx_yield_job",
                type = LocalTaskType.FILE_TRANSLATION,
                title = job.title,
                status = LocalTaskStatus.RUNNING,
                priority = LocalTaskPriority.NORMAL,
                canPause = true
            ),
            controls = TaskControls(onPause = { pausedCalled = true })
        )

        kernel.prepareExecution(RuntimeEngineKind.TTS, piperSpec, isInteractive = true).getOrThrow()
        assertTrue("Interactive prepare under tight RAM must pause lower-priority background tasks", pausedCalled)
        assertEquals(LocalTaskStatus.PAUSED, taskCoordinator.tasks.value.first { it.id == "tx_yield_job" }.status)
        assertEquals("Completed chunks remain intact", 1, jobStore.countCompletedChunks("yield_job"))
        ttsBusy = false
    }

    private fun createFakeAsrManager(
        taskCoordinator: LocalTaskCoordinator,
        preloaded: Boolean = false
    ): SpeechTranscriptionManager {
        val fakeRecognition = object : SpeechRecognitionEngine {
            override var isLoaded: Boolean = preloaded
            override var loadedModelId: String? = if (preloaded) ModelCatalog.asrModels.first().id else null
            override suspend fun verifyLoadable(spec: ModelSpec, extractedDir: File) = Result.success(Unit)
            override suspend fun ensureLoaded(spec: ModelSpec, languageCode: String): Result<Unit> {
                isLoaded = true
                loadedModelId = spec.id
                return Result.success(Unit)
            }
            override suspend fun transcribeSegment(samples16k: FloatArray, sampleRateHz: Int) = "Bonjour"
            override suspend fun release() {
                isLoaded = false
                loadedModelId = null
            }
        }
        return SpeechTranscriptionManager(
            context = context,
            storageManager = storageManager,
            modelCatalog = ModelCatalog,
            libraryGateway = LibraryRepository(db.bookDao(), db.vocabularyDao(), BookImporter(context), context),
            recentActivityGateway = RoomRecentActivityGateway(db.recentActivityDao()),
            taskCoordinator = taskCoordinator,
            settingsGateway = settingsRepo,
            recognitionEngine = fakeRecognition,
            audioDecoder = { DecodedMonoAudio(FloatArray(16_000), 16_000, 16_000, 1, 1000L) },
            packageVerifier = { true },
            hardwareProbe = hardwareProbe
        )
    }

    private class StreamingFakeTtsEngine(
        spec: ModelSpec,
        override val sampleRateHz: Int,
        private val streamGate: CompletableDeferred<Unit>? = null
    ) : TtsEngine {
        override val engineType: EngineType = spec.engineType
        override val modelId: String = spec.id
        override var isLoaded: Boolean = false
        override val activeAccelerator: String = "CPU_FAKE"
        override val fellBackToCpu: Boolean = false
        override val fallbackReason: String? = null

        override suspend fun initialize(spec: ModelSpec, modelDir: File, acceleratorMode: AcceleratorMode): Result<Long> {
            isLoaded = true
            return Result.success(2L)
        }

        override suspend fun synthesize(spokenText: String, voiceId: String, speed: Float, locale: String): Result<TtsSynthesisResult> =
            Result.success(TtsSynthesisResult(FloatArray(512) { 0.1f }, sampleRateHz, emptyList(), 2L, activeAccelerator, false))

        override fun synthesizeStream(spokenText: String, voiceId: String, speed: Float, locale: String): Flow<TtsStreamChunk> = flow {
            val words = spokenText.split(" ").filter { it.isNotBlank() }
            val timestamps = if (words.isNotEmpty()) {
                listOf(WordTimestampRange(words.first(), 0, words.first().length, 0f, 0.25f))
            } else {
                emptyList()
            }
            emit(TtsStreamChunk(FloatArray(512) { 0.15f }, sampleRateHz, timestamps, streamGate == null))
            streamGate?.await()
            if (streamGate != null) {
                emit(TtsStreamChunk(FloatArray(512) { 0.15f }, sampleRateHz, emptyList(), true))
            }
        }

        override fun cancel() {}
        override fun release() { isLoaded = false }
    }

    private class OfflineFakeTranslationEngine(
        override val direction: TranslationDirection
    ) : TranslationEngine {
        override val engineName: String = "OfflineFake(${direction.shortBadge})"
        override suspend fun isModelReady(): Boolean = true
        override suspend fun downloadModel(): Result<Unit> = Result.success(Unit)
        override suspend fun deleteSourcePack(deleteSharedArabicTarget: Boolean): Result<Unit> = Result.success(Unit)
        override suspend fun translateText(text: String): Result<String> = Result.success("AR[$text]")
        override fun close() {}
    }

    private class RecordingAudioTrack : AudioTrackHandle {
        override var isInitialized: Boolean = true
        override var playState: Int = AudioTrack.PLAYSTATE_STOPPED
        override var playbackHeadPosition: Int = 0
        var framesWritten: Int = 0
        var released: Boolean = false

        override fun play() { playState = AudioTrack.PLAYSTATE_PLAYING }
        override fun pause() { playState = AudioTrack.PLAYSTATE_PAUSED }
        override fun flush() {}
        override fun stop() { playState = AudioTrack.PLAYSTATE_STOPPED }
        override fun release() {
            released = true
            isInitialized = false
            playState = AudioTrack.PLAYSTATE_STOPPED
        }
        override fun setSpeed(speed: Float) {}
        override fun writeFloat(data: FloatArray, offset: Int, count: Int): Int {
            framesWritten += count
            playbackHeadPosition += count
            return count
        }
        override fun writePcm16(data: ShortArray, offset: Int, count: Int): Int {
            framesWritten += count
            playbackHeadPosition += count
            return count
        }
    }

    private suspend fun awaitCondition(
        timeoutMs: Long = 8_000L,
        description: String = "Condition",
        predicate: suspend () -> Boolean
    ) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (predicate()) return
            delay(20L)
        }
        System.err.println("AWAIT_CONDITION_TIMEOUT: $description after ${timeoutMs}ms")
        assertTrue("$description timed out after ${timeoutMs}ms", predicate())
    }
}
