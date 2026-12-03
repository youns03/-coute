package com.example.di

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import com.example.contracts.AppContainer
import com.example.domain.ModelCompatibilityReport
import com.example.domain.ModelSpec
import com.example.ui.viewmodel.FileTranslatorViewModel
import com.example.ui.viewmodel.LibraryAndVocabViewModel
import com.example.ui.viewmodel.ModelsAndSettingsViewModel
import com.example.ui.viewmodel.PlayerAndLabViewModel
import com.example.ui.viewmodel.ReaderViewModel

class EcouteViewModelFactory(
    private val container: AppContainer,
    private val evaluateModelCompatibility: (ModelSpec) -> ModelCompatibilityReport
) : ViewModelProvider.Factory {

    @Suppress("UNCHECKED_CAST")
    override fun <T : ViewModel> create(modelClass: Class<T>): T {
        return when {
            modelClass.isAssignableFrom(LibraryAndVocabViewModel::class.java) -> LibraryAndVocabViewModel(
                libraryRepo = container.libraryRepository,
                settingsRepo = container.settingsRepository,
                playbackController = container.playbackController,
                transcriptionManager = container.speechTranscriptionManager,
                taskCoordinator = container.taskCoordinator,
                modelRepo = container.modelRepository
            ) as T

            modelClass.isAssignableFrom(ReaderViewModel::class.java) -> ReaderViewModel(
                readingCoordinatorFactory = container.readingCoordinatorFactory
            ) as T

            modelClass.isAssignableFrom(FileTranslatorViewModel::class.java) -> FileTranslatorViewModel(
                repo = container.fileTranslationRepository,
                engineManager = container.translationEngineManager
            ) as T

            modelClass.isAssignableFrom(PlayerAndLabViewModel::class.java) -> PlayerAndLabViewModel(
                playbackController = container.playbackController,
                ttsEngineManager = container.ttsEngineManager,
                benchmarkGateway = container.benchmarkReportGateway,
                settingsRepo = container.settingsRepository,
                libraryRepo = container.libraryRepository,
                modelRepo = container.modelRepository,
                storageManager = container.storageManager,
                modelCatalog = container.modelCatalog,
                audioSamplePlayer = container.audioSamplePlayer,
                evaluateModelCompatibility = evaluateModelCompatibility
            ) as T

            modelClass.isAssignableFrom(ModelsAndSettingsViewModel::class.java) -> ModelsAndSettingsViewModel(
                modelRepo = container.modelRepository,
                settingsRepo = container.settingsRepository,
                engineManager = container.translationEngineManager,
                ttsEngineManager = container.ttsEngineManager,
                speechTranscriptionManager = container.speechTranscriptionManager,
                playbackController = container.playbackController,
                memoryGovernor = container.memoryGovernor,
                modelCatalog = container.modelCatalog,
                audioSamplePlayer = container.audioSamplePlayer,
                storageManager = container.storageManager,
                hardwareInfo = container.hardwareInfo,
                evaluateModelCompatibility = evaluateModelCompatibility
            ) as T

            else -> throw IllegalArgumentException("Unknown ViewModel class: ${modelClass.name}")
        }
    }
}
