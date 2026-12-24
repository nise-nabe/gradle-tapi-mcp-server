package com.example.gradle.mcp.build

import com.example.gradle.mcp.build.persistence.BuildRecordStore
import com.example.gradle.mcp.cache.CompletedBuildSnapshot
import com.example.gradle.mcp.connection.GradleConnectionManager
import com.example.gradle.mcp.connection.ProjectDirectoryScope
import com.example.gradle.mcp.connection.ProjectLifecycleCoordinator
import com.example.gradle.mcp.connection.ProjectLifecycleLock
import com.example.gradle.mcp.model.OutputLimitOptions
import com.example.gradle.mcp.protocol.McpErrorCode
import com.example.gradle.mcp.protocol.McpException
import com.example.gradle.mcp.protocol.McpBuildNotifier
import com.example.gradle.mcp.protocol.ProgressResponseOptions
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.job
import kotlinx.coroutines.withContext
import java.io.File
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CountDownLatch
import kotlin.coroutines.coroutineContext
import java.util.concurrent.ExecutorService
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit

/**
 * Facade over build execution: admission (start/cancel), read models
 * ([BuildStatusQuery]), and the execution engine ([BuildRunner]) share state
 * through [BuildRegistry].
 *
 * Locking contract:
 * - Per-project mutations run under [ProjectLifecycleLock.withProjectLock].
 * - Build admission and registry mutation share a lifecycle admission lease;
 *   lifecycle close drains that short critical section before scanning builds.
 * - Executor shutdown is coordinated under [ProjectLifecycleLock.global] and
 *   must not take per-project locks inside (see [BuildRunner.QueueDrain]).
 */
class BuildExecutionManager(
    private val connectionManager: GradleConnectionManager,
    private val buildRecordStore: BuildRecordStore = BuildRecordStore(),
) {
    private val registry = BuildRegistry()
    private val runner = BuildRunner(connectionManager, registry, buildRecordStore)
    private val statusQuery = BuildStatusQuery(registry, buildRecordStore, connectionManager)

    fun startBackground(
        request: BuildRunRequest,
        notifier: McpBuildNotifier?,
        queueIfBusy: Boolean = false,
    ): Map<String, Any?> {
        val projectDirectory = request.projectDirectory

        return ProjectLifecycleLock.withProjectLock(projectDirectory) {
            // The connection admission and registry mutation share one
            // lifecycle lease. A lifecycle close either waits for this short
            // admission to finish or rejects it before a build can escape
            // cancellation tracking.
            connectionManager.withBuildAdmission(projectDirectory) {
                if (!registry.hasRunningBuild(projectDirectory) && !registry.hasQueuedBuild(projectDirectory)) {
                    val start = newBuildStart(request, notifier, queued = false)
                    startImmediately(start, request, projectDirectory)
                } else if (!queueIfBusy) {
                    throw buildAlreadyRunningForProjectException(projectDirectory)
                } else if (registry.projectQueue.count(projectDirectory) >= MAX_QUEUED_PER_PROJECT) {
                    throw buildQueueFullException(projectDirectory)
                } else {
                    val start = newBuildStart(request, notifier, queued = true)
                    enqueueBackground(start, request, projectDirectory)
                }
            }
        }
    }

    suspend fun runForeground(
        request: BuildRunRequest,
        notifier: McpBuildNotifier?,
        foregroundDetachTimeoutMs: Long = DEFAULT_FOREGROUND_DETACH_TIMEOUT_MS,
    ): Map<String, Any?> {
        val start = newBuildStart(request, notifier)
        val buildId = registerBuildStart(start)
        val completion = CountDownLatch(1)

        submitBuild(buildId, request.projectDirectory) {
            try {
                runner.runBuild(start.record, request, start.notifier)
            } finally {
                completion.countDown()
            }
        }

        // A client notifications/cancelled cancels this coroutine, but the
        // NonCancellable wait below cannot observe it. Fire the build's
        // cancellation token from the job handler instead, as gradle_connect
        // does, so the Gradle build stops rather than running on detached.
        val cancellationHandle = coroutineContext.job.invokeOnCompletion { cause ->
            if (cause is CancellationException) {
                start.record.requestCancellation()
            }
        }

        return try {
            withContext(NonCancellable) {
                try {
                    val completedInTime = awaitBuildCompletion(completion, foregroundDetachTimeoutMs)
                    if (completedInTime) {
                        BuildStatusAssembler.assemble(
                            view = BuildStatusView.fromRecord(start.record),
                            outputLimit = request.outputLimit,
                            progressOptions = request.progressOptions,
                            style = BuildStatusResponseStyle.FOREGROUND,
                        )
                    } else {
                        detachedForegroundResponse(start.record, request)
                    }
                } catch (_: InterruptedException) {
                    Thread.interrupted()
                    detachedForegroundResponse(start.record, request)
                } finally {
                    registry.pruneCompletedBuilds()
                }
            }
        } finally {
            cancellationHandle.dispose()
        }
    }

    private fun awaitBuildCompletion(completion: CountDownLatch, timeoutMs: Long): Boolean {
        if (timeoutMs <= 0L) {
            return completion.await(0L, TimeUnit.MILLISECONDS)
        }
        return completion.await(timeoutMs, TimeUnit.MILLISECONDS)
    }

    fun cancelBuild(
        buildId: String,
        projectDirectoryHint: File? = null,
        scope: ProjectDirectoryScope? = null,
    ): Map<String, Any?> {
        val record = registry.records[buildId]
            ?: throw McpException(McpErrorCode.INVALID_ARGUMENT, "Build not found: $buildId")
        requireMatchingProject(buildId, record, projectDirectoryHint)
        requireWithinProjectScope(buildId, record, scope)
        val projectDirectory = record.projectDirectory?.let(::File)
        if (projectDirectory != null) {
            ProjectLifecycleLock.withProjectLock(projectDirectory) {
                return cancelBuildUnderLock(buildId, record, projectDirectory)
            }
        }
        return cancelBuildWithoutProjectLock(buildId, record)
    }

    private fun cancelBuildUnderLock(
        buildId: String,
        record: BuildRecord,
        projectDirectory: File,
    ): Map<String, Any?> {
        val status = record.progressTracker.snapshot().status
        return when (status) {
            BuildProgressTracker.STATUS_QUEUED -> {
                registry.projectQueue.remove(projectDirectory, buildId)
                if (!runner.finalizeQueuedBuild(record, BuildRunner.BuildTerminalOutcome.Cancelled("Build cancelled"))) {
                    record.requestCancellation()
                    return cancellationRequestedResponse(buildId)
                }
                val response = queuedCancelledResponse(buildId, record)
                runner.drainProjectQueue(projectDirectory)
                response
            }
            BuildProgressTracker.STATUS_RUNNING -> {
                record.requestCancellation()
                cancellationRequestedResponse(buildId)
            }
            else -> alreadyFinishedCancelResponse(buildId, record, status)
        }
    }

    private fun cancelBuildWithoutProjectLock(buildId: String, record: BuildRecord): Map<String, Any?> {
        val status = record.progressTracker.snapshot().status
        return when (status) {
            BuildProgressTracker.STATUS_QUEUED ->
                throw McpException(McpErrorCode.INTERNAL_ERROR, "Build $buildId missing projectDirectory")
            BuildProgressTracker.STATUS_RUNNING -> {
                record.requestCancellation()
                cancellationRequestedResponse(buildId)
            }
            else -> alreadyFinishedCancelResponse(buildId, record, status)
        }
    }

    fun status(
        buildId: String,
        outputLimit: OutputLimitOptions,
        progressOptions: ProgressResponseOptions,
        projectDirectoryHint: File? = null,
        waitOptions: BuildStatusWaitOptions = BuildStatusWaitOptions(),
        scope: ProjectDirectoryScope? = null,
    ): Map<String, Any?> =
        statusQuery.status(buildId, outputLimit, progressOptions, projectDirectoryHint, waitOptions, scope)

    fun listBuilds(
        projectDirectoryHint: File?,
        limit: Int,
        scope: ProjectDirectoryScope? = null,
    ): Map<String, Any?> =
        statusQuery.listBuilds(projectDirectoryHint, limit, scope)

    internal fun activeBuildSnapshot(projectDirectory: File): ActiveBuildSnapshot? =
        registry.activeBuildSnapshot(projectDirectory)

    fun hasActiveBuild(projectDirectory: File? = null): Boolean =
        registry.hasActiveBuild(projectDirectory)

    fun hasRunningBuild(projectDirectory: File? = null): Boolean =
        registry.hasRunningBuild(projectDirectory)

    fun hasQueuedBuild(projectDirectory: File? = null): Boolean =
        registry.hasQueuedBuild(projectDirectory)

    /**
     * Cancellation-only first half of disconnect handling. Lifecycle close
     * orchestration must already have rejected new build admissions and drained
     * in-flight admission critical sections (or serialized them with the
     * project lock) before this scan runs. This method must not wait for workers.
     */
    fun prepareDisconnect(projectDirectory: File? = null) {
        registry.records.values
            .filter { it.matchesProject(projectDirectory) }
            .forEach { it.suppressCompletionSnapshot = true }
        markDisconnectBuilds("Gradle connection closed", projectDirectory)
        registry.clearLastCompletedBuilds(projectDirectory)
        runner.retireBuildExecutorIfNeeded()
    }

    /**
     * Potentially blocking second half of disconnect handling. Call after the
     * lifecycle lock used for [prepareDisconnect] has been released.
     */
    fun completeDisconnect(projectDirectory: File? = null) {
        // Waiting for build workers while holding the project lock can
        // deadlock: finalization re-enters that lock to drain the queue.
        runner.awaitRetiredBuildExecutors()
        // Retiring the shared executor requires every running build to be
        // cancellation-requested, so a healthy build on another project can
        // skip it entirely. The disconnected project's own cancelled worker
        // must still finish before its connection is closed.
        runner.awaitProjectBuildWorkers(projectDirectory)
    }

    private fun markDisconnectBuilds(reason: String, projectDirectory: File?) {
        runner.markQueuedBuildsCancelled(reason, projectDirectory)
        runner.markRunningBuildsCancelled(projectDirectory)
    }

    fun resetBuildState(reason: String, projectDirectory: File? = null) {
        ProjectLifecycleLock.withLifecycleLock(projectDirectory) {
            markDisconnectBuilds(reason, projectDirectory)
            runner.retireBuildExecutorIfNeeded()
        }
        // Waiting for build workers while holding the project lock can
        // deadlock: finalization re-enters that lock to drain the queue.
        runner.awaitRetiredBuildExecutors()
    }

    /**
     * Promote queued builds after lifecycle reset or disconnect.
     * Call only after releasing any per-project lifecycle lock held by the caller.
     */
    fun wakeQueuedBuilds(projectDirectory: File? = null) {
        if (projectDirectory != null) {
            runner.drainProjectQueue(projectDirectory)
        }
        runner.drainAllProjectQueues()
    }

    fun onDisconnect(projectDirectory: File? = null) {
        ProjectLifecycleLock.withLifecycleLock(projectDirectory) {
            prepareDisconnect(projectDirectory)
        }
        completeDisconnect(projectDirectory)
    }

    /**
     * Shut down build execution after closing terminal lifecycle admission.
     * Connection close orchestration invokes [shutdownBuildsAfterLifecycleDrain]
     * directly when it already owns the terminal close critical section.
     */
    internal fun shutdown() {
        val coordinator = connectionManager.lifecycleCoordinator
        coordinator.withCloseLock {
            val ticket = coordinator.beginClose(null, terminal = true)
            if (ticket != null) {
                coordinator.cancelActive(ticket)
                coordinator.awaitDrained(
                    ticket,
                    kinds = setOf(ProjectLifecycleCoordinator.LeaseKind.BUILD_ADMISSION),
                )
            }
            shutdownBuildsAfterLifecycleDrain()
        }
    }

    /**
     * Cancellation and executor shutdown once lifecycle admission has already
     * been closed by the caller. Keeping this separate lets connection close
     * orchestration use one admission fence for builds and connections.
     */
    internal fun shutdownBuildsAfterLifecycleDrain() {
        val executorToAwait = synchronized(ProjectLifecycleLock.global()) {
            runner.markQueuedBuildsCancelled("Server shutting down")
            runner.markRunningBuildsCancelled()
            runner.beginExecutorShutdown()
        }
        runner.awaitExecutorTermination(executorToAwait)
    }

    internal fun lastCompletedBuildSnapshot(projectDirectory: File): CompletedBuildSnapshot? =
        registry.lastCompletedBuildSnapshot(projectDirectory)

    private fun newBuildStart(
        request: BuildRunRequest,
        notifier: McpBuildNotifier?,
        queued: Boolean = false,
    ): BuildStart {
        val streams = CapturingStreams()
        val progressNotifier = BuildProgressNotifier(notifier)
        lateinit var tracker: BuildProgressTracker
        tracker = BuildProgressTracker(
            trackDownloads = request.progressOptions.includeDownloads,
            onUpdate = { progressNotifier.notifyIfNeeded(tracker) },
            initialStatus = if (queued) {
                BuildProgressTracker.STATUS_QUEUED
            } else {
                BuildProgressTracker.STATUS_RUNNING
            },
        )
        val record = BuildRecord(
            id = UUID.randomUUID().toString(),
            kind = request.kind,
            tasks = request.tasks,
            selection = request.selection,
            startedAt = Instant.now(),
            progressTracker = tracker,
            streams = streams,
            projectDirectory = request.projectDirectory.absolutePath,
        ).also { seeded ->
            seeded.taskPathInferred = request.taskPathInferred
        }
        return BuildStart(record, progressNotifier)
    }

    private data class BuildStart(
        val record: BuildRecord,
        val notifier: BuildProgressNotifier,
    )

    private fun startImmediately(
        start: BuildStart,
        request: BuildRunRequest,
        projectDirectory: File,
    ): Map<String, Any?> {
        val buildId = registerImmediateBuildStart(start, projectDirectory)
        submitBuild(buildId, projectDirectory) {
            runner.runBuild(start.record, request, start.notifier)
        }
        return runningBackgroundResponse(start.record.id, request)
    }

    private fun enqueueBackground(
        start: BuildStart,
        request: BuildRunRequest,
        projectDirectory: File,
    ): Map<String, Any?> {
        check(start.record.progressTracker.snapshot().status == BuildProgressTracker.STATUS_QUEUED) {
            "Queued build ${start.record.id} must start in queued status"
        }
        registry.records[start.record.id] = start.record
        registry.projectQueue.enqueue(
            projectDirectory,
            ProjectBuildQueue.QueuedBuild(
                record = start.record,
                request = request,
                work = { runner.runBuild(start.record, request, start.notifier) },
            ),
        )
        registry.pruneCompletedBuilds()
        // Caller holds the project lifecycle lock, so queue field reads are safe here.
        return queuedBackgroundResponse(
            buildId = start.record.id,
            request = request,
            queuePosition = registry.projectQueue.position(projectDirectory, start.record.id),
            queuedBehindBuildId = registry.projectQueue.behindBuildId(
                projectDirectory,
                start.record.id,
                registry.runningBuildId(projectDirectory),
            ),
        )
    }

    /**
     * Shared submit path for foreground and immediate background starts.
     * A saturated global pool drops the just-registered record and reports the
     * same BUILD_ALREADY_RUNNING error from both call sites.
     */
    private fun submitBuild(buildId: String, projectDirectory: File, work: () -> Unit) {
        try {
            runner.execute(work)
        } catch (_: RejectedExecutionException) {
            // registry.records is a ConcurrentHashMap, so dropping the
            // just-registered record needs no project lock — keeping the
            // rejection path free of lifecycle locks avoids waiting on the
            // global monitor while a project lock is held.
            registry.records.remove(buildId)
            throw maxConcurrentBuildsException()
        }
    }

    private fun registerImmediateBuildStart(start: BuildStart, projectDirectory: File): String {
        return ProjectLifecycleLock.withProjectLock(projectDirectory) {
            connectionManager.withBuildAdmission(projectDirectory) {
                if (registry.hasActiveBuild(projectDirectory)) {
                    throw buildAlreadyRunningForProjectException(projectDirectory)
                }
                registry.records[start.record.id] = start.record
                registry.pruneCompletedBuilds()
                start.record.id
            }
        }
    }

    private fun registerBuildStart(start: BuildStart): String {
        val projectDirectory = start.record.projectDirectory?.let { File(it) }
            ?: error("Build record missing projectDirectory")
        return registerImmediateBuildStart(start, projectDirectory)
    }


    private fun buildAlreadyRunningForProjectException(projectDirectory: File): McpException =
        McpException(
            McpErrorCode.BUILD_ALREADY_RUNNING,
            "A Gradle build is already active for ${projectDirectory.path}. " +
                "Poll gradle_get_build_status with the active buildId, call gradle_cancel_build to stop it, " +
                "wait for it to finish, or retry with background=true to enqueue.",
            errorDetails = registry.activeBuildSnapshot(projectDirectory)?.toErrorFields().orEmpty(),
        )

    private fun buildQueueFullException(projectDirectory: File): McpException =
        McpException(
            McpErrorCode.BUILD_QUEUE_FULL,
            "Build queue is full for ${projectDirectory.path} " +
                "(max $MAX_QUEUED_PER_PROJECT queued builds). " +
                "Poll or cancel queued builds with gradle_get_build_status / gradle_cancel_build.",
            errorDetails = registry.activeBuildSnapshot(projectDirectory)?.toErrorFields().orEmpty(),
        )

    private fun maxConcurrentBuildsException(): McpException {
        // callers reach this from submitBuild while holding the project lock,
        // so the error details must not take the global lifecycle lock; the
        // records map is a ConcurrentHashMap and stays safe to snapshot.
        val errorDetails =
            ActiveBuildSnapshot.maxConcurrentBuildErrorDetails(registry.runningRecords())
        return McpException(
            McpErrorCode.BUILD_ALREADY_RUNNING,
            "Maximum concurrent builds (${BuildRunner.MAX_CONCURRENT_BUILDS}) reached. " +
                "Poll gradle_get_build_status with activeBuildIds, or wait for a build to finish.",
            errorDetails = errorDetails,
        )
    }

    internal fun seedRunningBuildForTests(record: BuildRecord, workerActive: Boolean = false) {
        registry.records[record.id] = record
        if (!workerActive) {
            // Seeded records have no real worker, so there is nothing for
            // disconnect handling to wait for.
            record.workerFinished.countDown()
        }
    }

    internal fun seedQueuedBuildForTests(record: BuildRecord, request: BuildRunRequest) {
        registry.records[record.id] = record
        val projectDirectory = record.projectDirectory?.let(::File) ?: return
        ProjectLifecycleLock.withProjectLock(projectDirectory) {
            registry.projectQueue.enqueue(
                projectDirectory,
                ProjectBuildQueue.QueuedBuild(
                    record = record,
                    request = request,
                    work = { runner.runBuild(record, request, BuildProgressNotifier(null)) },
                ),
            )
        }
    }

    internal fun queueDepthForTests(projectDirectory: File): Int =
        ProjectLifecycleLock.withProjectLock(projectDirectory) {
            registry.projectQueue.count(projectDirectory)
        }

    internal fun completeBuildForTests(buildId: String, succeeded: Boolean = true): Boolean {
        val record = registry.records[buildId] ?: return false
        val outcome = if (succeeded) {
            BuildRunner.BuildTerminalOutcome.Succeeded
        } else {
            BuildRunner.BuildTerminalOutcome.Failed("Build failed")
        }
        return runner.finalizeBuild(record, outcome)
    }

    internal fun seedLastCompletedBuildForTests(snapshot: CompletedBuildSnapshot) {
        registry.putLastCompletedSnapshot(snapshot)
    }

    internal fun executorForTests(): ExecutorService = runner.currentExecutor()

    internal fun maxConcurrentBackgroundBuilds(): Int = BuildRunner.MAX_CONCURRENT_BUILDS

    companion object {
        private const val MAX_QUEUED_PER_PROJECT = 3
        internal const val DEFAULT_FOREGROUND_DETACH_TIMEOUT_MS = 45_000L
        internal const val DEFAULT_LIST_BUILDS = 20
        internal const val MAX_LIST_BUILDS = 100
    }
}
