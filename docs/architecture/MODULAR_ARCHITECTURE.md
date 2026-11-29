# Écoute Modular Architecture

## Architectural Overview
Écoute uses a layered **Modular Architecture** with strict **Dependency Inversion** and an **acyclic package dependency graph** inside `com.example`. Every feature subsystem communicates solely through `domain/` models and `contracts/` interfaces/gateways wired together in the `di/` composition root.

```
ui/*  ───────────────▶  contracts/  ◀──────────  subsystems/*
 │                        │                         │
 └──────────────▶  domain/ ◀────────────────────────┘
                      ▲
                     di/ (Composition Root: EcouteAppContainer & EcouteViewModelFactory)
                      ▲
              EcouteApplication (AppContainerProvider)
```

---

## Layer Responsibilities & Dependency Rules

### 1. `com.example.domain` (Pure Domain Layer)
- **Zero internal dependencies** (`com.example.*` imports forbidden) and zero Android Room/Compose/Application coupling.
- Holds immutable domain entities, UI state snapshots, diagnostics rules, and text/timestamp processors:
  - Models: `Book`, `Chapter`, `Sentence`, `ParagraphTranslation`, `VocabularyItem`, `RecentActivity`, `UserSettings`, `TranslationJob`, `TranslationChunk`, `BenchmarkReport`
  - Engine/Model specs & diagnostics: `ModelSpec`, `ModelRole`, `EngineType`, `AcceleratorMode`, `ModelInstallRecord`, `ModelUiEntry`, `DeviceHardwareInfo`, `MemoryDiagnostics`
  - Runtime & playback states: `EngineLifecyclePhase`, `RuntimeEngineKind`, `EngineLifecycleSnapshot`, `LocalTaskEntry`, `LocalTaskPriority`, `LocalTaskStatus`, `LocalTaskType`, `MemoryGovernorSnapshot`, `PlaybackUiState`, `PlaybackStatus`, `ReaderUiState`, `DocumentImportQueueState`
  - Text processors: `SpeechTextProcessor`, `FrenchTextPreprocessor`, `EnglishTextPreprocessor`, `ArabicTextPreprocessor`, `SpeechTimestampAligner`

### 2. `com.example.contracts` (Boundary Interfaces & Gateways)
- Imports **only `com.example.domain`** internally.
- Defines clean abstractions separating callers from concrete implementations:
  - `AppContainer`, `AppContainerProvider`, `DeviceHardwareProbe`
  - `TtsEngine`, `TtsEngineFactory`, `TtsRuntimeGateway`
  - `SpeechRecognitionEngine`, `AudioTranscriptionGateway`
  - `PlaybackGateway`, `PlaybackPersistenceGateway`, `AudioCacheGateway`, `PlaybackServiceStarter`, `AudioSamplePlayerGateway`
  - `ModelCatalogProvider`, `ModelLoadVerifier`, `ModelRecordStore`, `ModelStorageGateway`, `ModelRepositoryGateway`
  - `DocumentImportGateway`, `TranslationEngine`, `SentenceTranslationCacheStore`, `VocabularyLookupStore`, `TranslationJobStore`, `TranslationGateway`, `FileTranslationGateway`
  - `TaskCoordinatorGateway`, `MemoryGovernorGateway`, `ManagedEngineLifecycle`, `LocalRuntimeKernel`, `UnifiedRuntimeState`
  - `SettingsGateway`, `LibraryContentGateway`, `RecentActivityGateway`, `BenchmarkReportGateway`, `ReadingEngineContract`

### 3. Independent Feature Subsystems
Each subsystem depends only on `domain/` and `contracts/`, never on `ui/`, `di/`, `EcouteApplication`, Room (`*Dao` / `*Entity`), or sibling subsystems:
- **`com.example.runtime`**: `UnifiedLocalRuntime` (`LocalRuntimeKernel` central coordinator), `LocalTaskCoordinator` (`PriorityHeavyInferenceLock` priority scheduler), `RuntimeMemoryGovernor` (proactive headroom & pressure eviction), `AndroidDeviceHardwareProbe`
- **`com.example.models`**: `ModelCatalog`, `ModelStorageManager`, `ModelRepository`, `ModelDownloadWorker` (resolves gateways via `AppContainerProvider`)
- **`com.example.tts`**: `TtsEngineManager` (`TtsRuntimeGateway` + `ManagedEngineLifecycle`), `KokoroLiteRtTtsEngine`, `PiperSherpaTtsEngine`
- **`com.example.transcription`**: `SpeechTranscriptionManager` (`AudioTranscriptionGateway` + `ManagedEngineLifecycle`), `SherpaSpeechRecognitionEngine`, `AudioDecoder`
- **`com.example.audio`**: `AudioPlaybackController`, `DiskAudioCacheGateway`, `AudioChunkCache`, `AudioSamplePlayer`, `PlaybackService` (resolves `AppContainerProvider`)
- **`com.example.data.importengine`**: `UnifiedDocumentExtractor`, `FormatDetector`, `PdfDocumentParser`, `MlKitPdfOcrEngine`, `EpubDocumentParser`, `DocxDocumentParser`, `PlainTextDocumentParser`, `MarkdownDocumentParser`, `HtmlDocumentParser`, `SubtitleDocumentParser`
- **`com.example.translation`**: `TranslationEngineManager` (`TranslationGateway` + `ManagedEngineLifecycle`), `MlKitTranslationEngine`, `FileTranslationRepository`, `FileTranslationWorker`, `DocumentChunker`
- **`com.example.reading`**: `ReadingSessionCoordinator` (implements `ReadingEngineContract`, coordinating `LibraryContentGateway`, `SettingsGateway`, `TranslationGateway`, `PlaybackGateway`, `LocalRuntimeKernel`)

### 4. `com.example.data` (Persistence & Adapters)
- Implements `contracts/` persistence gateways backed by Room & DataStore:
  - `AppDatabase` & migrations (`1 -> 5`), DAOs (`BookDao`, `VocabularyDao`, `ModelRecordDao`, `BenchmarkReportDao`, `TranslationJobDao`, `RecentActivityDao`)
  - `EntityMappers` (`toDomain()` / `toEntity()`)
  - Gateways: `RoomModelRecordStore`, `RoomTranslationJobStore`, `RoomSentenceTranslationCacheStore`, `RoomVocabularyLookupStore`, `RoomBenchmarkReportGateway`, `RoomRecentActivityGateway`, `RoomPlaybackPersistenceGateway`
  - Repositories: `LibraryRepository`, `SettingsRepository`, `BookImporter`

### 5. `com.example.ui.*` (Presentation & Jetpack Compose)
- ViewModels (`ui/viewmodel/`) extend `androidx.lifecycle.ViewModel` (never `AndroidViewModel` or `EcouteApplication`) and accept `contracts.*` / `domain.*` dependencies via constructor injection:
  - `LibraryAndVocabViewModel`, `ReaderViewModel`, `FileTranslatorViewModel`, `PlayerAndLabViewModel`, `ModelsAndSettingsViewModel`
- UI Components (`ui/components/`) depend only on `domain/`, `contracts/`, and `ui.theme/`, never on `ui.screens/` or `ui.viewmodel/`.
- Screens (`ui/screens/`) and `MainActivity` consume `AppContainerProvider.container.viewModelFactory`.

### 6. `com.example.di` (Composition Root)
- `EcouteAppContainer` wires concrete subsystems, Room gateways, `UnifiedLocalRuntime` (`LocalRuntimeKernel`), `TtsEngineManager`, `SpeechTranscriptionManager`, `TranslationEngineManager`, `AudioPlaybackController`, `RuntimeMemoryGovernor`, `ReadingSessionCoordinator`, and `EcouteViewModelFactory`.
- `EcouteApplication` exposes `AppContainer` via `AppContainerProvider` and routes `onTrimMemory(level)` into `UnifiedLocalRuntime.onMemoryPressure(level)`.

---

## Extensibility Guide

- **Adding a new TTS engine:**
  1. Add an enum value to `domain.EngineType` and register metadata in `models.ModelCatalog`.
  2. Implement `contracts.TtsEngine` in `com.example.tts`.
  3. Register its `TtsEngineFactory` in `TtsEngineManager.defaultFactories` (or inject via `EcouteAppContainer`). Zero edits needed in `AudioPlaybackController`, `ui/`, or `data/`.
- **Adding a new ASR engine or Translation provider:**
  - Implement `contracts.SpeechRecognitionEngine` or `contracts.TranslationEngine` and bind it in `EcouteAppContainer`.
- **Adding a new Document Parser:**
  - Add format detection metadata in `FormatDetector`, implement `DocumentFormatParser`, and register it in `UnifiedDocumentExtractor`.

---

## Verification Scope
- **Automated JVM & Robolectric Suite (`ModularArchitectureVerificationTest` + regression suites):**
  - Static boundary & DAG fitness tests scanning every Kotlin file under `app/src/main/java/com/example`.
  - Pure-fake subsystem isolation tests (`TtsEngineManager`, `SpeechTranscriptionManager`, `TranslationEngineManager`, all 5 ViewModels).
  - End-to-end integration tests with Room in-memory/file DBs, migrations, `LocalTaskCoordinator`, `RuntimeMemoryGovernor`, document parsers, and `MainActivity` composition-root startup.
- **Hardware behaviors not verifiable in headless JVM/Robolectric:** real GPU/NPU OpenCL delegates, native `.so` Kokoro/Sherpa execution, hardware `AudioTrack`/`MediaCodec` DSP pipelines, and live network downloads.
