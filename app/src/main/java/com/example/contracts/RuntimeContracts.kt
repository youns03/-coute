package com.example.contracts

import com.example.domain.EngineLifecycleSnapshot
import com.example.domain.LocalTaskEntry
import com.example.domain.LocalTaskPriority
import com.example.domain.LocalTaskStatus
import com.example.domain.LocalTaskType
import com.example.domain.MemoryGovernorSnapshot
import com.example.domain.ModelSpec
import com.example.domain.RuntimeEngineKind
import kotlinx.coroutines.flow.StateFlow

fun interface TaskProgressReporter {
    fun report(progress: Float, subtitle: String)
}

data class TaskControls(
    val onPause: (suspend () -> Unit)? = null,
    val onResume: (suspend () -> Unit)? = null,
    val onCancel: (suspend () -> Unit)? = null,
    val onRetry: (suspend () -> Unit)? = null
)

interface TaskCoordinatorGateway {
    val tasks: StateFlow<List<LocalTaskEntry>>

    fun launchManagedTask(
        id: String,
        type: LocalTaskType,
        title: String,
        subtitle: String = "",
        priority: LocalTaskPriority = LocalTaskPriority.NORMAL,
        requiresHeavyInferenceLock: Boolean = true,
        canCancel: Boolean = true,
        controls: TaskControls = TaskControls(),
        block: suspend (TaskProgressReporter) -> Unit
    )

    fun upsertExternalTask(
        entry: LocalTaskEntry,
        controls: TaskControls? = null
    )

    fun updateTaskStatus(
        id: String,
        status: LocalTaskStatus,
        progress: Float? = null,
        subtitle: String? = null,
        errorMessage: String? = null
    )

    suspend fun pauseTask(id: String)
    suspend fun resumeTask(id: String)
    suspend fun cancelTask(id: String)
    suspend fun retryTask(id: String)
    fun dismissTask(id: String)
    fun clearFinished()
    fun hasActiveHeavyInference(): Boolean
}

interface MemoryGovernorGateway {
    val snapshot: StateFlow<MemoryGovernorSnapshot>
    fun startMonitoring()
    fun stopMonitoring()
    fun markTtsActivity()
    fun markAsrActivity()
    fun markTranslationActivity() {}
    suspend fun evaluateAndEnforce()
    suspend fun onTrimMemory(level: Int)
}

interface ManagedEngineLifecycle {
    val engineKind: RuntimeEngineKind
    val lifecycleSnapshot: StateFlow<EngineLifecycleSnapshot>
    suspend fun suspendEngine(reason: String? = null)
    suspend fun releaseEngine()
    suspend fun recoverFromError(): Result<Unit>
}

data class UnifiedRuntimeState(
    val ttsLifecycle: EngineLifecycleSnapshot = EngineLifecycleSnapshot(RuntimeEngineKind.TTS),
    val asrLifecycle: EngineLifecycleSnapshot = EngineLifecycleSnapshot(RuntimeEngineKind.ASR),
    val translationLifecycle: EngineLifecycleSnapshot = EngineLifecycleSnapshot(RuntimeEngineKind.TRANSLATION),
    val memorySnapshot: MemoryGovernorSnapshot = MemoryGovernorSnapshot(),
    val activeTasks: List<LocalTaskEntry> = emptyList(),
    val isLowMemoryPressure: Boolean = false,
    val lastOrchestrationNote: String? = null
)

interface LocalRuntimeKernel {
    val runtimeState: StateFlow<UnifiedRuntimeState>

    suspend fun prepareExecution(
        kind: RuntimeEngineKind,
        requiredSpec: ModelSpec? = null,
        isInteractive: Boolean = true
    ): Result<Unit>

    suspend fun <T> runManagedOperation(
        kind: RuntimeEngineKind,
        taskId: String? = null,
        priority: LocalTaskPriority = LocalTaskPriority.NORMAL,
        requiredSpec: ModelSpec? = null,
        block: suspend () -> T
    ): Result<T>

    suspend fun shouldYieldBackgroundWork(callerPriority: LocalTaskPriority = LocalTaskPriority.NORMAL): Boolean
    suspend fun suspendEngine(kind: RuntimeEngineKind, reason: String? = null)
    suspend fun recoverEngine(kind: RuntimeEngineKind): Result<Unit>
    suspend fun onMemoryPressure(level: Int)
    suspend fun releaseIdleEngines()
    suspend fun shutdownAll()
}

