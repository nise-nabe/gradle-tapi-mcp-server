package com.example.gradle.mcp.connection

import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Admission and drain tracking for operations that use a Gradle lifecycle.
 *
 * Close operations are generation-scoped. Starting a close suspends admission
 * only while the old pooled connection is detached; once detach becomes
 * visible, a replacement connection may be opened in the next generation while
 * the previous generation continues draining. Physical close of a detached
 * connection is delayed until every lease that can use that connection is
 * released; independent replacement connects do not delay the old close.
 */
internal class ProjectLifecycleCoordinator {
    enum class LeaseKind {
        /** An operation using an already pooled ProjectConnection. */
        CONNECTION,

        /** Establishing and pooling a new ProjectConnection. */
        CONNECT,

        /** Short critical section that admits a build into the build registry. */
        BUILD_ADMISSION,
    }

    /** Opaque identity of one project- or runtime-generation close. */
    data class CloseTicket internal constructor(
        internal val projectKey: String?,
        internal val projectGeneration: Long?,
        internal val globalGeneration: Long?,
        internal val terminal: Boolean,
    )

    private data class ProjectState(
        var generation: Long = 0L,
        var admissionsOpen: Boolean = true,
    )

    private data class LeaseInfo(
        val projectKey: String,
        val projectGeneration: Long,
        val globalGeneration: Long,
        val kind: LeaseKind,
        val onCancel: (() -> Unit)?,
    )

    private data class PendingCloseAction(
        val kinds: Set<LeaseKind>?,
        val action: () -> Unit,
    )

    private data class PendingClose(
        val closeActions: MutableList<PendingCloseAction> = mutableListOf(),
    )

    private val lock = ReentrantLock()
    private val drained = lock.newCondition()
    private val closeMutex = Any()
    private val projectCloseMutexes = ConcurrentHashMap<String, Any>()
    private val projectStates = mutableMapOf<String, ProjectState>()
    private val activeLeases = mutableMapOf<Long, LeaseInfo>()
    private val pendingCloses = mutableMapOf<CloseTicket, PendingClose>()
    private var globalGeneration = 0L
    private var globalAdmissionsOpen = true
    private var globalTerminal = false
    private var nextLeaseId = 0L

    /** A counted operation admission. Instances are idempotently closed. */
    inner class Lease internal constructor(
        val id: Long,
        val projectKey: String,
        val projectGeneration: Long,
        val globalGeneration: Long,
        val kind: LeaseKind,
    ) : AutoCloseable {
        private val open = AtomicBoolean(true)

        override fun close() {
            if (open.compareAndSet(true, false)) {
                release(this)
            }
        }
    }

    /**
     * Serializes destructive close orchestration for one scope. Project closes
     * serialize only with closes of the same project; runtime-wide closes use
     * the runtime mutex. Normal operations never acquire either mutex, so
     * waiting for a drain here cannot block admission except through the
     * lifecycle state itself.
     */
    fun <T> withCloseLock(projectDirectory: File? = null, block: () -> T): T {
        if (projectDirectory == null) {
            return synchronized(closeMutex, block)
        }
        val key = ProjectDirectoryResolver.canonicalKey(projectDirectory)
        val mutex = projectCloseMutexes.getOrPut(key) { Any() }
        return synchronized(mutex, block)
    }

    /**
     * Wait until project/runtime admission either reopens or becomes terminal.
     * Build workers use this to distinguish an abandoned session release from
     * a real connection close without treating a brief admission fence as a
     * connection failure.
     */
    fun awaitAdmissionsOpen(projectDirectory: File): Boolean {
        val key = ProjectDirectoryResolver.canonicalKey(projectDirectory)
        return lock.withLock {
            while (!globalTerminal &&
                (!globalAdmissionsOpen || projectStates[key]?.admissionsOpen == false)
            ) {
                drained.await()
            }
            !globalTerminal
        }
    }

    /**
     * Try to admit an operation for [projectDirectory]. Returns null while the
     * project/runtime close critical section is in progress or after terminal
     * shutdown. The callback is invoked by close handling outside the
     * coordinator mutex and applies only to the lease's generation.
     */
    fun tryAcquire(
        projectDirectory: File,
        kind: LeaseKind,
        onCancel: (() -> Unit)? = null,
    ): Lease? {
        val key = ProjectDirectoryResolver.canonicalKey(projectDirectory)
        return lock.withLock {
            if (globalTerminal || !globalAdmissionsOpen) {
                return@withLock null
            }
            val projectState = projectStates.getOrPut(key) { ProjectState() }
            if (!projectState.admissionsOpen) {
                return@withLock null
            }
            val id = ++nextLeaseId
            activeLeases[id] = LeaseInfo(
                projectKey = key,
                projectGeneration = projectState.generation,
                globalGeneration = globalGeneration,
                kind = kind,
                onCancel = onCancel,
            )
            Lease(
                id = id,
                projectKey = key,
                projectGeneration = projectState.generation,
                globalGeneration = globalGeneration,
                kind = kind,
            )
        }
    }

    /** Whether [lease] belongs to a project or runtime generation that has since closed. */
    fun isStale(lease: Lease): Boolean =
        lock.withLock {
            if (lease.globalGeneration != globalGeneration) {
                return@withLock true
            }
            val currentProjectGeneration = projectStates[lease.projectKey]?.generation
                ?: return@withLock true
            currentProjectGeneration != lease.projectGeneration
        }

    /**
     * Starts a generation close and suspends admission for that scope. Null
     * [projectDirectory] means every project. The returned ticket identifies the
     * generation that must drain; admissions resumed after detach belong to a
     * newer generation and are not cancelled or awaited by this ticket.
     */
    fun beginClose(projectDirectory: File? = null, terminal: Boolean = false): CloseTicket? =
        lock.withLock {
            if (globalTerminal) {
                return@withLock null
            }
            if (terminal) {
                val ticket = CloseTicket(
                    projectKey = null,
                    projectGeneration = null,
                    globalGeneration = globalGeneration,
                    terminal = true,
                )
                globalTerminal = true
                globalAdmissionsOpen = false
                globalGeneration += 1
                return@withLock ticket
            }
            if (projectDirectory == null) {
                if (!globalAdmissionsOpen) {
                    return@withLock null
                }
                val ticket = CloseTicket(
                    projectKey = null,
                    projectGeneration = null,
                    globalGeneration = globalGeneration,
                    terminal = false,
                )
                globalAdmissionsOpen = false
                globalGeneration += 1
                return@withLock ticket
            }

            if (!globalAdmissionsOpen) {
                return@withLock null
            }
            val key = ProjectDirectoryResolver.canonicalKey(projectDirectory)
            val state = projectStates.getOrPut(key) { ProjectState() }
            if (!state.admissionsOpen) {
                return@withLock null
            }
            val ticket = CloseTicket(
                projectKey = key,
                projectGeneration = state.generation,
                globalGeneration = null,
                terminal = false,
            )
            state.admissionsOpen = false
            state.generation += 1
            ticket
        }

    /**
     * Reopen admission after the old connection generation has been detached.
     * Replacement generations can then connect while the old generation drains.
     */
    fun resumeAdmissions(ticket: CloseTicket) {
        lock.withLock {
            if (ticket.projectKey == null) {
                if (!ticket.terminal) {
                    globalAdmissionsOpen = true
                }
            } else {
                projectStates[ticket.projectKey]?.admissionsOpen = true
            }
            drained.signalAll()
        }
    }

    /**
     * Abandon a close before admissions resume when no physical connection will
     * close (for example because another session retained the connection).
     * The generation increment is rolled back because no lease can have entered
     * the new generation while admissions were suspended.
     */
    fun abandonClose(ticket: CloseTicket) {
        lock.withLock {
            if (ticket.projectKey == null) {
                if (!ticket.terminal && !globalAdmissionsOpen) {
                    globalGeneration -= 1
                    globalAdmissionsOpen = true
                }
            } else {
                projectStates[ticket.projectKey]?.let { state ->
                    if (!state.admissionsOpen && state.generation == ticket.projectGeneration?.plus(1)) {
                        state.generation -= 1
                        state.admissionsOpen = true
                    }
                }
            }
            drained.signalAll()
        }
    }

    /** Invoke cancellation callbacks for active leases in the ticket's generation. */
    fun cancelActive(ticket: CloseTicket, kinds: Set<LeaseKind>? = null) {
        val callbacks = lock.withLock {
            activeLeases.values
                .filter { matches(ticket, it) && (kinds == null || it.kind in kinds) }
                .mapNotNull { it.onCancel }
        }
        callbacks.forEach { callback ->
            runCatching { callback() }
        }
    }

    /** Wait until matching leases in the ticket's generation drain. */
    fun awaitDrained(
        ticket: CloseTicket,
        kinds: Set<LeaseKind>? = null,
        timeoutMs: Long = 0L,
    ): Boolean =
        lock.withLock {
            if (timeoutMs <= 0L) {
                while (activeCountLocked(ticket, kinds) > 0) {
                    drained.await()
                }
                return@withLock true
            }
            val deadline = System.nanoTime() + timeoutMs * 1_000_000L
            var remaining = timeoutMs
            while (activeCountLocked(ticket, kinds) > 0) {
                if (remaining <= 0L) {
                    return@withLock false
                }
                drained.await(remaining, TimeUnit.MILLISECONDS)
                remaining = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime())
            }
            true
        }

    /**
     * Runs [closeAction] once every lease in the ticket's generation and
     * [kinds] has drained (null means every lease kind). Returns true when it
     * ran synchronously. When it returns false, the thread releasing the final
     * matching lease runs the action later.
     */
    fun closeWhenDrained(
        ticket: CloseTicket,
        kinds: Set<LeaseKind>? = null,
        closeAction: () -> Unit,
    ): Boolean {
        val runNow = lock.withLock {
            if (activeCountLocked(ticket, kinds) == 0) {
                true
            } else {
                pendingCloses.getOrPut(ticket) { PendingClose() }.closeActions += PendingCloseAction(kinds, closeAction)
                false
            }
        }
        if (runNow) {
            runCloseAction(closeAction)
            cleanupAfterClose(ticket)
        }
        return runNow
    }

    /** Whether any lease in the ticket's generation is still active. */
    fun hasActiveLeases(ticket: CloseTicket, kinds: Set<LeaseKind>? = null): Boolean =
        lock.withLock { activeCountLocked(ticket, kinds) > 0 }

    private fun release(lease: Lease) {
        val completions = mutableListOf<() -> Unit>()
        lock.withLock {
            activeLeases.remove(lease.id)

            val pending = pendingCloses.entries.iterator()
            while (pending.hasNext()) {
                val entry = pending.next()
                val ready = entry.value.closeActions.filter { action ->
                    activeCountLocked(entry.key, action.kinds) == 0
                }
                if (ready.isNotEmpty()) {
                    entry.value.closeActions.removeAll(ready)
                    completions += {
                        ready.forEach { runCloseAction(it.action) }
                        cleanupAfterClose(entry.key)
                    }
                    if (entry.value.closeActions.isEmpty()) {
                        pending.remove()
                    }
                }
            }
            cleanupProjectStatesLocked()
            drained.signalAll()
        }
        completions.forEach { it() }
    }

    private fun matches(ticket: CloseTicket, lease: LeaseInfo): Boolean =
        if (ticket.projectKey != null) {
            lease.projectKey == ticket.projectKey && lease.projectGeneration == ticket.projectGeneration
        } else {
            lease.globalGeneration == ticket.globalGeneration
        }

    private fun activeCountLocked(ticket: CloseTicket, kinds: Set<LeaseKind>?): Int =
        activeLeases.values.count { lease ->
            matches(ticket, lease) && (kinds == null || lease.kind in kinds)
        }

    private fun runCloseAction(closeAction: () -> Unit) {
        runCatching(closeAction).onFailure { error ->
            System.err.println("Failed to close detached Gradle connection: ${error.message}")
        }
    }

    private fun cleanupAfterClose(ticket: CloseTicket) {
        lock.withLock {
            cleanupProjectStatesLocked()
            drained.signalAll()
        }
    }

    private fun cleanupProjectStatesLocked() {
        val keys = projectStates.keys.toList()
        keys.forEach { key ->
            val hasActive = activeLeases.values.any { it.projectKey == key }
            val hasPendingProjectClose = pendingCloses.keys.any { it.projectKey == key }
            val state = projectStates[key] ?: return@forEach
            if (!hasActive && !hasPendingProjectClose && state.admissionsOpen) {
                projectStates.remove(key)
            }
        }
    }
}
