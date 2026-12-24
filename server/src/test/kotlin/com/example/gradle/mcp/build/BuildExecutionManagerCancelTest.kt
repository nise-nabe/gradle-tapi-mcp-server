package com.example.gradle.mcp.build

import com.example.gradle.mcp.build.persistence.BuildRecordStore
import com.example.gradle.mcp.cache.lastMcpBuildInsight
import com.example.gradle.mcp.connection.ConnectionConfig
import com.example.gradle.mcp.connection.GradleConnectionManager
import com.example.gradle.mcp.connection.ProjectDirectoryScope
import com.example.gradle.mcp.connection.ProjectLifecycleCoordinator
import com.example.gradle.mcp.connection.ProjectLifecycleLock
import com.example.gradle.mcp.connection.SessionProjectContext
import com.example.gradle.mcp.connection.closePhysicalConnections
import com.example.gradle.mcp.model.OutputLimitOptions
import com.example.gradle.mcp.protocol.McpErrorCode
import com.example.gradle.mcp.protocol.McpException
import com.example.gradle.mcp.protocol.ProgressResponseOptions
import com.example.gradle.mcp.support.blockingProjectConnection
import com.example.gradle.mcp.support.cancelledTracker
import com.example.gradle.mcp.support.failedTracker
import com.example.gradle.mcp.support.interruptedOnRunProjectConnection
import com.example.gradle.mcp.support.noopProjectConnection
import com.example.gradle.mcp.support.seedNoopConnection
import com.example.gradle.mcp.support.seedNoopConnections
import com.example.gradle.mcp.support.runningTracker
import com.example.gradle.mcp.support.succeededTracker
import com.example.gradle.mcp.support.testBuildRecord
import com.example.gradle.mcp.support.testCompletedSnapshot
import com.example.gradle.mcp.support.testExecutor
import com.example.gradle.mcp.support.testProjectDirectory
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import kotlinx.coroutines.runBlocking
import org.gradle.tooling.GradleConnector
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.time.Instant
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class BuildExecutionManagerCancelTest {
    private val manager = BuildExecutionManager(GradleConnectionManager())

    @Test
    fun `cancelBuild requests cancellation for running build`() {
        val tokenSource = GradleConnector.newCancellationTokenSource()
        manager.seedRunningBuildForTests(
            testBuildRecord(
                id = "cancellable-build",
                tracker = runningTracker(),
                cancellationTokenSource = tokenSource,
            ),
        )

        val result = manager.cancelBuild("cancellable-build")

        result["buildId"] shouldBe "cancellable-build"
        result["status"] shouldBe "running"
        tokenSource.token().isCancellationRequested.shouldBeTrue()
    }

    @Test
    fun `cancelBuild returns not_running for terminal build`() {
        manager.seedRunningBuildForTests(
            testBuildRecord(
                id = "done-build",
                tracker = cancelledTracker(),
            ) {
                finishedAt = Instant.parse("2026-06-14T10:01:00Z")
            },
        )

        val result = manager.cancelBuild("done-build")

        result["status"] shouldBe "not_running"
        result["terminalStatus"] shouldBe "cancelled"
        result["cancelled"] shouldBe false
        result["outcome"] shouldBe "CANCELLED"
        result["finishedAt"] shouldBe "2026-06-14T10:01:00Z"
        result["message"] shouldBe "Build already finished; nothing to cancel."
    }

    @Test
    fun `cancelBuild returns not_running with terminal succeeded for finished build`() {
        manager.seedRunningBuildForTests(
            testBuildRecord(
                id = "succeeded-build",
                tracker = succeededTracker(),
            ) {
                finishedAt = Instant.parse("2026-06-14T10:02:00Z")
            },
        )

        val result = manager.cancelBuild("succeeded-build")

        result["status"] shouldBe "not_running"
        result["terminalStatus"] shouldBe "succeeded"
        result["cancelled"] shouldBe false
        result["outcome"] shouldBe "SUCCESS"
    }

    @Test
    fun `cancelBuild throws for unknown build`() {
        val error = shouldThrow<McpException> {
            manager.cancelBuild("missing-build-id")
        }

        error.code shouldBe McpErrorCode.INVALID_ARGUMENT
        error.message shouldContain "Build not found"
    }

    @Test
    fun `resetBuildState requests cancellation and keeps the build active until the worker finalizes`() {
        val tokenSource = GradleConnector.newCancellationTokenSource()
        manager.seedRunningBuildForTests(
            testBuildRecord(
                id = "running-build",
                tracker = runningTracker(),
                cancellationTokenSource = tokenSource,
            ),
        )

        manager.resetBuildState("Preparing new Gradle connection")

        // The Tooling API operation may still be in flight, so the record
        // stays RUNNING (and active) until the worker's runBuild finalizes it.
        manager.status("running-build", OutputLimitOptions(), ProgressResponseOptions())["status"] shouldBe "running"
        tokenSource.token().isCancellationRequested.shouldBeTrue()
        manager.hasActiveBuild().shouldBeTrue()

        manager.completeBuildForTests("running-build").shouldBeTrue()
        manager.status("running-build", OutputLimitOptions(), ProgressResponseOptions())["status"] shouldBe "succeeded"
        manager.hasActiveBuild().shouldBeFalse()
    }

    @Test
    fun `cancelBuild resolves build by id without projectDirectory hint`(@TempDir projectA: File, @TempDir projectB: File) {
        val connectionManager = GradleConnectionManager()
        val connection = noopProjectConnection()
        connectionManager.seedConnectionForTests(connection, projectDirectory = projectA)
        connectionManager.seedConnectionForTests(connection, projectDirectory = projectB)
        val scopedManager = BuildExecutionManager(connectionManager)
        val tokenSource = GradleConnector.newCancellationTokenSource()
        scopedManager.seedRunningBuildForTests(
            testBuildRecord(
                id = "multi-project-build",
                tracker = runningTracker(),
                cancellationTokenSource = tokenSource,
                projectDirectory = projectA.absolutePath,
            ),
        )

        val result = scopedManager.cancelBuild("multi-project-build")

        result["buildId"] shouldBe "multi-project-build"
        tokenSource.token().isCancellationRequested.shouldBeTrue()
    }

    @Test
    fun `onDisconnect cancels running builds`() {
        val tokenSource = GradleConnector.newCancellationTokenSource()
        manager.seedRunningBuildForTests(
            testBuildRecord(
                id = "running-build",
                tracker = runningTracker(),
                cancellationTokenSource = tokenSource,
            ),
        )

        manager.onDisconnect()

        // Cancellation is requested but the record stays RUNNING until the
        // worker observes the cancelled Tooling API call returning.
        manager.status("running-build", OutputLimitOptions(), ProgressResponseOptions())["status"] shouldBe "running"
        tokenSource.token().isCancellationRequested.shouldBeTrue()
        manager.completeBuildForTests("running-build").shouldBeTrue()

        val notConnected = shouldThrow<McpException> {
            manager.startBackground(
                request = BuildRunRequest(projectDirectory = testProjectDirectory, kind = BuildKind.TASKS, tasks = listOf("test")),
                notifier = null,
            )
        }
        notConnected.code shouldBe McpErrorCode.NOT_CONNECTED
        notConnected.message.shouldContain(testProjectDirectory.path)
    }

    @Test
    fun `close waits for build admission before scanning builds`(@TempDir project: File) {
        val connectionManager = GradleConnectionManager()
        connectionManager.seedNoopConnection(project)
        val scopedManager = BuildExecutionManager(connectionManager)
        val admissionLease = connectionManager.lifecycleCoordinator.tryAcquire(
            project,
            ProjectLifecycleCoordinator.LeaseKind.BUILD_ADMISSION,
        )
        admissionLease.shouldNotBeNull()

        val closeThread = Thread {
            closePhysicalConnections(
                connectionManager = connectionManager,
                buildExecutionManager = scopedManager,
                projectDirectory = project,
                detachConnections = {
                    listOfNotNull(connectionManager.detach(project))
                },
            )
        }.apply { isDaemon = true }
        closeThread.start()

        val admittedBuild = testBuildRecord(
            id = "admitted-during-close",
            tracker = runningTracker(),
            projectDirectory = project.absolutePath,
        )
        scopedManager.seedRunningBuildForTests(admittedBuild)
        admittedBuild.cancellationRequested.shouldBeFalse()

        admissionLease.close()
        closeThread.join(5_000)

        closeThread.isAlive.shouldBeFalse()
        admittedBuild.cancellationRequested.shouldBeTrue()
        scopedManager.shutdown()
    }

    @Test
    fun `worker rejected by lifecycle admission close finishes as cancelled`(@TempDir project: File) {
        val connectionManager = GradleConnectionManager()
        connectionManager.seedNoopConnection(project)
        val registry = BuildRegistry()
        val runner = BuildRunner(connectionManager, registry, BuildRecordStore())
        val ticket = connectionManager.lifecycleCoordinator.beginClose(project)
        ticket.shouldNotBeNull()
        val record = testBuildRecord(
            id = "worker-rejected-by-close",
            tracker = runningTracker(),
            projectDirectory = project.absolutePath,
        )
        registry.records[record.id] = record
        val worker = Thread {
            runner.runBuild(
                record,
                BuildRunRequest(projectDirectory = project, kind = BuildKind.TASKS, tasks = listOf("test")),
                BuildProgressNotifier(null),
            )
        }.apply { isDaemon = true }
        worker.start()
        var admissionsResumed = false
        try {
            val waitingDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (worker.state != Thread.State.WAITING && System.nanoTime() < waitingDeadline) {
                Thread.sleep(10)
            }
            worker.state shouldBe Thread.State.WAITING

            // Production close scans and cancels registered builds before
            // reopening admissions for a replacement generation.
            record.requestCancellation()
            connectionManager.lifecycleCoordinator.resumeAdmissions(ticket)
            admissionsResumed = true
            worker.join(5_000)
        } finally {
            if (!admissionsResumed) {
                record.requestCancellation()
                connectionManager.lifecycleCoordinator.resumeAdmissions(ticket)
                worker.join(5_000)
            }
        }

        worker.isAlive.shouldBeFalse()
        record.progressTracker.snapshot().status shouldBe BuildProgressTracker.STATUS_CANCELLED
        record.cancellationRequested.shouldBeTrue()
    }

    @Test
    fun `worker waits through an abandoned lifecycle close and runs`(@TempDir project: File) {
        val buildStarted = CountDownLatch(1)
        val connectionManager = GradleConnectionManager()
        connectionManager.seedConnectionForTests(
            blockingProjectConnection(buildStarted, CountDownLatch(0)),
            project,
        )
        val registry = BuildRegistry()
        val runner = BuildRunner(connectionManager, registry, BuildRecordStore())
        val ticket = connectionManager.lifecycleCoordinator.beginClose(project)
        ticket.shouldNotBeNull()
        val record = testBuildRecord(
            id = "worker-survives-abandoned-close",
            tracker = runningTracker(),
            projectDirectory = project.absolutePath,
        )
        registry.records[record.id] = record
        val worker = Thread {
            runner.runBuild(
                record,
                BuildRunRequest(projectDirectory = project, kind = BuildKind.TASKS, tasks = listOf("test")),
                BuildProgressNotifier(null),
            )
        }.apply { isDaemon = true }
        worker.start()
        val waitingDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (worker.state != Thread.State.WAITING && System.nanoTime() < waitingDeadline) {
            Thread.sleep(10)
        }
        worker.state shouldBe Thread.State.WAITING

        connectionManager.lifecycleCoordinator.abandonClose(ticket)
        worker.join(5_000)

        worker.isAlive.shouldBeFalse()
        buildStarted.count shouldBe 0L
        record.progressTracker.snapshot().status shouldBe BuildProgressTracker.STATUS_SUCCEEDED
        record.cancellationRequested.shouldBeFalse()
    }

    @Test
    fun `project close blocked on project operation does not block unrelated close`(
        @TempDir projectA: File,
        @TempDir projectB: File,
    ) {
        val connectionManager = GradleConnectionManager()
        connectionManager.seedNoopConnections(projectA, projectB)
        val scopedManager = BuildExecutionManager(connectionManager)
        val operationEntered = CountDownLatch(1)
        val releaseOperation = CountDownLatch(1)
        val operationThread = Thread {
            ProjectLifecycleLock.withProjectLock(projectA) {
                operationEntered.countDown()
                releaseOperation.await()
            }
        }.apply { isDaemon = true }
        operationThread.start()
        operationEntered.await(5, TimeUnit.SECONDS).shouldBeTrue()

        val closeAThread = Thread {
            closePhysicalConnections(
                connectionManager = connectionManager,
                buildExecutionManager = scopedManager,
                projectDirectory = projectA,
                detachConnections = {
                    listOfNotNull(connectionManager.detach(projectA))
                },
            )
        }.apply { isDaemon = true }
        closeAThread.start()
        val blockedDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (closeAThread.state != Thread.State.BLOCKED && System.nanoTime() < blockedDeadline) {
            Thread.sleep(10)
        }
        closeAThread.state shouldBe Thread.State.BLOCKED

        try {
            val closeBThread = Thread {
                closePhysicalConnections(
                    connectionManager = connectionManager,
                    buildExecutionManager = scopedManager,
                    projectDirectory = projectB,
                    detachConnections = {
                        listOfNotNull(connectionManager.detach(projectB))
                    },
                )
            }.apply { isDaemon = true }
            closeBThread.start()
            closeBThread.join(2_000)

            closeBThread.isAlive.shouldBeFalse()
        } finally {
            releaseOperation.countDown()
            closeAThread.join(5_000)
            operationThread.join(5_000)
        }
        closeAThread.isAlive.shouldBeFalse()
        scopedManager.shutdown()
    }

    @Test
    fun `session teardown does not cancel builds started on replacement connection`(@TempDir project: File) {
        val connectionManager = GradleConnectionManager { _, _, _ -> noopProjectConnection() to null }
        val scopedManager = BuildExecutionManager(connectionManager)
        val closingSession = SessionProjectContext(workspaceProject = null)
        val config = ConnectionConfig(projectDirectory = project.path)
        connectionManager.ensureConnected(config, holder = closingSession)
        val oldBuild = testBuildRecord(
            id = "old-connection-build",
            tracker = runningTracker(),
            projectDirectory = project.absolutePath,
        )
        val replacementBuild = testBuildRecord(
            id = "replacement-connection-build",
            tracker = runningTracker(),
            projectDirectory = project.absolutePath,
        )
        scopedManager.seedRunningBuildForTests(oldBuild)
        val executorBeforeClose = scopedManager.testExecutor()

        connectionManager.releaseSession(
            closingSession,
            preparePhysicalClose = { scopedManager.prepareDisconnect(it) },
            beforePhysicalClose = { projectDirectory ->
                val replacementSession = SessionProjectContext(workspaceProject = null)
                connectionManager.ensureConnected(config, holder = replacementSession)
                scopedManager.seedRunningBuildForTests(replacementBuild)
                scopedManager.completeDisconnect(projectDirectory)
            },
        )

        oldBuild.cancellationRequested.shouldBeTrue()
        replacementBuild.cancellationRequested.shouldBeFalse()
        scopedManager.testExecutor() shouldNotBe executorBeforeClose
        scopedManager.completeBuildForTests(oldBuild.id).shouldBeTrue()
        scopedManager.lastCompletedBuildSnapshot(project).shouldBeNull()
        scopedManager.shutdown()
    }

    @Test
    fun `onDisconnect replaces executor when last project is disconnected`(@TempDir project: File) {
        val connectionManager = GradleConnectionManager()
        connectionManager.seedNoopConnection(project)
        val scopedManager = BuildExecutionManager(connectionManager)

        val executorBefore = scopedManager.testExecutor()

        connectionManager.disconnect(project)
        scopedManager.onDisconnect(project)

        scopedManager.testExecutor() shouldNotBe executorBefore
    }

    @Test
    fun `onDisconnect replaces executor while disconnecting project is still connected`(
        @TempDir project: File,
    ) {
        val connectionManager = GradleConnectionManager()
        connectionManager.seedNoopConnection(project)
        val scopedManager = BuildExecutionManager(connectionManager)

        val executorBefore = scopedManager.testExecutor()

        // disconnectProjects requests cancellation while the connection is
        // still pooled, then completes the potentially blocking reset after
        // releasing the lifecycle lock.
        scopedManager.onDisconnect(project)
        connectionManager.disconnect(project)

        scopedManager.testExecutor() shouldNotBe executorBefore
    }

    @Test
    fun `onDisconnect keeps executor while a healthy build is running`(
        @TempDir projectA: File,
        @TempDir projectB: File,
    ) {
        val connectionManager = GradleConnectionManager()
        connectionManager.seedNoopConnections(projectA, projectB)
        val scopedManager = BuildExecutionManager(connectionManager)
        scopedManager.seedRunningBuildForTests(
            testBuildRecord(
                id = "healthy-other-project-build",
                tracker = runningTracker(),
                projectDirectory = projectB.absolutePath,
            ),
        )

        val executorBefore = scopedManager.testExecutor()

        scopedManager.onDisconnect(projectA)
        connectionManager.disconnect(projectA)

        scopedManager.testExecutor() shouldBe executorBefore
    }

    @Test
    fun `InterruptedException during build is recorded as cancelled`() {
        val connectionManager = GradleConnectionManager()
        connectionManager.seedConnectionForTests(interruptedOnRunProjectConnection())
        val manager = BuildExecutionManager(connectionManager)

        val result = runBlocking {
            manager.runForeground(
                request = BuildRunRequest(projectDirectory = testProjectDirectory, kind = BuildKind.TASKS, tasks = listOf("test")),
                notifier = null,
            )
        }

        result["status"] shouldBe "cancelled"
        (result["error"] as String) shouldContain "interrupted"
        manager.hasActiveBuild().shouldBeFalse()
    }

    @Test
    fun `shutdown releases lifecycle lock before awaiting executor termination`() {
        val manager = BuildExecutionManager(GradleConnectionManager())
        manager.seedRunningBuildForTests(testBuildRecord(id = "running-build", tracker = runningTracker()))

        val executor = manager.testExecutor()
        val taskEntered = CountDownLatch(1)
        val releaseBlock = CountDownLatch(1)
        val taskFinished = CountDownLatch(1)
        executor.execute {
            try {
                taskEntered.countDown()
                releaseBlock.await()
            } finally {
                taskFinished.countDown()
            }
        }
        taskEntered.await(5, TimeUnit.SECONDS).shouldBeTrue()

        val shutdownStarted = CountDownLatch(1)
        val shutdownThread = Thread {
            shutdownStarted.countDown()
            manager.shutdown()
        }.apply { isDaemon = true }
        shutdownThread.start()

        shutdownStarted.await(5, TimeUnit.SECONDS).shouldBeTrue()
        releaseBlock.countDown()
        taskFinished.await(5, TimeUnit.SECONDS).shouldBeTrue()
        shutdownThread.join(10_000)
    }

    @Test
    fun `resetBuildState snapshot keeps project directory from build start`(@TempDir projectDir: File) {
        manager.seedRunningBuildForTests(
            testBuildRecord(
                id = "running-build",
                tracker = runningTracker(),
                projectDirectory = projectDir.absolutePath,
            ),
        )

        manager.resetBuildState("Gradle connection closed")
        manager.completeBuildForTests("running-build").shouldBeTrue()

        val snapshot = manager.lastCompletedBuildSnapshot(projectDir)
        snapshot.shouldNotBeNull()
        snapshot.projectDirectory shouldBe projectDir.absolutePath
    }

    @Test
    fun `lastMcpBuildInsight omits snapshot from a different project`(
        @TempDir projectA: File,
        @TempDir projectB: File,
    ) {
        manager.seedLastCompletedBuildForTests(
            testCompletedSnapshot(
                buildId = "b1",
                projectDirectory = projectA.absolutePath,
                stdout = "BUILD SUCCESSFUL in 1s\n3 actionable tasks: 2 executed, 1 from cache\n",
            ),
        )

        manager.lastMcpBuildInsight(projectB).shouldBeNull()

        val insight = manager.lastMcpBuildInsight(projectA)
        insight.shouldNotBeNull()
        insight.buildId shouldBe "b1"
        insight.taskStats?.executed shouldBe 2
    }

    @Test
    fun `lastMcpBuildInsight exposes test classes separately from tasks`(@TempDir projectDir: File) {
        manager.seedLastCompletedBuildForTests(
            testCompletedSnapshot(
                buildId = "test-run",
                projectDirectory = projectDir.absolutePath,
                kind = BuildKind.TESTS,
                tasks = emptyList(),
                testClasses = listOf("com.example.FooTest"),
            ),
        )

        val insight = manager.lastMcpBuildInsight(projectDir)
        insight.shouldNotBeNull()
        insight.tasks shouldBe emptyList<String>()
        insight.testClasses shouldBe listOf("com.example.FooTest")
    }

    @Test
    fun `onDisconnect clears last completed build snapshot for disconnected project`(
        @TempDir projectA: File,
        @TempDir projectB: File,
    ) {
        val connectionManager = GradleConnectionManager()
        connectionManager.seedNoopConnection(projectA)
        val scopedManager = BuildExecutionManager(connectionManager)
        scopedManager.seedLastCompletedBuildForTests(
            testCompletedSnapshot(buildId = "a1", projectDirectory = projectA.absolutePath),
        )
        scopedManager.seedLastCompletedBuildForTests(
            testCompletedSnapshot(
                buildId = "b1",
                projectDirectory = projectB.absolutePath,
                tasks = listOf("check"),
            ),
        )

        connectionManager.disconnect(projectA)
        scopedManager.onDisconnect(projectA)

        scopedManager.lastCompletedBuildSnapshot(projectA).shouldBeNull()
        scopedManager.lastCompletedBuildSnapshot(projectB).shouldNotBeNull()
    }

    @Test
    fun `onDisconnect without projectDirectory clears all last completed build snapshots`(
        @TempDir projectA: File,
        @TempDir projectB: File,
    ) {
        val manager = BuildExecutionManager(GradleConnectionManager())
        manager.seedLastCompletedBuildForTests(
            testCompletedSnapshot(buildId = "a1", projectDirectory = projectA.absolutePath),
        )
        manager.seedLastCompletedBuildForTests(
            testCompletedSnapshot(
                buildId = "b1",
                projectDirectory = projectB.absolutePath,
                tasks = listOf("check"),
            ),
        )

        manager.onDisconnect()

        manager.lastCompletedBuildSnapshot(projectA).shouldBeNull()
        manager.lastCompletedBuildSnapshot(projectB).shouldBeNull()
    }

    @Test
    fun `cancelBuild rejects a build outside the session scope`(
        @TempDir projectA: File,
        @TempDir projectB: File,
    ) {
        val connectionManager = GradleConnectionManager()
        val scopedManager = BuildExecutionManager(connectionManager)
        val tokenSource = GradleConnector.newCancellationTokenSource()
        scopedManager.seedRunningBuildForTests(
            testBuildRecord(
                id = "other-session-build",
                tracker = runningTracker(),
                cancellationTokenSource = tokenSource,
                projectDirectory = projectB.absolutePath,
            ),
        )
        val session = SessionProjectContext(
            workspaceProject = null,
            seedProjectDirectories = listOf(projectA),
        )
        val scope = ProjectDirectoryScope(connectionManager, session)

        val error = shouldThrow<McpException> {
            scopedManager.cancelBuild("other-session-build", scope = scope)
        }

        error.code shouldBe McpErrorCode.INVALID_ARGUMENT
        tokenSource.token().isCancellationRequested.shouldBeFalse()
    }

    @Test
    fun `cancelBuild accepts a build inside the session scope`(
        @TempDir projectA: File,
        @TempDir projectB: File,
    ) {
        val connectionManager = GradleConnectionManager()
        val scopedManager = BuildExecutionManager(connectionManager)
        val tokenSource = GradleConnector.newCancellationTokenSource()
        scopedManager.seedRunningBuildForTests(
            testBuildRecord(
                id = "own-session-build",
                tracker = runningTracker(),
                cancellationTokenSource = tokenSource,
                projectDirectory = projectA.absolutePath,
            ),
        )
        val session = SessionProjectContext(
            workspaceProject = null,
            seedProjectDirectories = listOf(projectA),
        )
        val scope = ProjectDirectoryScope(connectionManager, session)

        val result = scopedManager.cancelBuild("own-session-build", scope = scope)

        result["buildId"] shouldBe "own-session-build"
        tokenSource.token().isCancellationRequested.shouldBeTrue()
    }

    @Test
    fun `status rejects a build outside the session scope`(
        @TempDir projectA: File,
        @TempDir projectB: File,
    ) {
        val connectionManager = GradleConnectionManager()
        val scopedManager = BuildExecutionManager(connectionManager)
        scopedManager.seedRunningBuildForTests(
            testBuildRecord(
                id = "other-session-build",
                tracker = succeededTracker(),
                projectDirectory = projectB.absolutePath,
            ),
        )
        val session = SessionProjectContext(
            workspaceProject = null,
            seedProjectDirectories = listOf(projectA),
        )
        val scope = ProjectDirectoryScope(connectionManager, session)

        val error = shouldThrow<McpException> {
            scopedManager.status(
                "other-session-build",
                OutputLimitOptions(),
                ProgressResponseOptions(),
                scope = scope,
            )
        }

        error.code shouldBe McpErrorCode.INVALID_ARGUMENT
    }
}
