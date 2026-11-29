package com.example

import android.app.Application
import com.example.contracts.AppContainer
import com.example.contracts.AppContainerProvider
import com.example.data.AppDatabase
import com.example.data.LibraryRepository
import com.example.data.SettingsRepository
import com.example.di.EcouteAppContainer
import com.example.models.ModelRepository
import com.example.models.ModelStorageManager
import com.example.runtime.LocalTaskCoordinator
import com.example.runtime.RuntimeMemoryGovernor
import com.example.runtime.UnifiedLocalRuntime
import com.example.transcription.SpeechTranscriptionManager
import com.example.translation.FileTranslationRepository
import com.example.translation.TranslationEngineManager
import com.example.tts.TtsEngineManager

class EcouteApplication : Application(), AppContainerProvider {

    private lateinit var internalContainer: EcouteAppContainer

    override val container: AppContainer
        get() = internalContainer

    val database: AppDatabase
        get() = internalContainer.database
    val settingsRepository: SettingsRepository
        get() = internalContainer.settingsRepository
    val storageManager: ModelStorageManager
        get() = internalContainer.storageManager
    val taskCoordinator: LocalTaskCoordinator
        get() = internalContainer.taskCoordinator
    val ttsEngineManager: TtsEngineManager
        get() = internalContainer.ttsEngineManager
    val speechTranscriptionManager: SpeechTranscriptionManager
        get() = internalContainer.speechTranscriptionManager
    val memoryGovernor: RuntimeMemoryGovernor
        get() = internalContainer.memoryGovernor
    val localRuntimeKernel: UnifiedLocalRuntime
        get() = internalContainer.localRuntimeKernel
    val modelRepository: ModelRepository
        get() = internalContainer.modelRepository
    val libraryRepository: LibraryRepository
        get() = internalContainer.libraryRepository
    val translationEngineManager: TranslationEngineManager
        get() = internalContainer.translationEngineManager
    val fileTranslationRepository: FileTranslationRepository
        get() = internalContainer.fileTranslationRepository

    override fun onCreate() {
        super.onCreate()
        internalContainer = EcouteAppContainer(this)
        internalContainer.initializePdfSubsystem()
        internalContainer.startBackgroundMaintenance()
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (::internalContainer.isInitialized) {
            internalContainer.handleTrimMemory(level)
        }
    }
}
