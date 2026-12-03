package com.example.ui.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.example.contracts.AudioSamplePlayerGateway
import com.example.contracts.AudioTranscriptionGateway
import com.example.contracts.MemoryGovernorGateway
import com.example.contracts.ModelStorageGateway
import com.example.contracts.ModelCatalogProvider
import com.example.contracts.ModelRepositoryGateway
import com.example.contracts.PlaybackGateway
import com.example.contracts.SettingsGateway
import com.example.contracts.TranslationGateway
import com.example.contracts.TtsRuntimeGateway
import com.example.domain.AcceleratorMode
import com.example.domain.DeviceHardwareInfo
import com.example.domain.EngineRuntimeState
import com.example.domain.MemoryGovernorSnapshot
import com.example.domain.ModelCompatibilityReport
import com.example.domain.ModelInstallStatus
import com.example.domain.ModelRole
import com.example.domain.ModelSpec
import com.example.domain.ModelUiEntry
import com.example.domain.KokoroSpeechPolicy
import com.example.domain.PlaybackStatus
import com.example.domain.SpeechTextProcessor
import com.example.domain.SpeedControlMode
import com.example.domain.StorageBreakdown
import com.example.domain.TranslationDirection
import com.example.domain.TranslationManagerUiState
import com.example.domain.UserSettings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest

private fun previewCacheKey(modelId: String, languageCode: String, voiceId: String, speed: Float, spokenText: String): String {
    val payload = "$modelId|$languageCode|$voiceId|$speed|$spokenText"
    return MessageDigest.getInstance("SHA-256").digest(payload.toByteArray()).joinToString("") { "%02x".format(it) }
}

private fun writePreviewWav(outFile: File, samples: FloatArray, sampleRateHz: Int) {
    val pcm16 = ShortArray(samples.size) { i -> (samples[i].coerceIn(-1f, 1f) * 32767f).toInt().toShort() }
    val dataBytes = pcm16.size * 2
    val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
        .put("RIFF".toByteArray(Charsets.US_ASCII)).putInt(36 + dataBytes)
        .put("WAVEfmt ".toByteArray(Charsets.US_ASCII)).putInt(16).putShort(1).putShort(1)
        .putInt(sampleRateHz).putInt(sampleRateHz * 2).putShort(2).putShort(16)
        .put("data".toByteArray(Charsets.US_ASCII)).putInt(dataBytes)
    val pcmBuffer = ByteBuffer.allocate(dataBytes).order(ByteOrder.LITTLE_ENDIAN)
    pcm16.forEach(pcmBuffer::putShort)
    FileOutputStream(outFile).use { it.write(header.array()); it.write(pcmBuffer.array()) }
}

class ModelsAndSettingsViewModel(
    private val modelRepo: ModelRepositoryGateway,
    private val settingsRepo: SettingsGateway,
    private val engineManager: TranslationGateway,
    private val ttsEngineManager: TtsRuntimeGateway,
    private val speechTranscriptionManager: AudioTranscriptionGateway,
    private val playbackController: PlaybackGateway,
    private val memoryGovernor: MemoryGovernorGateway,
    private val modelCatalog: ModelCatalogProvider,
    private val audioSamplePlayer: AudioSamplePlayerGateway? = null,
    private val storageManager: ModelStorageGateway? = null,
    val hardwareInfo: DeviceHardwareInfo,
    private val evaluateModelCompatibility: (ModelSpec) -> ModelCompatibilityReport
) : ViewModel() {

    val settings: StateFlow<UserSettings> = settingsRepo.settingsFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), UserSettings())

    val models: StateFlow<List<ModelUiEntry>> = modelRepo
        .observeAllModels(
            activeTtsIdFlow = settingsRepo.settingsFlow.map { it.activeModelId },
            activeAsrIdFlow = settingsRepo.settingsFlow.map { it.activeAsrModelId }
        )
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val engineRuntimeState: StateFlow<EngineRuntimeState> = ttsEngineManager.runtimeState
    val memoryGovernorSnapshot: StateFlow<MemoryGovernorSnapshot> = memoryGovernor.snapshot
    val translationState: StateFlow<TranslationManagerUiState> = engineManager.state

    private val _storageBreakdown = MutableStateFlow(modelRepo.getStorageBreakdown())
    val storageBreakdown: StateFlow<StorageBreakdown> = _storageBreakdown.asStateFlow()

    private val _actionMessage = MutableStateFlow<String?>(null)
    val actionMessage: StateFlow<String?> = _actionMessage.asStateFlow()

    private var previewJob: Job? = null

    fun refreshStorageAndTranslation() {
        _storageBreakdown.value = modelRepo.getStorageBreakdown()
        viewModelScope.launch {
            engineManager.refreshAllStatuses()
            memoryGovernor.evaluateAndEnforce()
        }
    }

    fun releaseIdleEnginesNow() {
        viewModelScope.launch {
            val pbStatus = playbackController.state.value.status
            if (pbStatus != PlaybackStatus.PLAYING && pbStatus != PlaybackStatus.BUFFERING) {
                ttsEngineManager.releaseActiveEngine()
            }
            if (!speechTranscriptionManager.isTranscribing) {
                speechTranscriptionManager.releaseActiveEngine()
            }
            memoryGovernor.evaluateAndEnforce()
            _actionMessage.value = "تم تحرير الذاكرة من المحركات الخاملة بنجاح."
        }
    }

    fun startOrResumeDownload(modelId: String) {
        val spec = modelCatalog.findById(modelId)
        if (spec != null) {
            val compat = evaluateModelCompatibility(spec)
            if (!compat.isSupported) {
                _actionMessage.value = compat.detailsAr ?: compat.summaryAr
                return
            }
        }
        modelRepo.startOrResumeDownload(modelId)
    }

    fun pauseDownload(modelId: String) {
        modelRepo.pauseDownload(modelId)
    }

    fun cancelDownload(modelId: String) {
        viewModelScope.launch {
            modelRepo.cancelAndDiscardDownload(modelId)
            _storageBreakdown.value = modelRepo.getStorageBreakdown()
        }
    }

    fun activateModel(entry: ModelUiEntry) {
        if (!entry.compatibility.isSupported) {
            _actionMessage.value = entry.compatibility.detailsAr ?: entry.compatibility.summaryAr
            return
        }
        if (entry.status != ModelInstallStatus.INSTALLED) {
            _actionMessage.value = "يجب تثبيت النموذج والتحقق منه أولاً قبل تفعيله."
            return
        }
        viewModelScope.launch {
            if (entry.spec.role == ModelRole.ASR) {
                settingsRepo.setActiveAsrModelId(entry.spec.id)
                _actionMessage.value = "تم تعيين «${entry.spec.displayName}» كنموذج التعرف على الكلام النشط."
            } else {
                playbackController.stop()
                val res = ttsEngineManager.switchModel(entry.spec.id, settings.value.acceleratorMode)
                res.onSuccess {
                    settingsRepo.setActiveModelId(entry.spec.id)
                    settingsRepo.setActiveVoiceId("")
                    _actionMessage.value = "تم تفعيل وتحميل ${entry.spec.displayName} (${it.activeAccelerator})."
                }.onFailure { err ->
                    _actionMessage.value = "فشل تحميل النموذج (تم الإبقاء على الاختيار السابق): ${err.message}"
                }
            }
            _storageBreakdown.value = modelRepo.getStorageBreakdown()
        }
    }

    fun deleteModel(modelId: String) {
        viewModelScope.launch {
            val spec = modelCatalog.findById(modelId)
            val activeGuardId = if (spec?.role == ModelRole.ASR) {
                if (speechTranscriptionManager.isTranscribing && settings.value.activeAsrModelId == modelId) {
                    modelId
                } else ""
            } else {
                settings.value.activeModelId
            }
            val res = modelRepo.deleteInstalledModel(modelId, activeGuardId)
            res.onSuccess {
                _actionMessage.value = "تم حذف النموذج وتحرير المساحة."
            }.onFailure { err ->
                _actionMessage.value = err.message
            }
            _storageBreakdown.value = modelRepo.getStorageBreakdown()
        }
    }

    fun previewVoice(entry: ModelUiEntry, voiceId: String, languageCode: String) {
        if (entry.spec.role != ModelRole.TTS || entry.status != ModelInstallStatus.INSTALLED) {
            _actionMessage.value = "ثبّت النموذج وتحقق منه أولاً لتجربة صوته."
            return
        }
        previewJob?.cancel()
        previewJob = viewModelScope.launch {
            playbackController.stop()
            _actionMessage.value = "جاري توليد عينة حقيقية من ${entry.spec.displayName}..."
            try {
                val originalText = if (languageCode.equals("en", ignoreCase = true)) {
                    "This is a short voice sample for learning clear and natural pronunciation."
                } else {
                    "Bonjour, ceci est un court échantillon vocal pour apprendre une prononciation claire et naturelle."
                }
                val spokenText = SpeechTextProcessor.prepareForSpeech(originalText, languageCode)
                val result = ttsEngineManager.synthesizeSentence(
                    modelId = entry.spec.id,
                    acceleratorMode = settings.value.acceleratorMode,
                    spokenText = spokenText,
                    voiceId = voiceId,
                    speed = KokoroSpeechPolicy.EDUCATIONAL_DEFAULT_SPEED,
                    languageCode = languageCode
                ).getOrThrow()
                val cacheKey = previewCacheKey(
                    modelId = entry.spec.id,
                    languageCode = languageCode,
                    voiceId = voiceId,
                    speed = KokoroSpeechPolicy.EDUCATIONAL_DEFAULT_SPEED,
                    spokenText = spokenText
                )
                val sampleRoot = storageManager?.savedSamplesRoot
                    ?: error("مسار عينات الصوت غير متاح")
                val sampleFile = File(sampleRoot, "model_preview_$cacheKey.wav")
                withContext(Dispatchers.IO) {
                    writePreviewWav(sampleFile, result.samples, result.sampleRateHz)
                }
                ttsEngineManager.releaseActiveEngine()
                audioSamplePlayer?.playWavFile(sampleFile.absolutePath)
                    ?: error("مشغل عينات الصوت غير متاح")
                _actionMessage.value = "تم تشغيل العينة الحقيقية: ${entry.spec.displayName} • $voiceId"
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                _actionMessage.value = "تعذر توليد عينة الصوت: ${t.message ?: "خطأ غير معروف"}"
            } finally {
                if (previewJob?.isActive != true) {
                    previewJob = null
                }
            }
        }
    }

    fun setAcceleratorMode(mode: AcceleratorMode) {
        viewModelScope.launch {
            val loadedId = ttsEngineManager.runtimeState.value.loadedModelId
            if (loadedId != null) {
                playbackController.stop()
                val res = ttsEngineManager.switchModel(loadedId, mode)
                res.onSuccess {
                    settingsRepo.setAcceleratorMode(mode)
                }.onFailure { err ->
                    _actionMessage.value = "تعذر تطبيق وضع التسريع الجديد: ${err.message}"
                }
            } else {
                settingsRepo.setAcceleratorMode(mode)
            }
        }
    }

    fun setSpeedControlMode(mode: SpeedControlMode) {
        viewModelScope.launch { settingsRepo.setSpeedControlMode(mode) }
    }

    fun setFontSize(sizeSp: Float) {
        viewModelScope.launch { settingsRepo.setReaderFontSize(sizeSp) }
    }

    fun setLineHeight(mult: Float) {
        viewModelScope.launch { settingsRepo.setReaderLineHeight(mult) }
    }

    fun setNightMode(enabled: Boolean) {
        viewModelScope.launch { settingsRepo.setNightMode(enabled) }
    }

    fun downloadTranslationPack(direction: TranslationDirection) {
        viewModelScope.launch {
            engineManager.downloadPack(direction)
            _storageBreakdown.value = modelRepo.getStorageBreakdown()
        }
    }

    fun deleteTranslationPack(direction: TranslationDirection) {
        viewModelScope.launch {
            engineManager.deletePack(direction)
            _storageBreakdown.value = modelRepo.getStorageBreakdown()
        }
    }

    fun clearAudioCache() {
        modelRepo.clearAudioCache()
        _storageBreakdown.value = modelRepo.getStorageBreakdown()
        _actionMessage.value = "تم تنظيف ذاكرة الصوت المؤقتة."
    }

    fun dismissMessage() {
        _actionMessage.value = null
    }

    override fun onCleared() {
        previewJob?.cancel()
        super.onCleared()
    }
}
