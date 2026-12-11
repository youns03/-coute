package com.example

import android.content.Context
import android.net.Uri
import android.os.Looper
import android.os.Build
import androidx.test.core.app.ApplicationProvider
import com.example.contracts.AppContainerProvider
import com.example.contracts.AudioSamplePlayerGateway
import com.example.contracts.AudioTranscriptionGateway
import com.example.contracts.BenchmarkReportGateway
import com.example.contracts.FileTranslationGateway
import com.example.contracts.LibraryContentGateway
import com.example.contracts.MemoryGovernorGateway
import com.example.contracts.ModelCatalogProvider
import com.example.contracts.ModelRepositoryGateway
import com.example.contracts.PlaybackGateway
import com.example.contracts.ReadingEngineContract
import com.example.contracts.RecentActivityGateway
import com.example.contracts.SentenceTranslationCacheStore
import com.example.contracts.SettingsGateway
import com.example.contracts.SpeechRecognitionEngine
import com.example.contracts.TaskControls
import com.example.contracts.TaskCoordinatorGateway
import com.example.contracts.TaskProgressReporter
import com.example.contracts.TranslationEngine
import com.example.contracts.TranslationGateway
import com.example.contracts.TtsEngine
import com.example.contracts.TtsEngineFactory
import com.example.contracts.TtsRuntimeGateway
import com.example.contracts.VocabularyLookupStore
import com.example.domain.AcceleratorMode
import com.example.domain.BenchmarkCorpus
import com.example.domain.BenchmarkItem
import com.example.domain.BenchmarkReport
import com.example.domain.Book
import com.example.domain.BookImportOutcome
import com.example.domain.Chapter
import com.example.domain.DeviceHardwareInfo
import com.example.domain.DocumentExtractionOptions
import com.example.domain.EngineRuntimeState
import com.example.domain.EngineType
import com.example.domain.ExportMode
import com.example.domain.FileInspectionPreview
import com.example.domain.ImportProgressEvent
import com.example.domain.LibraryFilter
import com.example.domain.LocalTaskEntry
import com.example.domain.LocalTaskPriority
import com.example.domain.LocalTaskStatus
import com.example.domain.LocalTaskType
import com.example.domain.MemoryGovernorSnapshot
import com.example.domain.ModelCompatibilityReport
import com.example.domain.ModelCompatibilityStatus
import com.example.domain.ModelRole
import com.example.domain.ModelSpec
import com.example.domain.ModelUiEntry
import com.example.domain.ParagraphTranslation
import com.example.domain.PlaybackStatus
import com.example.domain.PlaybackUiState
import com.example.domain.ReaderUiState
import com.example.domain.RecentActivity
import com.example.domain.Sentence
import com.example.domain.SourceLanguage
import com.example.domain.SpeedControlMode
import com.example.domain.StorageBreakdown
import com.example.domain.TranscriptionRuntimeState
import com.example.domain.TranslationChunk
import com.example.domain.TranslationDirection
import com.example.domain.TranslationJob
import com.example.domain.TranslationManagerUiState
import com.example.domain.TtsStreamChunk
import com.example.domain.TtsSynthesisResult
import com.example.domain.UserSettings
import com.example.domain.VocabularyItem
import com.example.domain.WordLookupSheetState
import com.example.models.ModelCatalog
import com.example.models.ModelStorageManager
import com.example.transcription.DecodedMonoAudio
import com.example.transcription.SpeechTranscriptionManager
import com.example.translation.TranslationEngineManager
import com.example.tts.TtsEngineManager
import com.example.ui.viewmodel.FileTranslatorViewModel
import com.example.ui.viewmodel.LibraryAndVocabViewModel
import com.example.ui.viewmodel.ModelsAndSettingsViewModel
import com.example.ui.viewmodel.PlayerAndLabViewModel
import com.example.ui.viewmodel.ReaderViewModel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers
import java.io.File
import java.time.Duration

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ModularArchitectureVerificationTest {

    // -------------------------------------------------------------------------
    // 1. Static Acyclic Dependency Graph & Architectural Boundary Fitness Tests
    // -------------------------------------------------------------------------

    private fun resolveMainSourceRoot(): File {
        val candidates = listOf(
            File("src/main/java/com/example"),
            File("app/src/main/java/com/example")
        )
        return candidates.firstOrNull { it.isDirectory }
            ?: error("Could not locate main source root from ${File(".").absolutePath}")
    }

    private data class SourceFileMeta(
        val file: File,
        val packageName: String,
        val imports: List<String>,
        val body: String
    )

    private fun loadAllProductionSources(): List<SourceFileMeta> {
        val root = resolveMainSourceRoot()
        return root.walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .map { file ->
                val text = file.readText(Charsets.UTF_8)
                val lines = text.lines()
                val pkg = lines.firstOrNull { it.trimStart().startsWith("package ") }
                    ?.removePrefix("package ")
                    ?.trim()
                    .orEmpty()
                val imports = lines.asSequence()
                    .map { it.trim() }
                    .filter { it.startsWith("import ") }
                    .map { it.removePrefix("import ").substringBefore(" as ").trim() }
                    .toList()
                SourceFileMeta(file, pkg, imports, text)
            }
            .toList()
    }

    private fun internalPackageOf(importStmt: String): String? {
        if (!importStmt.startsWith("com.example.")) return null
        if (importStmt == "com.example.R" || importStmt == "com.example.BuildConfig") return null
        val rest = importStmt.removePrefix("com.example.")
        val segments = rest.split('.')
        return when {
            segments.firstOrNull() == "EcouteApplication" -> "root.EcouteApplication"
            segments.firstOrNull() == "MainActivity" -> "root.MainActivity"
            segments.size >= 2 && segments[0] == "data" && segments[1] == "importengine" -> "data.importengine"
            segments.size >= 2 && segments[0] == "ui" -> "ui.${segments[1]}"
            segments.isNotEmpty() -> segments[0]
            else -> null
        }
    }

    @Test
    fun `domain layer has zero dependencies on contracts, subsystems, data, ui, Room, or Compose`() {
        val domainFiles = loadAllProductionSources().filter { it.packageName == "com.example.domain" }
        assertTrue("Expected domain source files", domainFiles.isNotEmpty())

        val violations = mutableListOf<String>()
        domainFiles.forEach { src ->
            src.imports.forEach { imp ->
                if (imp.startsWith("com.example.")) {
                    violations += "${src.file.name} imports forbidden internal symbol $imp"
                }
                if (imp.startsWith("androidx.room") || imp.startsWith("androidx.compose") || imp.startsWith("android.app.")) {
                    violations += "${src.file.name} imports forbidden framework package $imp"
                }
            }
        }
        assertTrue("Domain purity violations:\n${violations.joinToString("\n")}", violations.isEmpty())
    }

    @Test
    fun `contracts layer depends only on domain internally`() {
        val contractFiles = loadAllProductionSources().filter { it.packageName == "com.example.contracts" }
        assertTrue("Expected contracts source files", contractFiles.isNotEmpty())

        val violations = mutableListOf<String>()
        contractFiles.forEach { src ->
            src.imports.forEach { imp ->
                val internal = internalPackageOf(imp)
                if (internal != null && internal != "domain") {
                    violations += "${src.file.name} imports $imp ($internal)"
                }
            }
        }
        assertTrue("Contracts boundary violations:\n${violations.joinToString("\n")}", violations.isEmpty())
    }

    @Test
    fun `subsystems are isolated from ui, di, EcouteApplication, Room, and sibling subsystem implementations`() {
        val allSources = loadAllProductionSources()
        val allowedInternalBySubsystem = mapOf(
            "runtime" to setOf("domain", "contracts"),
            "models" to setOf("domain", "contracts"),
            "tts" to setOf("domain", "contracts"),
            "transcription" to setOf("domain", "contracts"),
            "audio" to setOf("domain", "contracts"),
            "translation" to setOf("domain", "contracts"),
            "reading" to setOf("domain", "contracts"),
            "data.importengine" to setOf("domain", "contracts"),
            "data" to setOf("domain", "contracts", "data.importengine")
        )

        val violations = mutableListOf<String>()
        allSources.forEach { src ->
            val currentSubsystem = when {
                src.packageName == "com.example.data.importengine" -> "data.importengine"
                src.packageName.startsWith("com.example.") -> src.packageName.removePrefix("com.example.").substringBefore('.')
                else -> ""
            }
            val allowed = allowedInternalBySubsystem[currentSubsystem] ?: return@forEach

            src.imports.forEach { imp ->
                val target = internalPackageOf(imp)
                if (target != null && target != currentSubsystem && target !in allowed) {
                    violations += "[$currentSubsystem] ${src.file.name} forbids import $imp ($target)"
                }
                if (currentSubsystem != "data" && imp.startsWith("androidx.room")) {
                    violations += "[$currentSubsystem] ${src.file.name} imports Room directly ($imp)"
                }
            }
        }
        assertTrue("Subsystem isolation violations:\n${violations.joinToString("\n")}", violations.isEmpty())
    }

    @Test
    fun `ui layer depends only on domain, contracts, ui navigation or theme, and never uses AndroidViewModel or EcouteApplication`() {
        val allSources = loadAllProductionSources()
        val uiFiles = allSources.filter { it.packageName.startsWith("com.example.ui") }
        assertTrue("Expected UI files", uiFiles.isNotEmpty())

        val violations = mutableListOf<String>()
        uiFiles.forEach { src ->
            src.imports.forEach { imp ->
                val target = internalPackageOf(imp)
                if (target != null) {
                    val isAllowedUiTarget = when {
                        target == "domain" || target == "contracts" -> true
                        src.packageName == "com.example.ui.components" ->
                            target == "ui.components" || target == "ui.theme"
                        src.packageName == "com.example.ui.viewmodel" ->
                            target == "ui.viewmodel"
                        else ->
                            target.startsWith("ui.")
                    }
                    if (!isAllowedUiTarget) {
                        violations += "${src.packageName}/${src.file.name} imports forbidden $imp ($target)"
                    }
                }
                if (imp == "androidx.lifecycle.AndroidViewModel") {
                    violations += "${src.file.name} imports AndroidViewModel"
                }
            }
            if (src.packageName == "com.example.ui.viewmodel" &&
                (src.body.contains("AndroidViewModel") || src.body.contains("EcouteApplication"))
            ) {
                violations += "${src.file.name} references AndroidViewModel or EcouteApplication"
            }
        }
        assertTrue("UI & ViewModel dependency violations:\n${violations.joinToString("\n")}", violations.isEmpty())
    }

    @Test
    fun `application composition root implements AppContainerProvider and MainActivity reads only AppContainerProvider`() {
        val app = ApplicationProvider.getApplicationContext<Context>()
        assertTrue("EcouteApplication must implement AppContainerProvider", app is AppContainerProvider)
        val container = (app as AppContainerProvider).container
        assertNotNull(container.ttsEngineManager)
        assertNotNull(container.playbackController)
        assertNotNull(container.translationEngineManager)
        assertNotNull(container.libraryRepository)
        assertNotNull(container.modelRepository)
        assertNotNull(container.localRuntimeKernel)
        assertNotNull(container.readingCoordinatorFactory)
        assertNotNull(container.viewModelFactory)

        val mainActivitySrc = loadAllProductionSources().first { it.file.name == "MainActivity.kt" }
        assertFalse(
            "MainActivity must not reference EcouteApplication directly",
            mainActivitySrc.body.contains("EcouteApplication")
        )
        assertTrue(
            "MainActivity must resolve dependencies via AppContainerProvider",
            mainActivitySrc.body.contains("AppContainerProvider")
        )
    }

    // -------------------------------------------------------------------------
    // 2. Swappable Engine & Isolated Subsystem Unit Tests with Pure Fakes
    // -------------------------------------------------------------------------

    @Test
    fun `ttsEngineManager swaps injected engine factories cleanly and releases prior engine on switch`() = runTest {
        val originalSupportedAbis = Build.SUPPORTED_ABIS
        ReflectionHelpers.setStaticField(
            Build::class.java,
            "SUPPORTED_ABIS",
            arrayOf("arm64-v8a", "armeabi-v7a")
        )
        try {
            val context = ApplicationProvider.getApplicationContext<Context>()
            val storageManager = ModelStorageManager(context)
            val kokoroSpec = ModelCatalog.findById("kokoro-82m-gpu-fp16")!!
            val piperSpec = ModelCatalog.findById("piper-fr-siwis-medium")!!

            val releasedIds = mutableListOf<String>()
            val kokoroFactory = TtsEngineFactory { spec ->
                FakeTtsEngine(spec, sampleRateHz = 24000, onReleased = { releasedIds += it })
            }
            val piperFactory = TtsEngineFactory { spec ->
                FakeTtsEngine(spec, sampleRateHz = 22050, onReleased = { releasedIds += it })
            }

            val manager = TtsEngineManager(
                context = context,
                storageManager = storageManager,
                modelCatalog = ModelCatalog,
                engineFactories = mapOf(
                    EngineType.KOKORO_LITERT to kokoroFactory,
                    EngineType.PIPER_SHERPA_ONNX to piperFactory
                ),
                packageVerifier = { it.id == kokoroSpec.id || it.id == piperSpec.id }
            )

            assertTrue(manager.supportsRole(ModelRole.TTS))
            assertFalse(manager.supportsRole(ModelRole.ASR))

            val loadedKokoro = manager.ensureLoaded(kokoroSpec.id, AcceleratorMode.CPU_ONLY).getOrThrow()
            assertEquals(kokoroSpec.id, loadedKokoro.modelId)
            assertEquals(kokoroSpec.id, manager.runtimeState.value.loadedModelId)

            val loadedPiper = manager.switchModel(piperSpec.id, AcceleratorMode.CPU_ONLY).getOrThrow()
            assertEquals(piperSpec.id, loadedPiper.modelId)
            assertEquals(listOf(kokoroSpec.id), releasedIds)
            assertEquals(piperSpec.id, manager.runtimeState.value.loadedModelId)

            manager.releaseActiveEngine()
            assertEquals(listOf(kokoroSpec.id, piperSpec.id), releasedIds)
            assertNull(manager.runtimeState.value.loadedModelId)
        } finally {
            ReflectionHelpers.setStaticField(Build::class.java, "SUPPORTED_ABIS", originalSupportedAbis)
        }
    }

    @Test
    fun `speechTranscriptionManager operates completely isolated via fake recognition engine and gateways`() {
        runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val storageManager = ModelStorageManager(context)
        val asrSpec = ModelCatalog.asrModels.first()
        val fakeModelDir = storageManager.getInstalledModelDir(asrSpec.id).apply { mkdirs() }
        File(fakeModelDir, "model.int8.onnx").writeBytes(ByteArray(32))
        File(fakeModelDir, "tokens.txt").writeText("a 0\n")

        val fakeLibrary = FakeLibraryContentGateway()
        val fakeActivity = FakeRecentActivityGateway()
        val fakeTasks = FakeTaskCoordinatorGateway()
        val fakeSettings = FakeSettingsGateway(UserSettings(activeAsrModelId = asrSpec.id))

        val fakeRecognitionEngine = object : SpeechRecognitionEngine {
            override var isLoaded: Boolean = false
            override var loadedModelId: String? = null

            override suspend fun verifyLoadable(spec: ModelSpec, extractedDir: File): Result<Unit> =
                Result.success(Unit)

            override suspend fun ensureLoaded(spec: ModelSpec, languageCode: String): Result<Unit> {
                isLoaded = true
                loadedModelId = spec.id
                return Result.success(Unit)
            }

            override suspend fun transcribeSegment(samples16k: FloatArray, sampleRateHz: Int): String =
                "Bonjour architecture modulaire. Tout fonctionne hors ligne."

            override suspend fun release() {
                isLoaded = false
                loadedModelId = null
            }
        }

        val dummyAudio = File.createTempFile("modular_asr_", ".wav", context.cacheDir).apply {
            writeBytes(ByteArray(128) { 7 })
        }

        val manager = SpeechTranscriptionManager(
            context = context,
            storageManager = storageManager,
            modelCatalog = ModelCatalog,
            libraryGateway = fakeLibrary,
            recentActivityGateway = fakeActivity,
            taskCoordinator = fakeTasks,
            settingsGateway = fakeSettings,
            recognitionEngine = fakeRecognitionEngine,
            audioDecoder = {
                DecodedMonoAudio(
                    samples16k = FloatArray(16_000) { 0.1f },
                    sampleRateHz = 16_000,
                    originalSampleRateHz = 16_000,
                    originalChannels = 1,
                    durationMs = 1_000L
                )
            },
            packageVerifier = { it.id == asrSpec.id }
        )

        val result = manager.importAndTranscribeBlocking(Uri.fromFile(dummyAudio), "fr")
        assertTrue(result.isSuccess)
        val book = result.getOrThrow()
        assertEquals("AUDIO", book.mediaKind)
        assertTrue(fakeLibrary.insertedBooks.any { it.id == book.id })
        assertTrue(fakeActivity.entries.any { it.kind == "TRANSCRIPTION" && it.targetId == book.id })

        manager.releaseActiveEngine()
        assertFalse(fakeRecognitionEngine.isLoaded)

        storageManager.deleteModelFiles(asrSpec.id)
        dummyAudio.delete()
        book.audioFilePath?.let { File(it).delete() }
        }
    }

    @Test
    fun `translationEngineManager uses injected engines and cache stores without Android framework coupling`() = runTest {
        var frTranslateCalls = 0
        var enClosed = false
        val fakeFrEngine = object : TranslationEngine {
            override val direction = TranslationDirection.FR_TO_AR
            override val engineName = "FakeFR"
            override suspend fun isModelReady() = true
            override suspend fun downloadModel() = Result.success(Unit)
            override suspend fun deleteSourcePack(deleteSharedArabicTarget: Boolean) = Result.success(Unit)
            override suspend fun translateText(text: String): Result<String> {
                frTranslateCalls++
                return Result.success("AR($text)")
            }
            override fun close() {}
        }
        val fakeEnEngine = object : TranslationEngine {
            override val direction = TranslationDirection.EN_TO_AR
            override val engineName = "FakeEN"
            override suspend fun isModelReady() = true
            override suspend fun downloadModel() = Result.success(Unit)
            override suspend fun deleteSourcePack(deleteSharedArabicTarget: Boolean) = Result.success(Unit)
            override suspend fun translateText(text: String) = Result.success("AR_EN($text)")
            override fun close() { enClosed = true }
        }
        val cachedWrites = mutableListOf<Pair<Long, String>>()
        val cacheStore = object : SentenceTranslationCacheStore {
            override suspend fun updateSentenceTranslation(sentenceId: Long, translation: String) {
                cachedWrites += sentenceId to translation
            }
        }
        val vocabStore = object : VocabularyLookupStore {
            override suspend fun findArabicTranslation(term: String): String? =
                if (term == "bonjour") "مرحبا" else null
        }

        val manager = TranslationEngineManager(
            sentenceCacheStore = cacheStore,
            vocabularyLookupStore = vocabStore,
            engines = mapOf(
                TranslationDirection.FR_TO_AR to fakeFrEngine,
                TranslationDirection.EN_TO_AR to fakeEnEngine
            )
        )

        manager.refreshAllStatuses()
        assertTrue(manager.isDirectionReady(TranslationDirection.FR_TO_AR))

        // Cache hit does not invoke engine
        val cachedRes = manager.translateSentence(10L, SourceLanguage.FRENCH, "Salut", "أهلاً")
        assertEquals("أهلاً", cachedRes.getOrThrow())
        assertEquals(0, frTranslateCalls)

        // Cache miss translates and persists via SentenceTranslationCacheStore
        val freshRes = manager.translateSentence(11L, SourceLanguage.FRENCH, "Merci", null)
        assertEquals("AR(Merci)", freshRes.getOrThrow())
        assertEquals(1, frTranslateCalls)
        assertEquals(listOf(11L to "AR(Merci)"), cachedWrites)

        // Saved vocabulary takes precedence over engine lookup
        assertEquals("مرحبا", manager.translateWord(SourceLanguage.FRENCH, "Bonjour").getOrThrow())

        manager.closeAll()
        assertTrue(enClosed)
    }

    @Test
    fun `viewModels operate cleanly with pure fake gateways in isolation from Application and Room`() = runTest {
        val testDispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(testDispatcher)
        try {
            // 1. ReaderViewModel with fake ReadingEngineContract
            val fakeReadingContract = object : ReadingEngineContract {
                override val readerState = MutableStateFlow(ReaderUiState())
                override val wordLookupSheet = MutableStateFlow<WordLookupSheetState?>(null)
                override val settings = MutableStateFlow(UserSettings())
                override val playbackState = MutableStateFlow(PlaybackUiState())
                override val translationManagerState = MutableStateFlow(TranslationManagerUiState())
                val actions = mutableListOf<String>()

                override fun openBook(bookId: String) { actions += "open:$bookId" }
                override fun selectChapter(chapterIndex: Int) { actions += "ch:$chapterIndex" }
                override fun toggleBookSourceLanguage() { actions += "lang" }
                override fun playFromSentence(sentence: Sentence) { actions += "play:${sentence.id}" }
                override fun togglePlayCurrentChapter() { actions += "togglePlay" }
                override fun toggleInlineTranslations() { actions += "inline" }
                override fun toggleOrTranslateSentence(sentence: Sentence) { actions += "trSent:${sentence.id}" }
                override fun translateOrToggleParagraph(paragraphIndex: Int, paragraphSentences: List<Sentence>) { actions += "trPara:$paragraphIndex" }
                override fun onWordTapped(rawWord: String, sentence: Sentence) { actions += "word:$rawWord" }
                override fun pronounceSelectedWord(word: String) { actions += "pron:$word" }
                override fun saveSelectedWordToVocab() { actions += "saveWord" }
                override fun saveSentenceToVocab(sentence: Sentence, arabic: String) { actions += "saveSent" }
                override fun saveParagraphToVocab(paragraphSentences: List<Sentence>, arabic: String) { actions += "savePara" }
                override fun dismissWordLookup() { actions += "dismissWord" }
                override fun dismissTranslationError() { actions += "dismissErr" }
                override fun toggleSearch() { actions += "search" }
                override fun updateSearchQuery(query: String) { actions += "query:$query" }
                override fun jumpToSearchResult(sentence: Sentence) { actions += "jump:${sentence.id}" }
                override fun setPlaybackSpeed(speed: Float) { actions += "speed:$speed" }
                override fun setFontSize(sizeSp: Float) { actions += "font:$sizeSp" }
                override fun setLineHeight(mult: Float) { actions += "line:$mult" }
                override fun setNightMode(enabled: Boolean) { actions += "night:$enabled" }
                override fun downloadActiveBookTranslationPack() { actions += "dlPack" }
            }
            val readerVm = ReaderViewModel { fakeReadingContract }
            readerVm.openBook("b1")
            readerVm.toggleInlineTranslations()
            readerVm.saveSelectedWordToVocab()
            assertEquals(listOf("open:b1", "inline", "saveWord"), fakeReadingContract.actions)

            // 2. ModelsAndSettingsViewModel with fake gateways
            val fakeSettings = FakeSettingsGateway(UserSettings(nightMode = true))
            val fakeModelRepo = FakeModelRepositoryGateway()
            val fakePlayback = FakePlaybackGateway()
            val fakeTts = FakeTtsRuntimeGateway()
            val fakeAsr = FakeAudioTranscriptionGateway()
            val fakeMemGov = FakeMemoryGovernorGateway()
            val fakeTx = FakeTranslationGateway()
            val modelsVm = ModelsAndSettingsViewModel(
                modelRepo = fakeModelRepo,
                settingsRepo = fakeSettings,
                engineManager = fakeTx,
                ttsEngineManager = fakeTts,
                speechTranscriptionManager = fakeAsr,
                playbackController = fakePlayback,
                memoryGovernor = fakeMemGov,
                modelCatalog = ModelCatalog,
                hardwareInfo = DeviceHardwareInfo("Fake", "arm64-v8a", listOf("arm64-v8a"), true, 6144L, 3200L, "15", 35),
                evaluateModelCompatibility = {
                    ModelCompatibilityReport(ModelCompatibilityStatus.COMPATIBLE, true, "OK")
                }
            )
            modelsVm.clearAudioCache()
            assertTrue(fakeModelRepo.cacheCleared)
            modelsVm.releaseIdleEnginesNow()
            advanceUntilIdle()
            assertTrue(fakeTts.released)
            assertTrue(fakeAsr.released)

            // 3. LibraryAndVocabViewModel + FileTranslatorViewModel + PlayerAndLabViewModel instantiation
            val fakeLib = FakeLibraryContentGateway()
            val fakeTask = FakeTaskCoordinatorGateway()
            val libraryVm = LibraryAndVocabViewModel(fakeLib, fakeSettings, fakePlayback, fakeAsr, fakeTask, fakeModelRepo)
            libraryVm.renameBook("b1", "New Title")
            advanceUntilIdle()
            assertEquals("b1" to "New Title", fakeLib.lastRename)

            val fakeFileTx = FakeFileTranslationGateway()
            val fileTxVm = FileTranslatorViewModel(fakeFileTx, fakeTx)
            fileTxVm.selectSourceLanguage(SourceLanguage.ENGLISH)
            assertEquals(SourceLanguage.ENGLISH, fileTxVm.selectedSourceLanguage.value)

            val fakeBenchmark = object : BenchmarkReportGateway {
                override fun observeAll(): Flow<List<BenchmarkReport>> = flowOf(emptyList())
                override suspend fun insert(report: BenchmarkReport) {}
                override suspend fun clearAll() {}
            }
            val fakeWavPlayer = object : AudioSamplePlayerGateway {
                override suspend fun playWavFile(path: String) {}
            }
            val fakeStorage = ModelStorageManager(ApplicationProvider.getApplicationContext())
            val labVm = PlayerAndLabViewModel(
                playbackController = fakePlayback,
                ttsEngineManager = fakeTts,
                benchmarkGateway = fakeBenchmark,
                settingsRepo = fakeSettings,
                libraryRepo = fakeLib,
                modelRepo = fakeModelRepo,
                storageManager = fakeStorage,
                modelCatalog = ModelCatalog,
                audioSamplePlayer = fakeWavPlayer,
                evaluateModelCompatibility = {
                    ModelCompatibilityReport(ModelCompatibilityStatus.COMPATIBLE, true, "OK")
                }
            )
            labVm.setPlaybackSpeed(1.25f)
            assertEquals(1.25f, fakePlayback.lastSpeed)
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun `mainActivity starts cleanly using composition root AppContainer without crash`() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val activity = controller.get()
        assertNotNull(activity)
        assertTrue(activity.application is AppContainerProvider)
        controller.pause().stop().destroy()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
    }

    // -------------------------------------------------------------------------
    // Minimal Reusable Test Fakes (zero Room / EcouteApplication dependencies)
    // -------------------------------------------------------------------------

    private class FakeTtsEngine(
        spec: ModelSpec,
        override val sampleRateHz: Int,
        private val onReleased: (String) -> Unit
    ) : TtsEngine {
        override val engineType: EngineType = spec.engineType
        override val modelId: String = spec.id
        override var isLoaded: Boolean = false
        override val activeAccelerator: String = "FAKE_ACCEL"
        override val fellBackToCpu: Boolean = false
        override val fallbackReason: String? = null

        override suspend fun initialize(spec: ModelSpec, modelDir: File, acceleratorMode: AcceleratorMode): Result<Long> {
            isLoaded = true
            return Result.success(1L)
        }

        override suspend fun synthesize(spokenText: String, voiceId: String, speed: Float, locale: String) =
            Result.success(TtsSynthesisResult(FloatArray(64) { 0.1f }, sampleRateHz, emptyList(), 1L, activeAccelerator, false))

        override fun synthesizeStream(spokenText: String, voiceId: String, speed: Float, locale: String): Flow<TtsStreamChunk> =
            flow { emit(TtsStreamChunk(FloatArray(64) { 0.1f }, sampleRateHz, emptyList(), true)) }

        override fun cancel() {}
        override fun release() {
            if (isLoaded) {
                isLoaded = false
                onReleased(modelId)
            }
        }
    }

    private class FakeSettingsGateway(initial: UserSettings = UserSettings()) : SettingsGateway {
        private val flow = MutableStateFlow(initial)
        override val settingsFlow: Flow<UserSettings> = flow.asStateFlow()
        override suspend fun setActiveModelId(modelId: String) { flow.value = flow.value.copy(activeModelId = modelId) }
        override suspend fun setActiveVoiceId(voiceId: String) { flow.value = flow.value.copy(activeVoiceId = voiceId) }
        override suspend fun setActiveAsrModelId(modelId: String) { flow.value = flow.value.copy(activeAsrModelId = modelId) }
        override suspend fun setAcceleratorMode(mode: AcceleratorMode) { flow.value = flow.value.copy(acceleratorMode = mode) }
        override suspend fun setPlaybackSpeed(speed: Float) { flow.value = flow.value.copy(playbackSpeed = speed) }
        override suspend fun setSpeedControlMode(mode: SpeedControlMode) { flow.value = flow.value.copy(speedControlMode = mode) }
        override suspend fun setReaderFontSize(sizeSp: Float) { flow.value = flow.value.copy(readerFontSizeSp = sizeSp) }
        override suspend fun setReaderLineHeight(multiplier: Float) { flow.value = flow.value.copy(readerLineHeightMultiplier = multiplier) }
        override suspend fun setNightMode(enabled: Boolean) { flow.value = flow.value.copy(nightMode = enabled) }
        override suspend fun setShowInlineTranslations(show: Boolean) { flow.value = flow.value.copy(showInlineTranslations = show) }
        override suspend fun setActiveBookId(bookId: String) { flow.value = flow.value.copy(activeBookId = bookId) }
        override suspend fun setLibraryViewMode(mode: String) { flow.value = flow.value.copy(libraryViewMode = mode) }
        override suspend fun setLibrarySortOrder(order: String) { flow.value = flow.value.copy(librarySortOrder = order) }
        override suspend fun setLastRouteName(routeName: String) { flow.value = flow.value.copy(lastRouteName = routeName) }
    }

    private class FakeLibraryContentGateway : LibraryContentGateway {
        val insertedBooks = mutableListOf<Book>()
        var lastRename: Pair<String, String>? = null
        private val booksFlow = MutableStateFlow<List<Book>>(emptyList())

        override fun observeAllBooks(): Flow<List<Book>> = booksFlow
        override fun observeAllChapters(): Flow<List<Chapter>> = flowOf(emptyList())
        override fun observeBook(bookId: String): Flow<Book?> = flowOf(booksFlow.value.firstOrNull { it.id == bookId })
        override suspend fun getBook(bookId: String): Book? = booksFlow.value.firstOrNull { it.id == bookId }
        override fun observeChapters(bookId: String): Flow<List<Chapter>> = flowOf(emptyList())
        override fun observeChapterSentences(bookId: String, chapterIndex: Int): Flow<List<Sentence>> = flowOf(emptyList())
        override fun observeParagraphTranslations(bookId: String, chapterIndex: Int, sourceLanguage: String): Flow<List<ParagraphTranslation>> = flowOf(emptyList())
        override fun observeBookIdsWithTranslations(): Flow<List<String>> = flowOf(emptyList())
        override fun observeRecentActivities(): Flow<List<RecentActivity>> = flowOf(emptyList())
        override fun observeVocabulary(query: String): Flow<List<VocabularyItem>> = flowOf(emptyList())
        override suspend fun seedStarterBooksIfEmpty() {}
        override suspend fun insertTranscribedBook(book: Book, chapters: List<Chapter>, sentences: List<Sentence>) {
            insertedBooks += book
            booksFlow.value = insertedBooks.toList()
        }
        override suspend fun findBookByContentHash(hash: String): Book? = booksFlow.value.firstOrNull { it.sourceContentHash == hash }
        override suspend fun inspectImportUris(uris: List<Uri>): List<FileInspectionPreview> = emptyList()
        override suspend fun importBook(uri: Uri): Result<Book> = Result.failure(UnsupportedOperationException())
        override suspend fun importBookChecked(uri: Uri): Result<BookImportOutcome> = Result.failure(UnsupportedOperationException())
        override suspend fun importBookChecked(uri: Uri, options: DocumentExtractionOptions, onProgress: (ImportProgressEvent) -> Unit) = Result.failure<BookImportOutcome>(UnsupportedOperationException())
        override suspend fun importDirectText(title: String, body: String, languageCode: String?) = Result.failure<BookImportOutcome>(UnsupportedOperationException())
        override suspend fun renameBook(bookId: String, newTitle: String) { lastRename = bookId to newTitle }
        override suspend fun updateBookCoverTemplate(bookId: String, styleId: String) {}
        override suspend fun updateBookCoverFromUri(bookId: String, imageUri: Uri): Result<String> = Result.success("")
        override suspend fun searchInBook(bookId: String, query: String): List<Sentence> = emptyList()
        override suspend fun updateReadingPosition(bookId: String, chapterIndex: Int, sentenceIndex: Int) {}
        override suspend fun cacheSentenceTranslation(sentenceId: Long, arabic: String) {}
        override suspend fun saveParagraphTranslation(bookId: String, chapterIndex: Int, paragraphIndex: Int, sourceLanguage: String, arabicTranslation: String) {}
        override suspend fun updateBookSourceLanguage(bookId: String, sourceLanguage: String) {}
        override suspend fun deleteBook(bookId: String) {}
        override suspend fun saveVocabulary(frenchTerm: String, arabicTranslation: String, contextSentence: String, bookTitle: String) {}
        override suspend fun deleteVocabulary(id: Long) {}
        override fun calculateProgress(book: Book, chapters: List<Chapter>): Float = 0f
    }

    private class FakeRecentActivityGateway : RecentActivityGateway {
        val entries = mutableListOf<RecentActivity>()
        override fun observeRecent(): Flow<List<RecentActivity>> = flowOf(entries.toList())
        override suspend fun upsert(entry: RecentActivity) { entries += entry }
        override suspend fun deleteByTargetId(targetId: String) { entries.removeAll { it.targetId == targetId } }
    }

    private class FakeTaskCoordinatorGateway : TaskCoordinatorGateway {
        override val tasks = MutableStateFlow<List<LocalTaskEntry>>(emptyList())
        override fun launchManagedTask(
            id: String,
            type: LocalTaskType,
            title: String,
            subtitle: String,
            priority: LocalTaskPriority,
            requiresHeavyInferenceLock: Boolean,
            canCancel: Boolean,
            controls: TaskControls,
            block: suspend (TaskProgressReporter) -> Unit
        ) {
            runBlocking { block(TaskProgressReporter { _, _ -> }) }
        }
        override fun upsertExternalTask(entry: LocalTaskEntry, controls: TaskControls?) {}
        override fun updateTaskStatus(id: String, status: LocalTaskStatus, progress: Float?, subtitle: String?, errorMessage: String?) {}
        override suspend fun pauseTask(id: String) {}
        override suspend fun resumeTask(id: String) {}
        override suspend fun cancelTask(id: String) {}
        override suspend fun retryTask(id: String) {}
        override fun dismissTask(id: String) {}
        override fun clearFinished() {}
        override fun hasActiveHeavyInference(): Boolean = false
    }

    private class FakeModelRepositoryGateway : ModelRepositoryGateway {
        var cacheCleared = false
        override fun observeModels(activeModelIdFlow: Flow<String>): Flow<List<ModelUiEntry>> = flowOf(emptyList())
        override fun observeAllModels(activeTtsIdFlow: Flow<String>, activeAsrIdFlow: Flow<String>): Flow<List<ModelUiEntry>> = flowOf(emptyList())
        override suspend fun reconcileStorageOnStartup() {}
        override fun startOrResumeDownload(modelId: String) {}
        override fun pauseDownload(modelId: String) {}
        override suspend fun cancelAndDiscardDownload(modelId: String) {}
        override suspend fun deleteInstalledModel(modelId: String, activeModelId: String): Result<Unit> = Result.success(Unit)
        override fun getStorageBreakdown(): StorageBreakdown = StorageBreakdown(0L, 0L, 0L, 0L, 0L, 0L, 0L)
        override fun clearAudioCache() { cacheCleared = true }
    }

    private class FakePlaybackGateway : PlaybackGateway {
        var lastSpeed: Float = 1.0f
        override val state = MutableStateFlow(PlaybackUiState(status = PlaybackStatus.IDLE))
        override fun playChapterFrom(bookId: String, bookTitle: String, chapterIndex: Int, chapterTitle: String, startSentenceIndex: Int, languageCode: String?) {}
        override fun pronounceStandalone(frenchText: String, title: String, languageCode: String) {}
        override fun pause() {}
        override fun resume() {}
        override fun togglePlayPause() {}
        override fun stop() {}
        override fun nextSentence() {}
        override fun previousSentence() {}
        override fun nextParagraph() {}
        override fun previousParagraph() {}
        override fun seekRelativeSeconds(deltaSeconds: Int) {}
        override fun replayCurrentSentence() {}
        override fun setPlaybackSpeed(speed: Float) { lastSpeed = speed }
        override fun setActiveVoice(voiceId: String) {}
        override fun startSleepTimerMinutes(minutes: Int) {}
        override fun startEndOfChapterSleepTimer() {}
        override fun cancelSleepTimer() {}
        override fun toggleRepeatCurrentSentence() {}
    }

    private class FakeTtsRuntimeGateway : TtsRuntimeGateway {
        var released = false
        override val runtimeState = MutableStateFlow(EngineRuntimeState())
        override val isEngineLoaded: Boolean get() = false
        override fun setOnActivityCallback(callback: () -> Unit) {}
        override fun resolveModelForLanguage(preferredModelId: String, languageCode: String): Result<ModelSpec> =
            Result.success(ModelCatalog.ttsModels.first())
        override suspend fun ensureLoaded(modelId: String, acceleratorMode: AcceleratorMode): Result<TtsEngine> =
            Result.failure(UnsupportedOperationException())
        override suspend fun switchModel(modelId: String, acceleratorMode: AcceleratorMode): Result<TtsEngine> =
            Result.failure(UnsupportedOperationException())
        override suspend fun synthesizeSentence(modelId: String, acceleratorMode: AcceleratorMode, spokenText: String, voiceId: String, speed: Float, languageCode: String) =
            Result.failure<TtsSynthesisResult>(UnsupportedOperationException())
        override fun synthesizeSentenceStream(modelId: String, acceleratorMode: AcceleratorMode, spokenText: String, languageCode: String, voiceId: String, speed: Float): Flow<TtsStreamChunk> =
            flowOf()
        override suspend fun runBenchmarkItem(spec: ModelSpec, item: BenchmarkItem, acceleratorMode: AcceleratorMode, speedFactor: Float) =
            Result.failure<BenchmarkReport>(UnsupportedOperationException())
        override fun cancelActiveSynthesis() {}
        override suspend fun releaseActiveEngine() { released = true }
        override fun supportsRole(role: ModelRole): Boolean = role == ModelRole.TTS
        override suspend fun verifyModelLoadable(spec: ModelSpec, extractedDir: File): Result<Unit> = Result.success(Unit)
    }

    private class FakeAudioTranscriptionGateway : AudioTranscriptionGateway {
        var released = false
        override val state = MutableStateFlow(TranscriptionRuntimeState())
        override val isAsrLoaded: Boolean = false
        override val isTranscribing: Boolean = false
        override fun setOnActivityCallback(callback: () -> Unit) {}
        override fun resolveReadyAsrModel(preferredId: String): Result<ModelSpec> = Result.failure(UnsupportedOperationException())
        override fun enqueueAudioImportAndTranscribe(uri: Uri, languageCode: String, onCompletedBook: (String) -> Unit) {}
        override suspend fun importAndTranscribeBlocking(uri: Uri, languageCode: String, onProgress: (Float, String) -> Unit) =
            Result.failure<Book>(UnsupportedOperationException())
        override suspend fun releaseActiveEngine() { released = true }
        override fun supportsRole(role: ModelRole): Boolean = role == ModelRole.ASR
        override suspend fun verifyModelLoadable(spec: ModelSpec, extractedDir: File): Result<Unit> = Result.success(Unit)
    }

    private class FakeMemoryGovernorGateway : MemoryGovernorGateway {
        override val snapshot = MutableStateFlow(MemoryGovernorSnapshot())
        override fun startMonitoring() {}
        override fun stopMonitoring() {}
        override fun markTtsActivity() {}
        override fun markAsrActivity() {}
        override suspend fun evaluateAndEnforce() {}
        override suspend fun onTrimMemory(level: Int) {}
    }

    private class FakeTranslationGateway : TranslationGateway {
        override val state = MutableStateFlow(TranslationManagerUiState())
        override fun getEngine(direction: TranslationDirection): TranslationEngine = throw UnsupportedOperationException()
        override suspend fun refreshAllStatuses() {}
        override suspend fun downloadPack(direction: TranslationDirection): Result<Unit> = Result.success(Unit)
        override suspend fun deletePack(direction: TranslationDirection): Result<Unit> = Result.success(Unit)
        override suspend fun isDirectionReady(direction: TranslationDirection): Boolean = true
        override suspend fun translateRaw(direction: TranslationDirection, text: String): Result<String> = Result.success(text)
        override suspend fun translateSentence(sentenceId: Long, sourceLanguage: SourceLanguage, originalText: String, cachedTranslation: String?): Result<String> = Result.success(originalText)
        override suspend fun translateParagraph(sentences: List<Sentence>, sourceLanguage: SourceLanguage): Result<Int> = Result.success(0)
        override suspend fun translateWord(sourceLanguage: SourceLanguage, rawWord: String): Result<String> = Result.success(rawWord)
        override fun closeAll() {}
    }

    private class FakeFileTranslationGateway : FileTranslationGateway {
        override fun observeAllJobs(): Flow<List<TranslationJob>> = flowOf(emptyList())
        override fun observeChunks(jobId: String): Flow<List<TranslationChunk>> = flowOf(emptyList())
        override suspend fun reconcileOnStartup() {}
        override suspend fun inspectImportUris(uris: List<Uri>): List<FileInspectionPreview> = emptyList()
        override suspend fun createJobFromUri(uri: Uri, selectedSourceLanguage: SourceLanguage?) = Result.failure<TranslationJob>(UnsupportedOperationException())
        override suspend fun createJobFromUri(uri: Uri, selectedSourceLanguage: SourceLanguage?, options: DocumentExtractionOptions, onProgress: (ImportProgressEvent) -> Unit) = Result.failure<TranslationJob>(UnsupportedOperationException())
        override suspend fun updateJobSourceLanguageIfEmpty(jobId: String, language: SourceLanguage): Boolean = true
        override suspend fun resetAndChangeJobSourceLanguage(jobId: String, language: SourceLanguage) {}
        override suspend fun startOrResumeJob(jobId: String) {}
        override suspend fun pauseJob(jobId: String) {}
        override suspend fun deleteJob(jobId: String) {}
        override suspend fun exportJobToUri(jobId: String, targetUri: Uri, mode: ExportMode): Result<String> = Result.success("")
    }
}
