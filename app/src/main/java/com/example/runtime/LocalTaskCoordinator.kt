package com.example.runtime

import com.example.contracts.TaskControls
import com.example.contracts.TaskCoordinatorGateway
import com.example.contracts.TaskProgressReporter
import com.example.domain.LocalTaskEntry
import com.example.domain.LocalTaskPriority
import com.example.domain.LocalTaskStatus
import com.example.domain.LocalTaskType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.util.PriorityQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * Priority-aware mutex guaranteeing that at most one heavy native inference task runs at a time,
 * while scheduling waiting tasks strictly by [LocalTaskPriority] (INTERACTIVE -> HIGH -> NORMAL -> BACKGROUND)
 * rather than FIFO.
 */
internal class PriorityHeavyInferenceLock {
    private data class Waiter(
        val priorityRank: Int,
        val sequence: Long,
        val signal: CompletableDeferred<Unit>
    ) : Comparable<Waiter> {
        override fun compareTo(other: Waiter): Int {
            val rankCmp = priorityRank.compareTo(other.priorityRank)
            return if (rankCmp != 0) rankCmp else sequence.compareTo(other.sequence)
        }
    }

    private val lock = Any()
    private val seqGen = AtomicLong(0L)
    private val waiters = PriorityQueue<Waiter>()

    @Volatile
    private var held = false

    val isLocked: Boolean
        get() = held

    suspend fun acquire(priority: LocalTaskPriority) {
        var waiter: Waiter? = null
        synchronized(lock) {
            if (!held) {
                held = true
                return
            }
            val w = Waiter(
                priorityRank = priority.rank,
                sequence = seqGen.incrementAndGet(),
                signal = CompletableDeferred()
            )
            waiters.add(w)
            waiter = w
        }

        val pending = waiter!!
        try {
            pending.signal.await()
        } catch (ce: CancellationException) {
            var shouldPassToNext = false
            synchronized(lock) {
                if (!waiters.remove(pending) && pending.signal.isCompleted && !pending.signal.isCancelled) {
                    // Ownership was already transferred to us right as cancellation happened.
                    shouldPassToNext = true
                }
            }
            if (shouldPassToNext) {
                release()
            }
            throw ce
        }
    }

    fun release() {
        while (true) {
            val next: Waiter? = synchronized(lock) {
                var candidate = waiters.poll()
                while (candidate != null && !candidate.signal.isActive) {
                    candidate = waiters.poll()
                }
                if (candidate == null) {
                    held = false
                }
                candidate
            }
            if (next == null) return
            if (next.signal.complete(Unit)) {
                return
            }
        }
    }

    suspend inline fun <T> withPriorityLock(
        priority: LocalTaskPriority,
        block: () -> T
    ): T {
        acquire(priority)
        return try {
            block()
        } finally {
            release()
        }
    }
}

/**
 * Unified local task orchestrator coordinating TTS playback, file translation,
 * offline ASR audio transcription, model downloads, and benchmarks.
 *
 * Enforces priority-ordered heavy inference admission so interactive playback/actions always
 * take precedence over background work, and gives UI screens a single observable control surface.
 */
class LocalTaskCoordinator(
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
) : TaskCoordinatorGateway {
    private val _tasks = MutableStateFlow<List<LocalTaskEntry>>(emptyList())
    override val tasks: StateFlow<List<LocalTaskEntry>> = _tasks.asStateFlow()

    private val heavyInferenceLock = PriorityHeavyInferenceLock()
    private val runningJobs = ConcurrentHashMap<String, Job>()
    private val taskControls = ConcurrentHashMap<String, TaskControls>()
    private val taskBlocks = ConcurrentHashMap<String, suspend (TaskProgressReporter) -> Unit>()
    private val taskHeavyLockFlags = ConcurrentHashMap<String, Boolean>()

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
        runningJobs[id]?.cancel()
        taskBlocks[id] = block
        taskControls[id] = controls
        taskHeavyLockFlags[id] = requiresHeavyInferenceLock

        upsertEntry(
            LocalTaskEntry(
                id = id,
                type = type,
                title = title,
                subtitle = subtitle,
                progress = 0f,
                status = LocalTaskStatus.QUEUED,
                priority = priority,
                canPause = controls.onPause != null,
                canCancel = canCancel
            )
        )

        val job = scope.launch {
            val reporter = TaskProgressReporter { progress, msg ->
                updateEntry(id) {
                    if (it.status == LocalTaskStatus.CANCELLED) it
                    else it.copy(
                        progress = progress.coerceIn(0f, 1f),
                        subtitle = msg,
                        status = LocalTaskStatus.RUNNING,
                        updatedAt = System.currentTimeMillis()
                    )
                }
            }

            var lockAcquired = false
            try {
                if (requiresHeavyInferenceLock) {
                    heavyInferenceLock.acquire(priority)
                    lockAcquired = true
                }
                updateEntry(id) {
                    it.copy(
                        status = LocalTaskStatus.RUNNING,
                        errorMessage = null,
                        updatedAt = System.currentTimeMillis()
                    )
                }
                block(reporter)
                updateEntry(id) {
                    if (it.status == LocalTaskStatus.CANCELLED || it.status == LocalTaskStatus.PAUSED) {
                        it
                    } else {
                        it.copy(
                            status = LocalTaskStatus.COMPLETED,
                            progress = 1f,
                            errorMessage = null,
                            updatedAt = System.currentTimeMillis()
                        )
                    }
                }
            } catch (_: CancellationException) {
                updateEntry(id) {
                    if (it.status == LocalTaskStatus.PAUSED) it
                    else it.copy(
                        status = LocalTaskStatus.CANCELLED,
                        updatedAt = System.currentTimeMillis()
                    )
                }
            } catch (t: Throwable) {
                updateEntry(id) {
                    it.copy(
                        status = LocalTaskStatus.FAILED,
                        errorMessage = t.message ?: "فشلت العملية المحلية",
                        updatedAt = System.currentTimeMillis()
                    )
                }
            } finally {
                if (lockAcquired) {
                    heavyInferenceLock.release()
                }
                runningJobs.remove(id)
            }
        }
        runningJobs[id] = job
    }

    override fun upsertExternalTask(
        entry: LocalTaskEntry,
        controls: TaskControls?
    ) {
        if (controls != null) {
            taskControls[entry.id] = controls
        }
        upsertEntry(entry.copy(updatedAt = System.currentTimeMillis()))
    }

    override fun updateTaskStatus(
        id: String,
        status: LocalTaskStatus,
        progress: Float?,
        subtitle: String?,
        errorMessage: String?
    ) {
        updateEntry(id) { existing ->
            existing.copy(
                status = status,
                progress = progress?.coerceIn(0f, 1f) ?: existing.progress,
                subtitle = subtitle ?: existing.subtitle,
                errorMessage = errorMessage,
                updatedAt = System.currentTimeMillis()
            )
        }
    }

    override suspend fun pauseTask(id: String) {
        val ctrl = taskControls[id]
        if (ctrl?.onPause != null) {
            ctrl.onPause.invoke()
            updateEntry(id) {
                it.copy(status = LocalTaskStatus.PAUSED, updatedAt = System.currentTimeMillis())
            }
        }
    }

    /**
     * Politely pauses active pausable background/normal tasks ranked below [minPriority]
     * to free CPU/RAM headroom for interactive foreground operations.
     */
    suspend fun pauseTasksBelowPriority(minPriority: LocalTaskPriority, reason: String): Int {
        var pausedCount = 0
        val candidates = _tasks.value.filter {
            it.isActive && it.priority.rank > minPriority.rank && taskControls[it.id]?.onPause != null
        }
        for (task in candidates) {
            runCatching { taskControls[task.id]?.onPause?.invoke() }
            updateEntry(task.id) {
                it.copy(
                    status = LocalTaskStatus.PAUSED,
                    subtitle = reason,
                    updatedAt = System.currentTimeMillis()
                )
            }
            pausedCount++
        }
        return pausedCount
    }

    override suspend fun resumeTask(id: String) {
        val ctrl = taskControls[id]
        if (ctrl?.onResume != null) {
            ctrl.onResume.invoke()
            return
        }
        val current = _tasks.value.firstOrNull { it.id == id } ?: return
        val block = taskBlocks[id] ?: return
        launchManagedTask(
            id = current.id,
            type = current.type,
            title = current.title,
            subtitle = current.subtitle,
            priority = current.priority,
            requiresHeavyInferenceLock = taskHeavyLockFlags[id] ?: true,
            canCancel = current.canCancel,
            controls = ctrl ?: TaskControls(),
            block = block
        )
    }

    override suspend fun cancelTask(id: String) {
        runningJobs[id]?.cancel()
        runningJobs.remove(id)
        val ctrl = taskControls[id]
        ctrl?.onCancel?.invoke()
        updateEntry(id) {
            it.copy(status = LocalTaskStatus.CANCELLED, updatedAt = System.currentTimeMillis())
        }
    }

    override suspend fun retryTask(id: String) {
        val ctrl = taskControls[id]
        if (ctrl?.onRetry != null) {
            ctrl.onRetry.invoke()
            return
        }
        val current = _tasks.value.firstOrNull { it.id == id } ?: return
        val block = taskBlocks[id] ?: return
        launchManagedTask(
            id = current.id,
            type = current.type,
            title = current.title,
            subtitle = "إعادة المحاولة...",
            priority = current.priority,
            requiresHeavyInferenceLock = taskHeavyLockFlags[id] ?: true,
            canCancel = current.canCancel,
            controls = ctrl ?: TaskControls(),
            block = block
        )
    }

    override fun dismissTask(id: String) {
        taskControls.remove(id)
        taskBlocks.remove(id)
        taskHeavyLockFlags.remove(id)
        _tasks.update { list -> list.filterNot { it.id == id } }
    }

    override fun clearFinished() {
        val currentIdsToDrop = _tasks.value.filter { it.isTerminal }.map { it.id }.toSet()
        currentIdsToDrop.forEach { id ->
            taskControls.remove(id)
            taskBlocks.remove(id)
            taskHeavyLockFlags.remove(id)
        }
        _tasks.update { list -> list.filterNot { it.isTerminal } }
    }

    override fun hasActiveHeavyInference(): Boolean = heavyInferenceLock.isLocked

    private fun upsertEntry(entry: LocalTaskEntry) {
        _tasks.update { list ->
            val without = list.filterNot { it.id == entry.id }
            (without + entry).sortedWith(
                compareBy<LocalTaskEntry> { if (it.isActive) 0 else if (it.status == LocalTaskStatus.PAUSED) 1 else 2 }
                    .thenBy { it.priority.rank }
                    .thenByDescending { it.updatedAt }
            )
        }
    }

    private fun updateEntry(id: String, transform: (LocalTaskEntry) -> LocalTaskEntry) {
        _tasks.update { list ->
            list.map { item -> if (item.id == id) transform(item) else item }
                .sortedWith(
                    compareBy<LocalTaskEntry> { if (it.isActive) 0 else if (it.status == LocalTaskStatus.PAUSED) 1 else 2 }
                        .thenBy { it.priority.rank }
                        .thenByDescending { it.updatedAt }
                )
        }
    }
}
