package com.example.runtime

import android.content.ComponentCallbacks2
import android.content.Context
import com.example.contracts.DeviceHardwareProbe
import com.example.contracts.MemoryGovernorGateway
import com.example.domain.MemoryDiagnostics
import com.example.domain.MemoryGovernorSnapshot
import com.example.domain.ModelSpec
import com.example.domain.RuntimeEngineKind
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Monitors local runtime memory footprint, proactively frees headroom before heavy engine
 * allocations, and automatically suspends/unloads idle TTS, ASR, and Translation engines
 * after inactivity or memory pressure without interrupting active foreground tasks.
 */
class RuntimeMemoryGovernor(
    private val context: Context,
    private val idleTimeoutMs: Long = DEFAULT_IDLE_TIMEOUT_MS,
    private val checkIntervalMs: Long = DEFAULT_CHECK_INTERVAL_MS,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
    private val nowProvider: () -> Long = { System.currentTimeMillis() },
    private val isTtsBusyProvider: () -> Boolean,
    private val isTtsLoadedProvider: () -> Boolean,
    private val releaseTtsEngine: suspend () -> Unit,
    private val isAsrBusyProvider: () -> Boolean,
    private val isAsrLoadedProvider: () -> Boolean,
    private val releaseAsrEngine: suspend () -> Unit,
    private val hardwareProbe: DeviceHardwareProbe = AndroidDeviceHardwareProbe(context),
    private val isTranslationBusyProvider: () -> Boolean = { false },
    private val isTranslationLoadedProvider: () -> Boolean = { false },
    private val suspendTranslationEngine: (suspend (String?) -> Unit)? = null,
    private val suspendTtsEngine: (suspend (String?) -> Unit)? = null,
    private val suspendAsrEngine: (suspend (String?) -> Unit)? = null
) : MemoryGovernorGateway {
    companion object {
        const val DEFAULT_IDLE_TIMEOUT_MS = 120_000L
        const val DEFAULT_CHECK_INTERVAL_MS = 20_000L
        const val LOW_HEADROOM_THRESHOLD_MB = 300L
        const val PREEMPT_HEADROOM_THRESHOLD_MB = 450L
    }

    private val _snapshot = MutableStateFlow(MemoryGovernorSnapshot())
    override val snapshot: StateFlow<MemoryGovernorSnapshot> = _snapshot.asStateFlow()

    @Volatile
    private var lastTtsActivityAt: Long = nowProvider()

    @Volatile
    private var lastAsrActivityAt: Long = nowProvider()

    @Volatile
    private var lastTranslationActivityAt: Long = nowProvider()

    private var monitorJob: Job? = null

    override fun startMonitoring() {
        if (monitorJob?.isActive == true) return
        monitorJob = scope.launch {
            while (isActive) {
                delay(checkIntervalMs)
                evaluateAndEnforce()
            }
        }
    }

    override fun stopMonitoring() {
        monitorJob?.cancel()
        monitorJob = null
    }

    override fun markTtsActivity() {
        lastTtsActivityAt = nowProvider()
    }

    override fun markAsrActivity() {
        lastAsrActivityAt = nowProvider()
    }

    override fun markTranslationActivity() {
        lastTranslationActivityAt = nowProvider()
    }

    private suspend fun suspendOrReleaseTts(reason: String) {
        val suspendFn = suspendTtsEngine
        if (suspendFn != null) {
            runCatching { suspendFn.invoke(reason) }
        } else {
            runCatching { releaseTtsEngine() }
        }
    }

    private suspend fun suspendOrReleaseAsr(reason: String) {
        val suspendFn = suspendAsrEngine
        if (suspendFn != null) {
            runCatching { suspendFn.invoke(reason) }
        } else {
            runCatching { releaseAsrEngine() }
        }
    }

    private suspend fun suspendTranslationIfIdle(reason: String): Boolean {
        if (isTranslationLoadedProvider() && !isTranslationBusyProvider()) {
            runCatching { suspendTranslationEngine?.invoke(reason) }
            return true
        }
        return false
    }

    /**
     * Proactively prepares RAM headroom before loading or running [targetKind].
     * Suspends conflicting idle engines first, then validates memory feasibility for [requiredSpec].
     */
    suspend fun ensureHeadroomFor(
        targetKind: RuntimeEngineKind,
        requiredSpec: ModelSpec? = null
    ): Result<Unit> {
        val now = nowProvider()
        val hwBefore = runCatching { hardwareProbe.getDeviceHardwareInfo() }.getOrNull()
        val availBefore = hwBefore?.availableRamMb ?: 0L
        val tightHeadroom = availBefore in 1L..PREEMPT_HEADROOM_THRESHOLD_MB
        var cleanupReason: String? = null

        when (targetKind) {
            RuntimeEngineKind.TTS -> {
                if (isAsrLoadedProvider() && !isAsrBusyProvider()) {
                    val reason = "تم تعليق محرك التفريغ الصوتي مؤقتاً لمنح الذاكرة لمحرك النطق"
                    suspendOrReleaseAsr(reason)
                    cleanupReason = reason
                }
                if (tightHeadroom && suspendTranslationIfIdle("تم تعليق جلسة الترجمة مؤقتاً لتوسيع الذاكرة للنطق الصوتي")) {
                    cleanupReason = "تم تعليق جلسة الترجمة مؤقتاً لتوسيع الذاكرة للنطق الصوتي"
                }
            }

            RuntimeEngineKind.ASR -> {
                if (isTtsLoadedProvider() && !isTtsBusyProvider()) {
                    val reason = "تم تعليق محرك النطق مؤقتاً لتحرير الذاكرة للتفريغ الصوتي"
                    suspendOrReleaseTts(reason)
                    cleanupReason = reason
                }
                if (tightHeadroom && suspendTranslationIfIdle("تم تعليق جلسة الترجمة مؤقتاً لتوسيع الذاكرة للتفريغ الصوتي")) {
                    cleanupReason = "تم تعليق جلسة الترجمة مؤقتاً لتوسيع الذاكرة للتفريغ الصوتي"
                }
            }

            RuntimeEngineKind.TRANSLATION -> {
                if (tightHeadroom && isAsrLoadedProvider() && !isAsrBusyProvider()) {
                    val reason = "تم تعليق محرك التفريغ الصوتي لتحرير الذاكرة للترجمة"
                    suspendOrReleaseAsr(reason)
                    cleanupReason = reason
                }
                if (availBefore in 1L..LOW_HEADROOM_THRESHOLD_MB && isTtsLoadedProvider() && !isTtsBusyProvider()) {
                    val reason = "تم تعليق محرك النطق الخامل لتحرير الذاكرة للترجمة"
                    suspendOrReleaseTts(reason)
                    cleanupReason = reason
                }
            }
        }

        val hwAfter = runCatching { hardwareProbe.getDeviceHardwareInfo() }.getOrNull() ?: hwBefore
        val pssMb = runCatching { hardwareProbe.getProcessPssMb() }.getOrDefault(0f)
        _snapshot.value = MemoryGovernorSnapshot(
            processPssMb = pssMb,
            availableRamMb = hwAfter?.availableRamMb ?: 0L,
            isTtsEngineLoaded = isTtsLoadedProvider(),
            isAsrEngineLoaded = isAsrLoadedProvider(),
            isTranslationEngineLoaded = isTranslationLoadedProvider(),
            lastCleanupReason = cleanupReason ?: _snapshot.value.lastCleanupReason,
            lastCleanupAtMs = if (cleanupReason != null) now else _snapshot.value.lastCleanupAtMs
        )

        if (requiredSpec != null && hwAfter != null) {
            val report = MemoryDiagnostics.evaluateRuntimeMemoryForLoad(requiredSpec, hwAfter)
            if (!report.isSupported) {
                return Result.failure(IllegalStateException(report.detailsAr ?: report.summaryAr))
            }
        }
        return Result.success(Unit)
    }

    override suspend fun evaluateAndEnforce() {
        val now = nowProvider()
        val hw = runCatching { hardwareProbe.getDeviceHardwareInfo() }.getOrNull()
        val pssMb = runCatching { hardwareProbe.getProcessPssMb() }.getOrDefault(0f)
        val availMb = hw?.availableRamMb ?: 0L
        val lowMemoryPressure = availMb in 1L..LOW_HEADROOM_THRESHOLD_MB

        var cleanupNote: String? = _snapshot.value.lastCleanupReason
        var cleanupTime: Long = _snapshot.value.lastCleanupAtMs

        if (isTtsLoadedProvider() && !isTtsBusyProvider()) {
            val idleFor = now - lastTtsActivityAt
            val shortIdlePressure = lowMemoryPressure && idleFor >= 15_000L
            if (idleFor >= idleTimeoutMs || shortIdlePressure) {
                val reason = if (shortIdlePressure) {
                    "تم تفريغ محرك الصوت تلقائياً بسبب انخفاض الذاكرة المتاحة (${availMb} MB)"
                } else {
                    "تم تفريغ محرك الصوت تلقائياً بعد عدم النشاط لتوفير الذاكرة"
                }
                suspendOrReleaseTts(reason)
                cleanupNote = reason
                cleanupTime = now
            }
        }

        if (isAsrLoadedProvider() && !isAsrBusyProvider()) {
            val idleFor = now - lastAsrActivityAt
            val shortIdlePressure = lowMemoryPressure && idleFor >= 10_000L
            if (idleFor >= idleTimeoutMs || shortIdlePressure) {
                val reason = if (shortIdlePressure) {
                    "تم تفريغ محرك التفريغ الصوتي تلقائياً لتحرير الذاكرة"
                } else {
                    "تم تفريغ محرك التفريغ الصوتي تلقائياً بعد انتهاء المهلة"
                }
                suspendOrReleaseAsr(reason)
                cleanupNote = reason
                cleanupTime = now
            }
        }

        if (isTranslationLoadedProvider() && !isTranslationBusyProvider()) {
            val idleFor = now - lastTranslationActivityAt
            val shortIdlePressure = lowMemoryPressure && idleFor >= 10_000L
            if (idleFor >= idleTimeoutMs || shortIdlePressure) {
                val reason = "تم تعليق محرك الترجمة مؤقتاً لتقليل استهلاك الذاكرة"
                suspendTranslationIfIdle(reason)
                cleanupNote = reason
                cleanupTime = now
            }
        }

        _snapshot.value = MemoryGovernorSnapshot(
            processPssMb = pssMb,
            availableRamMb = availMb,
            isTtsEngineLoaded = isTtsLoadedProvider(),
            isAsrEngineLoaded = isAsrLoadedProvider(),
            isTranslationEngineLoaded = isTranslationLoadedProvider(),
            lastCleanupReason = cleanupNote,
            lastCleanupAtMs = cleanupTime
        )
    }

    @Suppress("DEPRECATION")
    override suspend fun onTrimMemory(level: Int) {
        val now = nowProvider()
        var reason: String? = null

        if (level >= ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN ||
            level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_MODERATE
        ) {
            val txSuspended = suspendTranslationIfIdle("تم تعليق جلسة الترجمة استجابة لضغط ذاكرة النظام")
            if (txSuspended) {
                reason = "تم تعليق جلسة الترجمة استجابة لضغط ذاكرة النظام"
            }
        }

        if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) {
            if (isAsrLoadedProvider() && !isAsrBusyProvider()) {
                val msg = "تم تعليق محرك التفريغ الصوتي بسبب ضغط ذاكرة النظام"
                suspendOrReleaseAsr(msg)
                reason = msg
            }
            if (isTtsLoadedProvider() && !isTtsBusyProvider()) {
                val msg = "تم تفريغ محرك الصوت استجابة لتنبيه انخفاض ذاكرة النظام"
                suspendOrReleaseTts(msg)
                reason = msg
            }
        }

        val hw = runCatching { hardwareProbe.getDeviceHardwareInfo() }.getOrNull()
        val pssMb = runCatching { hardwareProbe.getProcessPssMb() }.getOrDefault(0f)
        _snapshot.value = MemoryGovernorSnapshot(
            processPssMb = pssMb,
            availableRamMb = hw?.availableRamMb ?: 0L,
            isTtsEngineLoaded = isTtsLoadedProvider(),
            isAsrEngineLoaded = isAsrLoadedProvider(),
            isTranslationEngineLoaded = isTranslationLoadedProvider(),
            lastCleanupReason = reason ?: _snapshot.value.lastCleanupReason,
            lastCleanupAtMs = if (reason != null) now else _snapshot.value.lastCleanupAtMs
        )
        evaluateAndEnforce()
    }
}
