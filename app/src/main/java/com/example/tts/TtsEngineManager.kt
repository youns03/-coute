package com.example.tts

import android.content.Context
import android.os.SystemClock
import com.example.contracts.AppContainerProvider
import com.example.contracts.DeviceHardwareProbe
import com.example.contracts.LocalRuntimeKernel
import com.example.contracts.ManagedEngineLifecycle
import com.example.contracts.ModelCatalogProvider
import com.example.contracts.ModelStorageGateway
import com.example.contracts.TtsEngine
import com.example.contracts.TtsEngineFactory
import com.example.contracts.TtsRuntimeGateway
import com.example.domain.AcceleratorMode
import com.example.domain.BenchmarkItem
import com.example.domain.BenchmarkReport
import com.example.domain.EngineLifecyclePhase
import com.example.domain.EngineLifecycleSnapshot
import com.example.domain.EngineRuntimeState
import com.example.domain.EngineType
import com.example.domain.MemoryDiagnostics
import com.example.domain.ModelRole
import com.example.domain.ModelSpec
import com.example.domain.RuntimeEngineKind
import com.example.domain.SpeechTextProcessor
import com.example.domain.TtsStreamChunk
import com.example.domain.TtsSynthesisResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

class TtsEngineManager internal constructor(
    private val context: Context,
    private val storageManager: ModelStorageGateway,
    private val modelCatalog: ModelCatalogProvider,
    private val engineFactories: Map<EngineType, TtsEngineFactory> = defaultFactories(context, storageManager, modelCatalog),
    private val engineFactory: ((ModelSpec) -> TtsEngine)? = null,
    private val packageVerifier: ((ModelSpec) -> Boolean)? = null,
    private val hardwareProbe: DeviceHardwareProbe? = null,
    @Volatile
    private var runtimeKernel: LocalRuntimeKernel? = null
) : TtsRuntimeGateway, ManagedEngineLifecycle {
    constructor(
        context: Context,
        storageManager: ModelStorageGateway,
        modelCatalog: ModelCatalogProvider,
        hardwareProbe: DeviceHardwareProbe? = null
    ) : this(
        context = context,
        storageManager = storageManager,
        modelCatalog = modelCatalog,
        engineFactories = defaultFactories(context, storageManager, modelCatalog, hardwareProbe),
        engineFactory = null,
        packageVerifier = null,
        hardwareProbe = hardwareProbe
    )

    companion object {
        fun defaultFactories(
            context: Context,
            storageManager: ModelStorageGateway,
            modelCatalog: ModelCatalogProvider,
            hardwareProbe: DeviceHardwareProbe? = null
        ): Map<EngineType, TtsEngineFactory> = mapOf(
            EngineType.KOKORO_LITERT to TtsEngineFactory {
                KokoroLiteRtTtsEngine(context, storageManager, modelCatalog, hardwareProbe)
            },
            EngineType.PIPER_SHERPA_ONNX to TtsEngineFactory {
                PiperSherpaTtsEngine(storageManager)
            }
        )
    }

    private fun resolveProbe(): DeviceHardwareProbe? =
        hardwareProbe ?: runCatching { (context.applicationContext as? AppContainerProvider)?.container?.hardwareProbe }.getOrNull()

    private fun readHardwareInfo() =
        resolveProbe()?.getDeviceHardwareInfo()
            ?: com.example.domain.DeviceHardwareInfo(
                deviceModel = "${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL}".trim(),
                primaryAbi = android.os.Build.SUPPORTED_ABIS?.firstOrNull() ?: "unknown",
                supportedAbis = android.os.Build.SUPPORTED_ABIS?.toList().orEmpty(),
                is64BitSupported = android.os.Build.SUPPORTED_ABIS?.any { it.contains("64") } == true,
                totalRamMb = 0L,
                availableRamMb = 0L,
                androidVersion = android.os.Build.VERSION.RELEASE ?: "unknown",
                sdkInt = android.os.Build.VERSION.SDK_INT
            )

    private fun readProcessPssMb(): Float =
        resolveProbe()?.getProcessPssMb() ?: 0f

    private val mutex = Mutex()
    @Volatile
    private var activeEngine: TtsEngine? = null

    @Volatile
    private var lastLoadedModelId: String? = null

    @Volatile
    private var lastLoadedAcceleratorMode: AcceleratorMode = AcceleratorMode.AUTO_GPU_WITH_CPU_FALLBACK

    private val _runtimeState = MutableStateFlow(EngineRuntimeState())
    override val runtimeState: StateFlow<EngineRuntimeState> = _runtimeState.asStateFlow()

    override val engineKind: RuntimeEngineKind = RuntimeEngineKind.TTS

    private val _lifecycleSnapshot = MutableStateFlow(EngineLifecycleSnapshot(kind = RuntimeEngineKind.TTS))
    override val lifecycleSnapshot: StateFlow<EngineLifecycleSnapshot> = _lifecycleSnapshot.asStateFlow()

    @Volatile
    private var onTtsActivityCallback: (() -> Unit)? = null

    override val isEngineLoaded: Boolean
        get() = activeEngine?.isLoaded == true

    fun attachRuntimeKernel(kernel: LocalRuntimeKernel) {
        runtimeKernel = kernel
    }

    private fun resolveKernel(): LocalRuntimeKernel? =
        runtimeKernel ?: runCatching { (context.applicationContext as? AppContainerProvider)?.container?.localRuntimeKernel }.getOrNull()

    private fun updateLifecycle(
        phase: EngineLifecyclePhase,
        activeModelId: String? = activeEngine?.takeIf { it.isLoaded }?.modelId,
        lastSuspendedId: String? = _lifecycleSnapshot.value.lastSuspendedModelId,
        error: String? = null
    ) {
        _lifecycleSnapshot.value = EngineLifecycleSnapshot(
            kind = RuntimeEngineKind.TTS,
            phase = phase,
            activeModelId = activeModelId,
            lastSuspendedModelId = lastSuspendedId,
            lastError = error,
            updatedAtMs = System.currentTimeMillis()
        )
        _runtimeState.value = _runtimeState.value.copy(lifecyclePhase = phase)
    }

    override fun supportsRole(role: ModelRole): Boolean = role == ModelRole.TTS

    override fun setOnActivityCallback(callback: () -> Unit) {
        onTtsActivityCallback = callback
    }

    private fun verifyPackageReady(spec: ModelSpec): Boolean {
        return packageVerifier?.invoke(spec)
            ?: storageManager.verifyInstalledPackage(spec, verifyIntegrity = true)
    }

    private fun createEngine(spec: ModelSpec): TtsEngine {
        return engineFactory?.invoke(spec)
            ?: engineFactories[spec.engineType]?.create(spec)
            ?: error("نموذج ${spec.displayName} مخصص للتعرف على الكلام وليس للنطق الصوتي.")
    }

    private fun releaseActiveLocked(
        errorMessage: String? = null,
        targetPhase: EngineLifecyclePhase = if (errorMessage != null) EngineLifecyclePhase.ERROR else EngineLifecyclePhase.UNLOADED,
        suspendedModelId: String? = null
    ) {
        val prevModelId = activeEngine?.modelId ?: suspendedModelId
        if (activeEngine != null) {
            updateLifecycle(
                phase = EngineLifecyclePhase.RELEASING,
                activeModelId = prevModelId,
                lastSuspendedId = _lifecycleSnapshot.value.lastSuspendedModelId,
                error = errorMessage
            )
        }
        activeEngine?.let { prev ->
            runCatching { prev.cancel() }
            runCatching { prev.release() }
        }
        activeEngine = null
        _runtimeState.value = EngineRuntimeState(
            lastError = errorMessage,
            lifecyclePhase = targetPhase
        )
        updateLifecycle(
            phase = targetPhase,
            activeModelId = null,
            lastSuspendedId = if (targetPhase == EngineLifecyclePhase.SUSPENDED) prevModelId else null,
            error = errorMessage
        )
    }

    /**
     * Resolves an installed, device-compatible model supporting [languageCode].
     * Prefers [preferredModelId]; if it only supports another language (e.g. Piper on an English book)
     * or temporarily lacks free RAM, automatically selects another compatible ready model or fails clearly.
     */
    override fun resolveModelForLanguage(
        preferredModelId: String,
        languageCode: String
    ): Result<ModelSpec> {
        val normLang = SpeechTextProcessor.normalizeLangCode(languageCode)
        val hw = readHardwareInfo()
        val preferred = modelCatalog.findById(preferredModelId)

        fun isReadyAndCompatible(spec: ModelSpec): Boolean {
            if (!MemoryDiagnostics.evaluateRuntimeMemoryForLoad(spec, hw).isSupported) return false
            if (!verifyPackageReady(spec)) return false
            if (spec.requiresEspeakData && packageVerifier == null &&
                !storageManager.verifyInstalledPackage(modelCatalog.espeakNgDataSpec, verifyIntegrity = true)
            ) {
                return false
            }
            return true
        }

        if (preferred != null && isReadyAndCompatible(preferred) && preferred.supportsLanguage(normLang)) {
            return Result.success(preferred)
        }

        val alternate = modelCatalog.ttsModels.firstOrNull { candidate ->
            candidate.id != preferredModelId &&
                candidate.supportsLanguage(normLang) &&
                isReadyAndCompatible(candidate)
        }
        if (alternate != null) {
            return Result.success(alternate)
        }

        return when {
            preferred != null && isReadyAndCompatible(preferred) && !preferred.supportsLanguage(normLang) -> {
                Result.failure(
                    IllegalStateException(
                        "النموذج النشط (${preferred.displayName}) يدعم الفرنسية فقط ولا يدعم ${if (normLang == "en") "الإنجليزية" else normLang}. ثبّت نموذج Kokoro-82M من شاشة النماذج لقراءة النصوص الإنجليزية."
                    )
                )
            }
            preferred != null && !MemoryDiagnostics.evaluateRuntimeMemoryForLoad(preferred, hw).isSupported -> {
                val report = MemoryDiagnostics.evaluateRuntimeMemoryForLoad(preferred, hw)
                Result.failure(IllegalStateException(report.detailsAr ?: report.summaryAr))
            }
            else -> {
                Result.failure(
                    IllegalStateException("لا يوجد نموذج صوتي مثبّت ومتحقق منه للغة ($normLang). افتح شاشة النماذج ونزّل نموذجاً متوافقاً.")
                )
            }
        }
    }

    override suspend fun ensureLoaded(
        modelId: String,
        acceleratorMode: AcceleratorMode
    ): Result<TtsEngine> = mutex.withLock {
        val current = activeEngine
        if (current != null && current.isLoaded && current.modelId == modelId) {
            return@withLock Result.success(current)
        }
        loadModelLocked(modelId, acceleratorMode)
    }

    override suspend fun switchModel(
        modelId: String,
        acceleratorMode: AcceleratorMode
    ): Result<TtsEngine> = mutex.withLock {
        loadModelLocked(modelId, acceleratorMode)
    }

    private suspend fun loadModelLocked(
        modelId: String,
        acceleratorMode: AcceleratorMode
    ): Result<TtsEngine> {
        // Strictly release any previously loaded model so two voice models never occupy RAM together,
        // and immediately clear runtimeState so UI never displays a released model as still active.
        releaseActiveLocked()

        val spec = modelCatalog.findById(modelId)
            ?: return Result.failure(IllegalArgumentException("نموذج غير معروف: $modelId").also {
                _runtimeState.value = EngineRuntimeState(
                    lastError = it.message,
                    lifecyclePhase = EngineLifecyclePhase.ERROR
                )
                updateLifecycle(EngineLifecyclePhase.ERROR, activeModelId = null, error = it.message)
            })

        val compat = MemoryDiagnostics.evaluateRuntimeMemoryForLoad(spec, readHardwareInfo())
        if (!compat.isSupported) {
            val msg = compat.detailsAr ?: compat.summaryAr
            _runtimeState.value = EngineRuntimeState(
                lastError = msg,
                lifecyclePhase = EngineLifecyclePhase.ERROR
            )
            updateLifecycle(EngineLifecyclePhase.ERROR, activeModelId = null, error = msg)
            return Result.failure(IllegalStateException(msg))
        }

        val modelDir = storageManager.getInstalledModelDir(modelId)
        if (!verifyPackageReady(spec)) {
            val msg = "النموذج ${spec.displayName} غير مثبّت أو فشل فحص سلامة الملفات (SHA-256)."
            _runtimeState.value = EngineRuntimeState(
                lastError = msg,
                lifecyclePhase = EngineLifecyclePhase.ERROR
            )
            updateLifecycle(EngineLifecyclePhase.ERROR, activeModelId = null, error = msg)
            return Result.failure(IllegalStateException(msg))
        }
        if (spec.requiresEspeakData && packageVerifier == null &&
            !storageManager.verifyInstalledPackage(modelCatalog.espeakNgDataSpec, verifyIntegrity = true)
        ) {
            val msg = "بيانات eSpeak-ng المرافقة مفقودة أو تالفة. أعد تنزيل النموذج من شاشة النماذج."
            _runtimeState.value = EngineRuntimeState(
                lastError = msg,
                lifecyclePhase = EngineLifecyclePhase.ERROR
            )
            updateLifecycle(EngineLifecyclePhase.ERROR, activeModelId = null, error = msg)
            return Result.failure(IllegalStateException(msg))
        }

        val ramBefore = readProcessPssMb()
        _runtimeState.value = _runtimeState.value.copy(
            isLoading = true,
            ramBeforeLoadMb = ramBefore,
            lastError = null,
            lifecyclePhase = EngineLifecyclePhase.LOADING
        )
        updateLifecycle(EngineLifecyclePhase.LOADING, activeModelId = spec.id)

        val engine = createEngine(spec)

        return try {
            val initResult = engine.initialize(spec, modelDir, acceleratorMode)
            if (initResult.isSuccess) {
                activeEngine = engine
                lastLoadedModelId = spec.id
                lastLoadedAcceleratorMode = acceleratorMode
                val ramAfter = readProcessPssMb()
                val loadMs = initResult.getOrDefault(0L)
                _runtimeState.value = EngineRuntimeState(
                    loadedModelId = spec.id,
                    loadedModelName = spec.displayName,
                    engineType = spec.engineType,
                    acceleratorLabel = engine.activeAccelerator,
                    fellBackToCpu = engine.fellBackToCpu,
                    fallbackReason = engine.fallbackReason,
                    lastLoadTimeMs = loadMs,
                    ramBeforeLoadMb = ramBefore,
                    ramAfterLoadMb = ramAfter,
                    ramPeakSynthesisMb = ramAfter,
                    isLoading = false,
                    lastError = null,
                    lifecyclePhase = EngineLifecyclePhase.READY
                )
                updateLifecycle(EngineLifecyclePhase.READY, activeModelId = spec.id)
                Result.success(engine)
            } else {
                runCatching { engine.release() }
                val cause = initResult.exceptionOrNull()
                val err = if (cause is OutOfMemoryError || cause?.cause is OutOfMemoryError) {
                    "نفدت الذاكرة المتاحة أثناء تحميل ${spec.displayName}. أغلق التطبيقات الخلفية أو استخدم Piper الخفيف."
                } else {
                    cause?.message ?: "فشل تحميل النموذج"
                }
                _runtimeState.value = EngineRuntimeState(
                    isLoading = false,
                    ramBeforeLoadMb = ramBefore,
                    lastError = err,
                    lifecyclePhase = EngineLifecyclePhase.ERROR
                )
                updateLifecycle(EngineLifecyclePhase.ERROR, activeModelId = null, error = err)
                Result.failure(cause ?: IllegalStateException(err))
            }
        } catch (oom: OutOfMemoryError) {
            runCatching { engine.release() }
            val msg = "نفدت الذاكرة المتاحة (OOM) أثناء تحميل ${spec.displayName}. أغلق التطبيقات الخلفية أو بدّل إلى Piper."
            _runtimeState.value = EngineRuntimeState(
                isLoading = false,
                ramBeforeLoadMb = ramBefore,
                lastError = msg,
                lifecyclePhase = EngineLifecyclePhase.ERROR
            )
            updateLifecycle(EngineLifecyclePhase.ERROR, activeModelId = null, error = msg)
            Result.failure(IllegalStateException(msg, oom))
        }
    }

    override suspend fun synthesizeSentence(
        modelId: String,
        acceleratorMode: AcceleratorMode,
        spokenText: String,
        voiceId: String,
        speed: Float,
        languageCode: String
    ): Result<TtsSynthesisResult> = mutex.withLock {
        val engine = if (activeEngine != null && activeEngine!!.isLoaded && activeEngine!!.modelId == modelId) {
            activeEngine!!
        } else {
            val loaded = loadModelLocked(modelId, acceleratorMode)
            if (loaded.isFailure) return@withLock Result.failure(loaded.exceptionOrNull()!!)
            loaded.getOrThrow()
        }

        val spec = modelCatalog.findById(modelId)
        val resolvedVoice = voiceId.ifBlank { spec?.defaultVoiceFor(languageCode) ?: "ff_siwis" }
        val locale = spec?.localeFor(languageCode, resolvedVoice) ?: "fr-FR"

        return@withLock try {
            onTtsActivityCallback?.invoke()
            updateLifecycle(EngineLifecyclePhase.RUNNING, activeModelId = engine.modelId)
            val res = engine.synthesize(spokenText, resolvedVoice, speed, locale)
            onTtsActivityCallback?.invoke()
            val peakRam = readProcessPssMb()
            val synth = res.getOrNull()
            val nextPhase = if (res.isSuccess && engine.isLoaded) EngineLifecyclePhase.READY else if (res.isFailure) EngineLifecyclePhase.ERROR else EngineLifecyclePhase.UNLOADED
            _runtimeState.value = _runtimeState.value.copy(
                acceleratorLabel = synth?.usedAccelerator ?: engine.activeAccelerator,
                fellBackToCpu = synth?.fellBackToCpu ?: engine.fellBackToCpu,
                fallbackReason = synth?.fallbackReason ?: engine.fallbackReason,
                ramPeakSynthesisMb = maxOf(_runtimeState.value.ramPeakSynthesisMb, peakRam),
                lastError = res.exceptionOrNull()?.message,
                lifecyclePhase = nextPhase
            )
            updateLifecycle(nextPhase, activeModelId = engine.modelId, error = res.exceptionOrNull()?.message)
            res
        } catch (oom: OutOfMemoryError) {
            val msg = "نفدت الذاكرة المتاحة أثناء النطق. تم تفريغ المحرك لحماية التطبيق."
            releaseActiveLocked(errorMessage = msg, targetPhase = EngineLifecyclePhase.ERROR)
            Result.failure(IllegalStateException(msg, oom))
        }
    }

    /**
     * True chunk-by-chunk audio streaming flow serialized safely per engine instance.
     */
    override fun synthesizeSentenceStream(
        modelId: String,
        acceleratorMode: AcceleratorMode,
        spokenText: String,
        languageCode: String,
        voiceId: String,
        speed: Float
    ): Flow<TtsStreamChunk> = channelFlow {
        mutex.withLock {
            val engine = if (activeEngine != null && activeEngine!!.isLoaded && activeEngine!!.modelId == modelId) {
                activeEngine!!
            } else {
                loadModelLocked(modelId, acceleratorMode).getOrThrow()
            }

            val spec = modelCatalog.findById(modelId)
            val resolvedVoice = voiceId.ifBlank { spec?.defaultVoiceFor(languageCode) ?: "ff_siwis" }
            val locale = spec?.localeFor(languageCode, resolvedVoice) ?: "fr-FR"

            try {
                onTtsActivityCallback?.invoke()
                updateLifecycle(EngineLifecyclePhase.RUNNING, activeModelId = engine.modelId)
                engine.synthesizeStream(spokenText, resolvedVoice, speed, locale).collect { chunk ->
                    onTtsActivityCallback?.invoke()
                    send(chunk)
                    val peakRam = readProcessPssMb()
                    _runtimeState.value = _runtimeState.value.copy(
                        acceleratorLabel = engine.activeAccelerator,
                        fellBackToCpu = engine.fellBackToCpu,
                        fallbackReason = engine.fallbackReason,
                        ramPeakSynthesisMb = maxOf(_runtimeState.value.ramPeakSynthesisMb, peakRam)
                    )
                }
                if (engine.isLoaded && activeEngine === engine) {
                    updateLifecycle(EngineLifecyclePhase.READY, activeModelId = engine.modelId)
                }
            } catch (oom: OutOfMemoryError) {
                val msg = "نفدت الذاكرة المتاحة أثناء البث الصوتي. تم تفريغ المحرك لحماية التطبيق."
                releaseActiveLocked(errorMessage = msg, targetPhase = EngineLifecyclePhase.ERROR)
                throw IllegalStateException(msg, oom)
            } catch (t: Throwable) {
                if (t is kotlinx.coroutines.CancellationException) {
                    if (engine.isLoaded && activeEngine === engine) {
                        updateLifecycle(EngineLifecyclePhase.READY, activeModelId = engine.modelId)
                    }
                    throw t
                }
                _runtimeState.value = _runtimeState.value.copy(
                    acceleratorLabel = engine.activeAccelerator,
                    fellBackToCpu = engine.fellBackToCpu,
                    fallbackReason = engine.fallbackReason,
                    lastError = t.message ?: "تعذر بث الجملة صوتياً",
                    lifecyclePhase = EngineLifecyclePhase.ERROR
                )
                updateLifecycle(EngineLifecyclePhase.ERROR, activeModelId = engine.modelId, error = t.message)
                throw t
            }
        }
    }.flowOn(Dispatchers.IO)

    /**
     * Runs a real load + short synthesis verification test right after download/extraction
     * before marking a model as permanently installed.
     */
    override suspend fun verifyModelLoadable(spec: ModelSpec, extractedDir: File): Result<Unit> = withContext(Dispatchers.IO) {
        mutex.withLock {
            runCatching {
                val compat = MemoryDiagnostics.evaluateRuntimeMemoryForLoad(spec, readHardwareInfo())
                if (!compat.isSupported) {
                    error(compat.detailsAr ?: compat.summaryAr)
                }

                // Evict any currently loaded model BEFORE allocating verification buffers and keep runtimeState accurate
                releaseActiveLocked()

                val testEngine = createEngine(spec)
                try {
                    val initRes = testEngine.initialize(spec, extractedDir, AcceleratorMode.AUTO_GPU_WITH_CPU_FALLBACK)
                    initRes.getOrThrow()
                    val synRes = testEngine.synthesize(
                        spokenText = "Bonjour.",
                        voiceId = spec.defaultVoiceFor("fr"),
                        speed = 1.0f,
                        locale = spec.localeFor("fr")
                    )
                    val audio = synRes.getOrThrow()
                    if (audio.samples.isEmpty()) {
                        error("النموذج لم ينتج أي عينات صوتية في اختبار التحقق.")
                    }
                } catch (oom: OutOfMemoryError) {
                    val msg = "نفدت الذاكرة أثناء اختبار تحميل ${spec.displayName}. أغلق التطبيقات الخلفية أو استخدم Piper."
                    _runtimeState.value = EngineRuntimeState(lastError = msg)
                    throw IllegalStateException(msg, oom)
                } finally {
                    runCatching { testEngine.cancel() }
                    runCatching { testEngine.release() }
                }
            }.onFailure { err ->
                if (_runtimeState.value.loadedModelId != null || _runtimeState.value.lastError.isNullOrBlank()) {
                    _runtimeState.value = EngineRuntimeState(
                        lastError = err.message ?: "فشل اختبار تحميل ${spec.displayName}."
                    )
                }
            }
        }
    }

    override suspend fun runBenchmarkItem(
        spec: ModelSpec,
        item: BenchmarkItem,
        acceleratorMode: AcceleratorMode,
        speedFactor: Float
    ): Result<BenchmarkReport> = mutex.withLock {
        runCatching {
            val ramBefore = readProcessPssMb()
            val loadRes = loadModelLocked(spec.id, acceleratorMode)
            val engine = loadRes.getOrThrow()
            val ramAfterLoad = readProcessPssMb()
            val loadTimeMs = _runtimeState.value.lastLoadTimeMs

            val sentences = SpeechTextProcessor.splitAndPreprocess(item.frenchText, "fr")
            val allSamples = mutableListOf<Float>()
            var sampleRate = engine.sampleRateHz
            var firstChunkTimeMs = -1L
            val totalStartMs = SystemClock.elapsedRealtime()
            var peakRam = ramAfterLoad
            val voice = spec.defaultVoiceFor("fr")
            val locale = spec.localeFor("fr")

            try {
                for (s in sentences) {
                    var emittedFirst = false
                    engine.synthesizeStream(s.spokenText, voice, speedFactor, locale).collect { chunk ->
                        if (!emittedFirst && firstChunkTimeMs < 0L) {
                            firstChunkTimeMs = SystemClock.elapsedRealtime() - totalStartMs
                            emittedFirst = true
                        }
                        sampleRate = chunk.sampleRateHz
                        chunk.samples.forEach { allSamples.add(it) }
                        peakRam = maxOf(peakRam, readProcessPssMb())
                    }
                }
            } catch (oom: OutOfMemoryError) {
                val msg = "نفدت الذاكرة المتاحة أثناء الاختبار المرجعي لنموذج ${spec.displayName}."
                releaseActiveLocked(errorMessage = msg)
                throw IllegalStateException(msg, oom)
            }
            val totalSynthMs = (SystemClock.elapsedRealtime() - totalStartMs).coerceAtLeast(1L)
            val pcmArray = allSamples.toFloatArray()
            val audioDurationMs = ((pcmArray.size.toDouble() / sampleRate.toDouble()) * 1000.0).toLong().coerceAtLeast(1L)
            val rtf = totalSynthMs.toFloat() / audioDurationMs.toFloat()

            val wavFile = File(
                storageManager.savedSamplesRoot,
                "${spec.id}_${item.id}_${System.currentTimeMillis()}.wav"
            )
            WavFileWriter.writeFloatMonoWav(wavFile, pcmArray, sampleRate)

            val hw = readHardwareInfo()
            val note = buildString {
                append("Sentences=${sentences.size}, Samples=${pcmArray.size}, SR=${sampleRate}Hz")
                if (engine.fellBackToCpu && !engine.fallbackReason.isNullOrBlank()) {
                    append(" | Fallback: ${engine.fallbackReason}")
                }
            }

            BenchmarkReport(
                modelId = spec.id,
                modelDisplayName = spec.displayName,
                engineType = spec.engineType.displayName,
                acceleratorUsed = engine.activeAccelerator,
                fellBackToCpu = engine.fellBackToCpu,
                corpusItemId = item.id,
                corpusCategory = item.categoryAr,
                speedFactor = speedFactor,
                modelLoadTimeMs = loadTimeMs,
                ttfaMs = firstChunkTimeMs.coerceAtLeast(1L),
                totalSynthesisMs = totalSynthMs,
                audioDurationMs = audioDurationMs,
                realTimeFactor = rtf,
                ramBeforeLoadMb = ramBefore,
                ramAfterLoadMb = ramAfterLoad,
                ramPeakSynthesisMb = peakRam,
                deviceModel = hw.deviceModel,
                socOrAbi = hw.primaryAbi,
                totalRamMb = hw.totalRamMb,
                androidVersion = "Android ${hw.androidVersion} (API ${hw.sdkInt})",
                wavSamplePath = wavFile.absolutePath,
                notes = note
            )
        }
    }

    override fun cancelActiveSynthesis() {
        activeEngine?.cancel()
    }

    override suspend fun releaseActiveEngine() {
        mutex.withLock {
            releaseActiveLocked()
        }
    }

    override suspend fun suspendEngine(reason: String?) {
        mutex.withLock {
            val targetId = activeEngine?.modelId ?: lastLoadedModelId
            releaseActiveLocked(
                errorMessage = reason,
                targetPhase = EngineLifecyclePhase.SUSPENDED,
                suspendedModelId = targetId
            )
        }
    }

    override suspend fun releaseEngine() {
        releaseActiveEngine()
    }

    override suspend fun recoverFromError(): Result<Unit> {
        return mutex.withLock {
            val current = activeEngine
            if (current != null && current.isLoaded) {
                updateLifecycle(EngineLifecyclePhase.READY, activeModelId = current.modelId, error = null)
                return@withLock Result.success(Unit)
            }
            val modelToRestore = _lifecycleSnapshot.value.lastSuspendedModelId ?: lastLoadedModelId
            if (modelToRestore.isNullOrBlank()) {
                _runtimeState.value = _runtimeState.value.copy(lastError = null, lifecyclePhase = EngineLifecyclePhase.UNLOADED)
                updateLifecycle(EngineLifecyclePhase.UNLOADED, activeModelId = null, error = null)
                return@withLock Result.success(Unit)
            }
            loadModelLocked(modelToRestore, lastLoadedAcceleratorMode).map { Unit }
        }
    }
}

object WavFileWriter {
    fun writeFloatMonoWav(outFile: File, samples: FloatArray, sampleRateHz: Int) {
        val pcm16 = ShortArray(samples.size) { i ->
            (samples[i].coerceIn(-1f, 1f) * 32767f).toInt().toShort()
        }
        val dataBytes = pcm16.size * 2
        val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
        header.put("RIFF".toByteArray(Charsets.US_ASCII))
        header.putInt(36 + dataBytes)
        header.put("WAVE".toByteArray(Charsets.US_ASCII))
        header.put("fmt ".toByteArray(Charsets.US_ASCII))
        header.putInt(16) // PCM chunk size
        header.putShort(1) // PCM format
        header.putShort(1) // Mono
        header.putInt(sampleRateHz)
        header.putInt(sampleRateHz * 2)
        header.putShort(2)
        header.putShort(16)
        header.put("data".toByteArray(Charsets.US_ASCII))
        header.putInt(dataBytes)

        val pcmBuffer = ByteBuffer.allocate(dataBytes).order(ByteOrder.LITTLE_ENDIAN)
        pcm16.forEach { pcmBuffer.putShort(it) }

        FileOutputStream(outFile).use { fos ->
            fos.write(header.array())
            fos.write(pcmBuffer.array())
        }
    }
}
