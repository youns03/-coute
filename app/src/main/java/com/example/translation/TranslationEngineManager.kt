package com.example.translation

import com.example.contracts.LocalRuntimeKernel
import com.example.contracts.ManagedEngineLifecycle
import com.example.contracts.SentenceTranslationCacheStore
import com.example.contracts.TranslationEngine
import com.example.contracts.TranslationGateway
import com.example.contracts.VocabularyLookupStore
import com.example.domain.DirectionPackState
import com.example.domain.EngineLifecyclePhase
import com.example.domain.EngineLifecycleSnapshot
import com.example.domain.RuntimeEngineKind
import com.example.domain.Sentence
import com.example.domain.SourceLanguage
import com.example.domain.TranslationDirection
import com.example.domain.TranslationManagerUiState
import com.example.domain.TranslationPackStatus
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext

/**
 * Single shared manager for all Phase 1 offline translation engines (FR -> AR and EN -> AR).
 * Shared identically by both the Reader and the Background File Translator so models are never duplicated.
 * Implements [ManagedEngineLifecycle] so the central runtime kernel can suspend, release, and recover
 * translation sessions cleanly under memory pressure.
 */
class TranslationEngineManager(
    private val sentenceCacheStore: SentenceTranslationCacheStore,
    private val vocabularyLookupStore: VocabularyLookupStore,
    private val engines: Map<TranslationDirection, TranslationEngine> = mapOf(
        TranslationDirection.FR_TO_AR to MlKitTranslationEngine(TranslationDirection.FR_TO_AR),
        TranslationDirection.EN_TO_AR to MlKitTranslationEngine(TranslationDirection.EN_TO_AR)
    ),
    @Volatile
    private var runtimeKernel: LocalRuntimeKernel? = null
) : TranslationGateway, ManagedEngineLifecycle {

    private val _state = MutableStateFlow(TranslationManagerUiState())
    override val state: StateFlow<TranslationManagerUiState> = _state.asStateFlow()

    override val engineKind: RuntimeEngineKind = RuntimeEngineKind.TRANSLATION

    private val _lifecycleSnapshot = MutableStateFlow(EngineLifecycleSnapshot(kind = RuntimeEngineKind.TRANSLATION))
    override val lifecycleSnapshot: StateFlow<EngineLifecycleSnapshot> = _lifecycleSnapshot.asStateFlow()

    @Volatile
    private var hasOpenSession: Boolean = false

    @Volatile
    private var isTranslatingFlag: Boolean = false

    @Volatile
    private var lastDirection: TranslationDirection? = null

    val isSessionLoaded: Boolean
        get() = hasOpenSession

    val isBusy: Boolean
        get() = isTranslatingFlag

    fun attachRuntimeKernel(kernel: LocalRuntimeKernel) {
        runtimeKernel = kernel
    }

    private fun updateLifecycle(
        phase: EngineLifecyclePhase,
        activeModelId: String? = lastDirection?.shortBadge,
        lastSuspendedId: String? = _lifecycleSnapshot.value.lastSuspendedModelId,
        error: String? = null
    ) {
        _lifecycleSnapshot.value = EngineLifecycleSnapshot(
            kind = RuntimeEngineKind.TRANSLATION,
            phase = phase,
            activeModelId = activeModelId,
            lastSuspendedModelId = lastSuspendedId,
            lastError = error,
            updatedAtMs = System.currentTimeMillis()
        )
        _state.update { it.copy(lifecyclePhase = phase) }
    }

    override fun getEngine(direction: TranslationDirection): TranslationEngine =
        engines.getValue(direction)

    override suspend fun refreshAllStatuses() = withContext(Dispatchers.IO) {
        var anyReady = false
        var anyError: String? = null
        TranslationDirection.entries.forEach { dir ->
            val engine = engines.getValue(dir)
            val readyResult = runCatching { engine.isModelReady() }
            val newState = readyResult.fold(
                onSuccess = { ready ->
                    if (ready) {
                        anyReady = true
                        DirectionPackState(
                            direction = dir,
                            status = TranslationPackStatus.READY,
                            statusMessage = "حزمة ${dir.displayNameAr} مثبّتة وجاهزة دون إنترنت."
                        )
                    } else {
                        DirectionPackState(
                            direction = dir,
                            status = TranslationPackStatus.NOT_DOWNLOADED,
                            statusMessage = "حزمة ${dir.displayNameAr} غير مثبّتة (~30 MB). نزّلها مرة واحدة للقارئ ومترجم الملفات."
                        )
                    }
                },
                onFailure = { err ->
                    anyError = err.message
                    DirectionPackState(
                        direction = dir,
                        status = TranslationPackStatus.ERROR,
                        statusMessage = err.message ?: "تعذر فحص حزمة ${dir.shortBadge}"
                    )
                }
            )
            updateDirectionState(dir, newState)
        }
        val currentPhase = _lifecycleSnapshot.value.phase
        when {
            currentPhase == EngineLifecyclePhase.SUSPENDED -> Unit
            anyError != null && !anyReady -> updateLifecycle(EngineLifecyclePhase.ERROR, error = anyError)
            anyReady && hasOpenSession -> updateLifecycle(EngineLifecyclePhase.READY)
            !anyReady && !hasOpenSession -> updateLifecycle(EngineLifecyclePhase.UNLOADED, activeModelId = null)
        }
    }

    override suspend fun downloadPack(direction: TranslationDirection): Result<Unit> {
        updateLifecycle(EngineLifecyclePhase.LOADING, activeModelId = direction.shortBadge)
        updateDirectionState(
            direction,
            DirectionPackState(
                direction = direction,
                status = TranslationPackStatus.DOWNLOADING,
                statusMessage = "جاري تنزيل حزمة ${direction.displayNameAr}..."
            )
        )
        val result = engines.getValue(direction).downloadModel()
        result.onSuccess {
            hasOpenSession = true
            lastDirection = direction
            updateDirectionState(
                direction,
                DirectionPackState(
                    direction = direction,
                    status = TranslationPackStatus.READY,
                    statusMessage = "تم تثبيت حزمة ${direction.displayNameAr} بنجاح وتعمل دون إنترنت."
                )
            )
            updateLifecycle(EngineLifecyclePhase.READY, activeModelId = direction.shortBadge)
        }.onFailure { err ->
            val msg = err.message ?: "خطأ في الاتصال"
            updateDirectionState(
                direction,
                DirectionPackState(
                    direction = direction,
                    status = TranslationPackStatus.ERROR,
                    statusMessage = "تعذر تنزيل ${direction.shortBadge}: $msg"
                )
            )
            updateLifecycle(EngineLifecyclePhase.ERROR, activeModelId = direction.shortBadge, error = msg)
        }
        return result
    }

    override suspend fun deletePack(direction: TranslationDirection): Result<Unit> {
        val otherDirection = if (direction == TranslationDirection.FR_TO_AR) {
            TranslationDirection.EN_TO_AR
        } else {
            TranslationDirection.FR_TO_AR
        }
        val otherReady = runCatching { engines.getValue(otherDirection).isModelReady() }.getOrDefault(false)
        val res = engines.getValue(direction).deleteSourcePack(deleteSharedArabicTarget = !otherReady)
        res.onSuccess {
            updateDirectionState(
                direction,
                DirectionPackState(
                    direction = direction,
                    status = TranslationPackStatus.NOT_DOWNLOADED,
                    statusMessage = "تم حذف حزمة ${direction.displayNameAr}."
                )
            )
            if (!otherReady) {
                hasOpenSession = false
                updateLifecycle(EngineLifecyclePhase.UNLOADED, activeModelId = null)
            }
        }
        return res
    }

    override suspend fun isDirectionReady(direction: TranslationDirection): Boolean =
        engines.getValue(direction).isModelReady()

    private suspend fun executeManagedTranslate(
        direction: TranslationDirection,
        isInteractive: Boolean,
        block: suspend () -> Result<String>
    ): Result<String> {
        runtimeKernel?.prepareExecution(
            kind = RuntimeEngineKind.TRANSLATION,
            requiredSpec = null,
            isInteractive = isInteractive
        )?.onFailure { err ->
            return Result.failure(err)
        }

        val prevPhase = _lifecycleSnapshot.value.phase
        if (!hasOpenSession || prevPhase == EngineLifecyclePhase.SUSPENDED || prevPhase == EngineLifecyclePhase.UNLOADED) {
            updateLifecycle(EngineLifecyclePhase.LOADING, activeModelId = direction.shortBadge)
        }
        isTranslatingFlag = true
        lastDirection = direction
        updateLifecycle(EngineLifecyclePhase.RUNNING, activeModelId = direction.shortBadge)
        return try {
            val res = block()
            if (res.isSuccess) {
                hasOpenSession = true
                updateLifecycle(EngineLifecyclePhase.READY, activeModelId = direction.shortBadge)
            } else {
                val msg = res.exceptionOrNull()?.message ?: "تعذرت الترجمة المحلية"
                updateLifecycle(EngineLifecyclePhase.ERROR, activeModelId = direction.shortBadge, error = msg)
            }
            res
        } finally {
            isTranslatingFlag = false
        }
    }

    override suspend fun translateRaw(direction: TranslationDirection, text: String): Result<String> =
        executeManagedTranslate(direction, isInteractive = false) {
            engines.getValue(direction).translateText(text)
        }

    override suspend fun translateSentence(
        sentenceId: Long,
        sourceLanguage: SourceLanguage,
        originalText: String,
        cachedTranslation: String?
    ): Result<String> = withContext(Dispatchers.IO) {
        if (!cachedTranslation.isNullOrBlank()) {
            return@withContext Result.success(cachedTranslation)
        }
        val direction = TranslationDirection.forSource(sourceLanguage)
        executeManagedTranslate(direction, isInteractive = true) {
            engines.getValue(direction).translateText(originalText)
        }.onSuccess { arabic ->
            if (sentenceId > 0L && arabic.isNotBlank()) {
                sentenceCacheStore.updateSentenceTranslation(sentenceId, arabic)
            }
        }
    }

    override suspend fun translateParagraph(
        sentences: List<Sentence>,
        sourceLanguage: SourceLanguage
    ): Result<Int> = withContext(Dispatchers.IO) {
        runCatching {
            val direction = TranslationDirection.forSource(sourceLanguage)
            val engine = engines.getValue(direction)
            val pending = sentences.filter { it.cachedArabicTranslation.isNullOrBlank() }
            if (pending.isEmpty()) return@runCatching 0

            runtimeKernel?.prepareExecution(
                kind = RuntimeEngineKind.TRANSLATION,
                requiredSpec = null,
                isInteractive = true
            )?.getOrThrow()

            if (!hasOpenSession) {
                updateLifecycle(EngineLifecyclePhase.LOADING, activeModelId = direction.shortBadge)
            }
            isTranslatingFlag = true
            lastDirection = direction
            updateLifecycle(EngineLifecyclePhase.RUNNING, activeModelId = direction.shortBadge)
            try {
                var translatedCount = 0
                for (s in pending) {
                    val arabic = engine.translateText(s.originalText).getOrThrow()
                    if (s.id > 0L && arabic.isNotBlank()) {
                        sentenceCacheStore.updateSentenceTranslation(s.id, arabic)
                    }
                    translatedCount++
                }
                hasOpenSession = true
                updateLifecycle(EngineLifecyclePhase.READY, activeModelId = direction.shortBadge)
                translatedCount
            } catch (t: Throwable) {
                updateLifecycle(
                    EngineLifecyclePhase.ERROR,
                    activeModelId = direction.shortBadge,
                    error = t.message
                )
                throw t
            } finally {
                isTranslatingFlag = false
            }
        }
    }

    override suspend fun translateWord(sourceLanguage: SourceLanguage, rawWord: String): Result<String> =
        withContext(Dispatchers.IO) {
            val clean = rawWord.trim()
            if (clean.isEmpty()) return@withContext Result.failure(IllegalArgumentException("كلمة فارغة"))
            val lowercase = clean.lowercase()
            val cached = vocabularyLookupStore.findArabicTranslation(clean)
                ?: if (lowercase != clean) vocabularyLookupStore.findArabicTranslation(lowercase) else null
            if (!cached.isNullOrBlank()) {
                return@withContext Result.success(cached)
            }
            val direction = TranslationDirection.forSource(sourceLanguage)
            executeManagedTranslate(direction, isInteractive = true) {
                engines.getValue(direction).translateText(clean)
            }
        }

    private fun updateDirectionState(direction: TranslationDirection, newState: DirectionPackState) {
        _state.update { current ->
            when (direction) {
                TranslationDirection.FR_TO_AR -> current.copy(frToAr = newState)
                TranslationDirection.EN_TO_AR -> current.copy(enToAr = newState)
            }
        }
    }

    override suspend fun suspendEngine(reason: String?) {
        val prevDir = lastDirection?.shortBadge
        if (hasOpenSession) {
            updateLifecycle(EngineLifecyclePhase.RELEASING, activeModelId = prevDir)
        }
        engines.values.forEach { runCatching { it.close() } }
        hasOpenSession = false
        updateLifecycle(
            phase = EngineLifecyclePhase.SUSPENDED,
            activeModelId = null,
            lastSuspendedId = prevDir,
            error = reason
        )
    }

    override suspend fun releaseEngine() {
        val prevDir = lastDirection?.shortBadge
        if (hasOpenSession) {
            updateLifecycle(EngineLifecyclePhase.RELEASING, activeModelId = prevDir)
        }
        engines.values.forEach { runCatching { it.close() } }
        hasOpenSession = false
        updateLifecycle(EngineLifecyclePhase.UNLOADED, activeModelId = null, lastSuspendedId = null)
    }

    override suspend fun recoverFromError(): Result<Unit> {
        refreshAllStatuses()
        val anyReady = TranslationDirection.entries.any { runCatching { isDirectionReady(it) }.getOrDefault(false) }
        return if (anyReady) {
            hasOpenSession = true
            val dir = lastDirection?.shortBadge
                ?: TranslationDirection.entries.firstOrNull { runCatching { isDirectionReady(it) }.getOrDefault(false) }?.shortBadge
            updateLifecycle(EngineLifecyclePhase.READY, activeModelId = dir, error = null)
            Result.success(Unit)
        } else {
            hasOpenSession = false
            updateLifecycle(EngineLifecyclePhase.UNLOADED, activeModelId = null, error = null)
            Result.success(Unit)
        }
    }

    override fun closeAll() {
        engines.values.forEach { it.close() }
        hasOpenSession = false
        updateLifecycle(EngineLifecyclePhase.UNLOADED, activeModelId = null, lastSuspendedId = null)
    }
}
