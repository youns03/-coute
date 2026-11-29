package com.example.runtime

import com.example.contracts.DeviceHardwareProbe
import com.example.contracts.LocalRuntimeKernel
import com.example.contracts.ManagedEngineLifecycle
import com.example.contracts.UnifiedRuntimeState
import com.example.domain.EngineLifecyclePhase
import com.example.domain.EngineLifecycleSnapshot
import com.example.domain.LocalTaskEntry
import com.example.domain.LocalTaskPriority
import com.example.domain.LocalTaskStatus
import com.example.domain.MemoryGovernorSnapshot
import com.example.domain.ModelSpec
import com.example.domain.RuntimeEngineKind
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Central operational runtime kernel for Écoute.
 *
 * Replaces passive wiring with active execution governance:
 * - Unifies lifecycle visibility across TTS, ASR, and Translation engines.
 * - Coordinates RAM headroom and preemption before heavy operations start.
 * - Yields background batch jobs cleanly when interactive playback/reading needs device memory.
 * - Mediates recovery from SUSPENDED or ERROR engine states and system memory trim events.
 */
class UnifiedLocalRuntime(
    private val taskCoordinator: LocalTaskCoordinator,
    private val memoryGovernor: RuntimeMemoryGovernor,
    private val ttsLifecycle: ManagedEngineLifecycle,
    private val asrLifecycle: ManagedEngineLifecycle,
    private val translationLifecycle: ManagedEngineLifecycle,
    private val hardwareProbe: DeviceHardwareProbe,
    private val isTtsBusyProvider: () -> Boolean,
    private val isAsrBusyProvider: () -> Boolean,
    private val isTranslationBusyProvider: () -> Boolean = { false },
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
) : LocalRuntimeKernel {

    private val admissionMutex = Mutex()
    private val _orchestrationNote = MutableStateFlow<String?>(null)

    override val runtimeState: StateFlow<UnifiedRuntimeState> = combine(
        ttsLifecycle.lifecycleSnapshot,
        asrLifecycle.lifecycleSnapshot,
        translationLifecycle.lifecycleSnapshot,
        memoryGovernor.snapshot,
        taskCoordinator.tasks,
        _orchestrationNote
    ) { values ->
        val ttsSnap = values[0] as EngineLifecycleSnapshot
        val asrSnap = values[1] as EngineLifecycleSnapshot
        val txSnap = values[2] as EngineLifecycleSnapshot
        val memSnap = values[3] as MemoryGovernorSnapshot
        @Suppress("UNCHECKED_CAST")
        val tasks = values[4] as List<LocalTaskEntry>
        val note = values[5] as String?
        val lowMem = memSnap.availableRamMb in 1L..RuntimeMemoryGovernor.LOW_HEADROOM_THRESHOLD_MB
        UnifiedRuntimeState(
            ttsLifecycle = ttsSnap,
            asrLifecycle = asrSnap,
            translationLifecycle = txSnap,
            memorySnapshot = memSnap,
            activeTasks = tasks.filter { it.isActive || it.status == LocalTaskStatus.PAUSED },
            isLowMemoryPressure = lowMem,
            lastOrchestrationNote = note ?: memSnap.lastCleanupReason
        )
    }.stateIn(
        scope = scope,
        started = SharingStarted.Eagerly,
        initialValue = UnifiedRuntimeState(
            ttsLifecycle = ttsLifecycle.lifecycleSnapshot.value,
            asrLifecycle = asrLifecycle.lifecycleSnapshot.value,
            translationLifecycle = translationLifecycle.lifecycleSnapshot.value,
            memorySnapshot = memoryGovernor.snapshot.value
        )
    )

    override suspend fun prepareExecution(
        kind: RuntimeEngineKind,
        requiredSpec: ModelSpec?,
        isInteractive: Boolean
    ): Result<Unit> = admissionMutex.withLock {
        when (kind) {
            RuntimeEngineKind.TTS -> memoryGovernor.markTtsActivity()
            RuntimeEngineKind.ASR -> memoryGovernor.markAsrActivity()
            RuntimeEngineKind.TRANSLATION -> memoryGovernor.markTranslationActivity()
        }

        val hw = runCatching { hardwareProbe.getDeviceHardwareInfo() }.getOrNull()
        val availMb = hw?.availableRamMb ?: 0L
        val underPressure = availMb in 1L..RuntimeMemoryGovernor.PREEMPT_HEADROOM_THRESHOLD_MB

        // When an interactive operation starts under tight RAM, pause lower-priority background tasks politely
        if (isInteractive && underPressure) {
            val paused = taskCoordinator.pauseTasksBelowPriority(
                minPriority = LocalTaskPriority.HIGH,
                reason = "متوقف مؤقتاً لمنح الذاكرة للعملية التفاعلية"
            )
            if (paused > 0) {
                _orchestrationNote.value = "تم إيقاف المهام الخلفية مؤقتاً لصالح التشغيل التفاعلي"
            }
        }

        val headroom = memoryGovernor.ensureHeadroomFor(kind, requiredSpec)
        if (headroom.isFailure) {
            _orchestrationNote.value = headroom.exceptionOrNull()?.message
            return@withLock headroom
        }

        // If target engine previously suspended due to memory pressure, recover transparently when needed
        val targetLifecycle = lifecycleFor(kind)
        if (targetLifecycle.lifecycleSnapshot.value.phase == EngineLifecyclePhase.ERROR) {
            val recovered = targetLifecycle.recoverFromError()
            if (recovered.isFailure) {
                _orchestrationNote.value = recovered.exceptionOrNull()?.message
                return@withLock recovered
            }
        }

        Result.success(Unit)
    }

    override suspend fun <T> runManagedOperation(
        kind: RuntimeEngineKind,
        taskId: String?,
        priority: LocalTaskPriority,
        requiredSpec: ModelSpec?,
        block: suspend () -> T
    ): Result<T> {
        val isInteractive = priority.rank <= LocalTaskPriority.HIGH.rank
        val prep = prepareExecution(kind, requiredSpec, isInteractive)
        if (prep.isFailure) {
            return Result.failure(prep.exceptionOrNull()!!)
        }
        return runCatching {
            block()
        }.onFailure { err ->
            _orchestrationNote.value = err.message
        }
    }

    override suspend fun shouldYieldBackgroundWork(callerPriority: LocalTaskPriority): Boolean {
        if (callerPriority.rank < LocalTaskPriority.NORMAL.rank) return false
        val hw = runCatching { hardwareProbe.getDeviceHardwareInfo() }.getOrNull() ?: return false
        val avail = hw.availableRamMb
        if (avail <= 0L) return false

        val interactiveBusy = isTtsBusyProvider() || isAsrBusyProvider() ||
            ttsLifecycle.lifecycleSnapshot.value.phase == EngineLifecyclePhase.LOADING ||
            ttsLifecycle.lifecycleSnapshot.value.phase == EngineLifecyclePhase.RUNNING ||
            asrLifecycle.lifecycleSnapshot.value.phase == EngineLifecyclePhase.LOADING ||
            asrLifecycle.lifecycleSnapshot.value.phase == EngineLifecyclePhase.RUNNING

        return (interactiveBusy && avail <= RuntimeMemoryGovernor.PREEMPT_HEADROOM_THRESHOLD_MB) ||
            avail <= 180L
    }

    override suspend fun suspendEngine(kind: RuntimeEngineKind, reason: String?) {
        lifecycleFor(kind).suspendEngine(reason)
        if (!reason.isNullOrBlank()) {
            _orchestrationNote.value = reason
        }
        memoryGovernor.evaluateAndEnforce()
    }

    override suspend fun recoverEngine(kind: RuntimeEngineKind): Result<Unit> {
        val headroom = memoryGovernor.ensureHeadroomFor(kind, null)
        if (headroom.isFailure) return headroom
        return lifecycleFor(kind).recoverFromError()
    }

    override suspend fun onMemoryPressure(level: Int) {
        val hw = runCatching { hardwareProbe.getDeviceHardwareInfo() }.getOrNull()
        val avail = hw?.availableRamMb ?: 0L
        if (avail in 1L..RuntimeMemoryGovernor.LOW_HEADROOM_THRESHOLD_MB ||
            level >= android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL
        ) {
            taskCoordinator.pauseTasksBelowPriority(
                minPriority = LocalTaskPriority.HIGH,
                reason = "توقف مؤقت استجابة لانخفاض ذاكرة الجهاز"
            )
        }
        memoryGovernor.onTrimMemory(level)
    }

    override suspend fun releaseIdleEngines() {
        if (!isTtsBusyProvider() &&
            ttsLifecycle.lifecycleSnapshot.value.phase !in setOf(EngineLifecyclePhase.UNLOADED, EngineLifecyclePhase.RELEASING)
        ) {
            ttsLifecycle.releaseEngine()
        }
        if (!isAsrBusyProvider() &&
            asrLifecycle.lifecycleSnapshot.value.phase !in setOf(EngineLifecyclePhase.UNLOADED, EngineLifecyclePhase.RELEASING)
        ) {
            asrLifecycle.releaseEngine()
        }
        if (!isTranslationBusyProvider() &&
            translationLifecycle.lifecycleSnapshot.value.phase == EngineLifecyclePhase.READY
        ) {
            translationLifecycle.suspendEngine("تم تفريغ جلسات الترجمة يدوياً لتوفير الذاكرة")
        }
        memoryGovernor.evaluateAndEnforce()
    }

    override suspend fun shutdownAll() {
        ttsLifecycle.releaseEngine()
        asrLifecycle.releaseEngine()
        translationLifecycle.releaseEngine()
        memoryGovernor.evaluateAndEnforce()
    }

    private fun lifecycleFor(kind: RuntimeEngineKind): ManagedEngineLifecycle = when (kind) {
        RuntimeEngineKind.TTS -> ttsLifecycle
        RuntimeEngineKind.ASR -> asrLifecycle
        RuntimeEngineKind.TRANSLATION -> translationLifecycle
    }
}
