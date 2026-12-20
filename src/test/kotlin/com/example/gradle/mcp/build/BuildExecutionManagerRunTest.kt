package com.example.gradle.mcp.build

import com.example.gradle.mcp.support.appendStdoutForTests
import com.example.gradle.mcp.support.appendStderrForTests
import com.example.gradle.mcp.connection.GradleConnectionManager
import com.example.gradle.mcp.model.OutputLimitOptions
import com.example.gradle.mcp.protocol.McpErrorCode
import com.example.gradle.mcp.protocol.McpException
import com.example.gradle.mcp.protocol.ProgressResponseOptions
import com.example.gradle.mcp.support.testLauncherFailureThenBuildLauncherConnection
import com.example.gradle.mcp.support.LauncherCall
import com.example.gradle.mcp.support.noopProjectConnection
import com.example.gradle.mcp.support.seedNoopConnection
import com.example.gradle.mcp.support.blockingProjectConnection
import com.example.gradle.mcp.support.cancellationAwareProjectConnection
import com.example.gradle.mcp.support.failedTracker
import com.example.gradle.mcp.support.runningTracker
import com.example.gradle.mcp.support.succeededTracker
import com.example.gradle.mcp.support.testBuildRecord
import com.example.gradle.mcp.support.testExecutor
import com.example.gradle.mcp.support.testProjectDirectory
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.longs.shouldBeGreaterThanOrEqual
import io.kotest.matchers.longs.shouldBeLessThan
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.time.Instant
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

class BuildExecutionManagerRunTest {
    private val manager = BuildExecutionManager(GradleConnectionManager())

    @Test
    fun `startBackground rejects second build for same project`() {
        val connectionManager = GradleConnectionManager()
        connectionManager.seedNoopConnection()
        val concurrentManager = BuildExecutionManager(connectionManager)
        concurrentManager.seedRunningBuildForTests(
            testBuildRecord(
                id = "running-build",
                tracker = runningTracker(),
                projectDirectory = testProjectDirectory.absolutePath,
            ),
        )

        val error = shouldThrow<McpException> {
            concurrentManager.startBackground(
                request = BuildRunRequest(projectDirectory = testProjectDirectory, kind = BuildKind.TASKS, tasks = listOf("test")),
                notifier = null,
            )
        }

        error.code shouldBe McpErrorCode.BUILD_ALREADY_RUNNING
        error.message.shouldContain("already active")
        error.message.shouldContain("gradle_get_build_status")
        error.message.shouldContain("background=true")
        error.message.shouldNotContain("queueIfBusy=true")
        error.errorDetails["activeBuildId"] shouldBe "running-build"
        error.errorDetails["activeKind"] shouldBe "tasks"
        error.errorDetails["activeTasks"] shouldBe listOf("build")
    }

    @Test
    fun `startBackground allows concurrent builds for different projects`(@TempDir otherProject: File) {
        val connectionManager = GradleConnectionManager()
        connectionManager.seedNoopConnection()
        val buildEntered = CountDownLatch(1)
        val releaseBuild = CountDownLatch(1)
        connectionManager.seedConnectionForTests(
            connection = blockingProjectConnection(buildEntered, releaseBuild),
            projectDirectory = otherProject,
        )
        val concurrentManager = BuildExecutionManager(connectionManager)
        try {
            concurrentManager.seedRunningBuildForTests(
                testBuildRecord(
                    id = "running-build",
                    tracker = runningTracker(),
                    projectDirectory = testProjectDirectory.absolutePath,
                ),
            )

            val result = concurrentManager.startBackground(
                request = BuildRunRequest(projectDirectory = otherProject, kind = BuildKind.TASKS, tasks = listOf("test")),
                notifier = null,
            )

            result["buildId"] shouldNotBe "running-build"
            result["status"] shouldBe "running"
            buildEntered.await(5, TimeUnit.SECONDS).shouldBeTrue()
            releaseBuild.countDown()
            var waitedMs = 0
            while (concurrentManager.hasActiveBuild(otherProject) && waitedMs < 5_000) {
                Thread.sleep(50)
                waitedMs += 50
            }
            concurrentManager.hasActiveBuild(otherProject).shouldBeFalse()
        } finally {
            concurrentManager.shutdown()
        }
    }

    @Test
    fun `startBackground rejects concurrent starts for same project`() {
        val connectionManager = GradleConnectionManager()
        val buildEntered = CountDownLatch(1)
        val releaseBuild = CountDownLatch(1)
        connectionManager.seedConnectionForTests(blockingProjectConnection(buildEntered, releaseBuild))
        val manager = BuildExecutionManager(connectionManager)
        val request = BuildRunRequest(
            projectDirectory = testProjectDirectory,
            kind = BuildKind.TASKS,
            tasks = listOf("test"),
        )

        val outcomes = runBlocking {
            listOf(
                async(Dispatchers.Default) { runCatching { manager.startBackground(request, notifier = null) } },
                async(Dispatchers.Default) { runCatching { manager.startBackground(request, notifier = null) } },
            ).awaitAll()
        }

        outcomes.count { it.isSuccess } shouldBe 1
        val successBuildId = outcomes.single { it.isSuccess }.getOrThrow()["buildId"] as String
        val failure = outcomes.single { it.isFailure }.exceptionOrNull().shouldNotBeNull()
        (failure as McpException).code shouldBe McpErrorCode.BUILD_ALREADY_RUNNING
        failure.message.shouldContain("already active")
        failure.errorDetails["activeBuildId"] shouldBe successBuildId
        failure.errorDetails["activeStatus"] shouldBe BuildProgressTracker.STATUS_RUNNING

        buildEntered.await(5, TimeUnit.SECONDS).shouldBeTrue()
        releaseBuild.countDown()
        var waitedMs = 0
        while (manager.hasActiveBuild() && waitedMs < 5_000) {
            Thread.sleep(50)
            waitedMs += 50
        }
        manager.hasActiveBuild().shouldBeFalse()
    }

    @Test
    fun `hasActiveBuild reports foreground build while running`() {
        val connectionManager = GradleConnectionManager()
        val buildEntered = CountDownLatch(1)
        val releaseBuild = CountDownLatch(1)
        val connection = blockingProjectConnection(buildEntered, releaseBuild)
        connectionManager.seedConnectionForTests(connection)
        val manager = BuildExecutionManager(connectionManager)

        val buildThread = Thread {
            runBlocking {
                manager.runForeground(
                    request = BuildRunRequest(projectDirectory = testProjectDirectory, kind = BuildKind.TASKS, tasks = listOf("test")),
                    notifier = null,
                )
            }
        }.apply { isDaemon = true }
        buildThread.start()

        buildEntered.await(5, TimeUnit.SECONDS).shouldBeTrue()
        manager.hasActiveBuild().shouldBeTrue()

        releaseBuild.countDown()
        buildThread.join(5_000)
        manager.hasActiveBuild().shouldBeFalse()
    }

    @Test
    fun `startBackground propagates progress notifier`() {
        val connectionManager = GradleConnectionManager()
        val buildEntered = CountDownLatch(1)
        val releaseBuild = CountDownLatch(1)
        connectionManager.seedConnectionForTests(blockingProjectConnection(buildEntered, releaseBuild))
        val manager = BuildExecutionManager(connectionManager)
        val progressCalls = AtomicInteger(0)
        val notifier = object : com.example.gradle.mcp.protocol.McpBuildNotifier {
            override fun notifyProgress(progress: Double, total: Double, message: String) {
                progressCalls.incrementAndGet()
            }

            override fun notifyLog(message: String, level: io.modelcontextprotocol.kotlin.sdk.types.LoggingLevel) = Unit
        }
        val request = BuildRunRequest(
            projectDirectory = testProjectDirectory,
            kind = BuildKind.TASKS,
            tasks = listOf("test"),
        )

        val result = manager.startBackground(request, notifier)

        buildEntered.await(5, TimeUnit.SECONDS).shouldBeTrue()
        var waitedMs = 0
        while (progressCalls.get() == 0 && waitedMs < 5_000) {
            Thread.sleep(50)
            waitedMs += 50
        }
        progressCalls.get() shouldNotBe 0
        releaseBuild.countDown()
        manager.cancelBuild(result["buildId"] as String, testProjectDirectory)
    }

    @Test
    fun `startBackground rejects when max concurrent background builds reached`() {
        val connectionManager = GradleConnectionManager()
        connectionManager.seedNoopConnection()
        val manager = BuildExecutionManager(connectionManager)
        val executor = manager.testExecutor()
        val maxBuilds = manager.maxConcurrentBackgroundBuilds()
        val tasksStarted = CountDownLatch(maxBuilds)
        val releaseTasks = CountDownLatch(1)
        repeat(maxBuilds) {
            executor.execute {
                tasksStarted.countDown()
                releaseTasks.await(5, TimeUnit.SECONDS)
            }
        }
        tasksStarted.await(5, TimeUnit.SECONDS).shouldBeTrue()

        val error = shouldThrow<McpException> {
            manager.startBackground(
                request = BuildRunRequest(projectDirectory = testProjectDirectory, kind = BuildKind.TASKS, tasks = listOf("other")),
                notifier = null,
            )
        }
        error.code shouldBe McpErrorCode.BUILD_ALREADY_RUNNING
        error.message.shouldContain("Maximum concurrent builds")

        releaseTasks.countDown()
    }

    @Test
    fun `max concurrent builds exception exposes activeBuildIds for running builds`(@TempDir tempDir: File) {
        val connectionManager = GradleConnectionManager()
        val manager = BuildExecutionManager(connectionManager)
        val maxBuilds = manager.maxConcurrentBackgroundBuilds()
        val releaseTasks = CountDownLatch(1)
        val projects = (0 until maxBuilds).map { index ->
            File(tempDir, "project-$index").apply { mkdirs() }
        }
        projects.forEach { project ->
            val buildEntered = CountDownLatch(1)
            connectionManager.seedConnectionForTests(
                blockingProjectConnection(buildEntered, releaseTasks),
                projectDirectory = project,
            )
            manager.startBackground(
                request = BuildRunRequest(projectDirectory = project, kind = BuildKind.TASKS, tasks = listOf("build")),
                notifier = null,
            )
            buildEntered.await(5, TimeUnit.SECONDS).shouldBeTrue()
        }

        val overflowProject = File(tempDir, "overflow").apply { mkdirs() }
        connectionManager.seedConnectionForTests(
            noopProjectConnection(),
            projectDirectory = overflowProject,
        )

        val error = shouldThrow<McpException> {
            manager.startBackground(
                request = BuildRunRequest(projectDirectory = overflowProject, kind = BuildKind.TASKS, tasks = listOf("other")),
                notifier = null,
            )
        }
        error.code shouldBe McpErrorCode.BUILD_ALREADY_RUNNING
        (error.errorDetails["activeBuildIds"] as List<*>).size shouldBe maxBuilds

        releaseTasks.countDown()
        manager.shutdown()
    }

    @Test
    fun `rejected submit removes the registered build record`() {
        val connectionManager = GradleConnectionManager()
        connectionManager.seedNoopConnection()
        val manager = BuildExecutionManager(connectionManager)
        val executor = manager.testExecutor()
        val maxBuilds = manager.maxConcurrentBackgroundBuilds()
        val tasksStarted = CountDownLatch(maxBuilds)
        val releaseTasks = CountDownLatch(1)
        repeat(maxBuilds) {
            executor.execute {
                tasksStarted.countDown()
                releaseTasks.await(5, TimeUnit.SECONDS)
            }
        }
        tasksStarted.await(5, TimeUnit.SECONDS).shouldBeTrue()

        try {
            val error = shouldThrow<McpException> {
                manager.startBackground(
                    request = BuildRunRequest(
                        projectDirectory = testProjectDirectory,
                        kind = BuildKind.TASKS,
                        tasks = listOf("other"),
                    ),
                    notifier = null,
                )
            }
            error.code shouldBe McpErrorCode.BUILD_ALREADY_RUNNING
            // The just-registered record must be dropped so the project does
            // not look busy after the rejection.
            manager.hasActiveBuild().shouldBeFalse()
        } finally {
            releaseTasks.countDown()
            manager.shutdown()
        }
    }

    @Test
    fun `runForeground rejects when another build is running for same project`() {
        val connectionManager = GradleConnectionManager()
        connectionManager.seedNoopConnection()
        val manager = BuildExecutionManager(connectionManager)
        manager.seedRunningBuildForTests(
            testBuildRecord(
                id = "running-build",
                tracker = runningTracker(),
                projectDirectory = testProjectDirectory.absolutePath,
            ),
        )

        val error = shouldThrow<McpException> {
            runBlocking {
                manager.runForeground(
                    request = BuildRunRequest(projectDirectory = testProjectDirectory, kind = BuildKind.TASKS, tasks = listOf("test")),
                    notifier = null,
                )
            }
        }

        error.code shouldBe McpErrorCode.BUILD_ALREADY_RUNNING
        error.message.shouldContain("already active")
        manager.hasActiveBuild().shouldBeTrue()
    }

    @Test
    fun `startBackground rejects when foreground build is running for same project`() {
        val connectionManager = GradleConnectionManager()
        val buildEntered = CountDownLatch(1)
        val releaseBuild = CountDownLatch(1)
        connectionManager.seedConnectionForTests(blockingProjectConnection(buildEntered, releaseBuild))
        val manager = BuildExecutionManager(connectionManager)
        val request = BuildRunRequest(
            projectDirectory = testProjectDirectory,
            kind = BuildKind.TASKS,
            tasks = listOf("test"),
        )

        val foregroundThread = Thread {
            runBlocking { manager.runForeground(request, notifier = null) }
        }.apply { isDaemon = true }
        foregroundThread.start()

        buildEntered.await(5, TimeUnit.SECONDS).shouldBeTrue()
        manager.hasActiveBuild().shouldBeTrue()

        val error = shouldThrow<McpException> {
            manager.startBackground(request, notifier = null)
        }
        error.code shouldBe McpErrorCode.BUILD_ALREADY_RUNNING
        error.message.shouldContain("already active")

        releaseBuild.countDown()
        foregroundThread.join(5_000)
        manager.hasActiveBuild().shouldBeFalse()
    }

    @Test
    fun `status omits partial output by default for running builds`() {
        val streams = CapturingStreams().also { it.appendStdoutForTests("> Task :app:compileJava UP-TO-DATE\n") }
        manager.seedRunningBuildForTests(
            testBuildRecord(id = "running-build", streams = streams, tracker = runningTracker()),
        )

        val result = manager.status(
            "running-build",
            OutputLimitOptions(),
            ProgressResponseOptions(includeProgress = false),
        )

        result["status"] shouldBe "running"
        result["stdout"].shouldBeNull()
        result["stderr"].shouldBeNull()
    }

    @Test
    fun `status returns running build progress and partial output when includeOutput is true`() {
        val streams = CapturingStreams().also { it.appendStdoutForTests("> Task :app:compileJava UP-TO-DATE\n") }
        manager.seedRunningBuildForTests(
            testBuildRecord(id = "running-build", streams = streams, tracker = runningTracker()),
        )

        val resultWithoutProgress = manager.status(
            "running-build",
            OutputLimitOptions(includeOutput = true, maxOutputChars = 100),
            ProgressResponseOptions(includeProgress = false),
        )

        resultWithoutProgress["status"] shouldBe "running"
        resultWithoutProgress["progress"].shouldBeNull()
        (resultWithoutProgress["stdout"] as String) shouldContain "UP-TO-DATE"

        val resultWithProgress = manager.status(
            "running-build",
            OutputLimitOptions(includeOutput = true, maxOutputChars = 100),
            ProgressResponseOptions(includeProgress = true),
        )

        (resultWithProgress["progress"] as Map<*, *>)["status"] shouldBe "running"
    }

    @Test
    fun `status rejects projectDirectory hint that does not match in-memory build`(@TempDir projectA: File, @TempDir projectB: File) {
        manager.seedRunningBuildForTests(
            testBuildRecord(
                id = "scoped-build",
                projectDirectory = projectA.absolutePath,
                tracker = runningTracker(),
            ),
        )

        val error = shouldThrow<McpException> {
            manager.status(
                buildId = "scoped-build",
                outputLimit = OutputLimitOptions(),
                progressOptions = ProgressResponseOptions(),
                projectDirectoryHint = projectB,
            )
        }

        error.code shouldBe McpErrorCode.INVALID_ARGUMENT
        error.message shouldBe "Build scoped-build does not belong to project ${projectB.path}"
    }

    @Test
    fun `hasActiveBuild reports seeded running build`() {
        manager.seedRunningBuildForTests(testBuildRecord(id = "running-build", tracker = runningTracker()))
        manager.hasActiveBuild().shouldBeTrue()
    }

    @Test
    fun `completed build status includes outcome and build summary`() {
        val streams = CapturingStreams().also {
            it.appendStdoutForTests("BUILD SUCCESSFUL in 1s\n2 actionable tasks: 2 executed\n")
        }
        manager.seedRunningBuildForTests(
            testBuildRecord(
                id = "completed-build",
                streams = streams,
                tracker = succeededTracker(),
            ) {
                finishedAt = Instant.now()
            },
        )

        val result = manager.status("completed-build", OutputLimitOptions(), ProgressResponseOptions())

        result["status"] shouldBe "succeeded"
        result["outcome"] shouldBe "SUCCESS"
        (result["buildSummary"] as Map<*, *>)["resultLine"] shouldBe "BUILD SUCCESSFUL in 1s"
        result["stdout"].shouldBeNull()
        result["stderr"].shouldBeNull()
        result["failedTaskCount"] shouldBe 0
        result["failedTasks"] shouldBe emptyList<String>()
        result["progress"].shouldBeNull()
    }

    @Test
    fun `completed build status includes stdout when includeOutput is true`() {
        val streams = CapturingStreams().also {
            it.appendStdoutForTests("BUILD SUCCESSFUL in 1s\n> Task :app:compileJava UP-TO-DATE\n")
        }
        manager.seedRunningBuildForTests(
            testBuildRecord(
                id = "completed-build-with-output",
                streams = streams,
                tracker = succeededTracker(),
            ) {
                finishedAt = Instant.now()
            },
        )

        val result = manager.status(
            "completed-build-with-output",
            OutputLimitOptions(includeOutput = true),
            ProgressResponseOptions(),
        )

        (result["stdout"] as String) shouldContain "UP-TO-DATE"
    }

    @Test
    fun `waitUntilComplete returns immediately for terminal build`() {
        manager.seedRunningBuildForTests(
            testBuildRecord(
                id = "completed-wait-build",
                tracker = succeededTracker(),
            ) {
                finishedAt = Instant.now()
            },
        )

        val result = manager.status(
            "completed-wait-build",
            OutputLimitOptions(),
            ProgressResponseOptions(),
            waitOptions = BuildStatusWaitOptions(waitUntilComplete = true),
        )

        result["status"] shouldBe "succeeded"
        result.containsKey("waitTimedOut") shouldBe false
    }

    @Test
    fun `waitUntilComplete times out while build is still running`() {
        manager.seedRunningBuildForTests(
            testBuildRecord(
                id = "running-wait-build",
                tracker = runningTracker(),
            ),
        )

        val result = manager.status(
            "running-wait-build",
            OutputLimitOptions(),
            ProgressResponseOptions(),
            waitOptions = BuildStatusWaitOptions(
                waitUntilComplete = true,
                waitTimeoutMs = 50,
                pollIntervalMs = 10,
            ),
        )

        result["status"] shouldBe "running"
        result["waitTimedOut"] shouldBe true
        (result["waitedMs"] as Number).toLong() shouldBeGreaterThanOrEqual 50
        result["hint"] shouldBe BuildStatusWaitOptions.WAIT_TIMEOUT_HINT
    }

    @Test
    fun `waitUntilComplete clamps poll interval to remaining wait budget`() {
        manager.seedRunningBuildForTests(
            testBuildRecord(
                id = "running-overshoot-wait-build",
                tracker = runningTracker(),
            ),
        )

        val waitStartedAt = System.currentTimeMillis()
        val result = manager.status(
            "running-overshoot-wait-build",
            OutputLimitOptions(),
            ProgressResponseOptions(),
            waitOptions = BuildStatusWaitOptions(
                waitUntilComplete = true,
                waitTimeoutMs = 50,
                pollIntervalMs = BuildStatusWaitOptions.MAX_WAIT_TIMEOUT_MS,
            ),
        )
        val elapsedMs = System.currentTimeMillis() - waitStartedAt

        result["status"] shouldBe "running"
        result["waitTimedOut"] shouldBe true
        (result["waitedMs"] as Number).toLong() shouldBeGreaterThanOrEqual 50
        result["hint"] shouldBe BuildStatusWaitOptions.WAIT_TIMEOUT_HINT
        elapsedMs shouldBeLessThan 5_000
    }

    @Test
    fun `completed failed build status includes failure fields without includeProgress`() {
        val streams = CapturingStreams().also {
            it.appendStdoutForTests(
                """
                > Task :examples:resilience4j-spring:test FAILED
                > com.linecorp.armeria.example.FooTest > testBar() FAILED
                BUILD FAILED in 2s
                1 actionable task: 1 executed
                """.trimIndent() + "\n",
            )
        }
        manager.seedRunningBuildForTests(
            testBuildRecord(
                id = "failed-build",
                streams = streams,
                tracker = failedTracker(),
            ) {
                finishedAt = Instant.now()
                errorMessage = "Build failed"
            },
        )

        val result = manager.status("failed-build", OutputLimitOptions(), ProgressResponseOptions(includeProgress = false))

        result["status"] shouldBe "failed"
        result["outcome"] shouldBe "FAILED"
        result["failedTaskCount"] shouldBe 0
        result["failedTasks"] shouldBe emptyList<String>()
        result["progress"].shouldBeNull()
        (result["buildSummary"] as Map<*, *>)["failureSummary"] shouldBe listOf(
            ":examples:resilience4j-spring:test",
            "com.linecorp.armeria.example.FooTest > testBar()",
        )
    }

    @Test
    fun `startBackground returns immediately while build is still running`() {
        val connectionManager = GradleConnectionManager()
        val buildEntered = CountDownLatch(1)
        val releaseBuild = CountDownLatch(1)
        connectionManager.seedConnectionForTests(blockingProjectConnection(buildEntered, releaseBuild))
        val manager = BuildExecutionManager(connectionManager)

        val result = manager.startBackground(
            request = BuildRunRequest(projectDirectory = testProjectDirectory, kind = BuildKind.TASKS, tasks = listOf("test")),
            notifier = null,
        )

        result["status"] shouldBe "running"
        result["buildId"].shouldNotBeNull()
        buildEntered.await(5, TimeUnit.SECONDS).shouldBeTrue()
        manager.hasActiveBuild().shouldBeTrue()

        releaseBuild.countDown()
        var attempts = 0
        while (manager.hasActiveBuild() && attempts < 50) {
            Thread.sleep(100)
            attempts++
        }
        manager.hasActiveBuild().shouldBeFalse()
    }

    @Test
    fun `runForeground detaches build when waiting thread is interrupted`() {
        val connectionManager = GradleConnectionManager()
        val buildEntered = CountDownLatch(1)
        val releaseBuild = CountDownLatch(1)
        connectionManager.seedConnectionForTests(blockingProjectConnection(buildEntered, releaseBuild))
        val manager = BuildExecutionManager(connectionManager)
        val resultRef = AtomicReference<Map<String, Any?>>()

        val waiterThread = Thread {
            resultRef.set(
                runBlocking {
                    manager.runForeground(
                        request = BuildRunRequest(projectDirectory = testProjectDirectory, kind = BuildKind.TASKS, tasks = listOf("test")),
                        notifier = null,
                    )
                },
            )
        }.apply { isDaemon = true }
        waiterThread.start()

        buildEntered.await(5, TimeUnit.SECONDS).shouldBeTrue()
        waiterThread.interrupt()
        waiterThread.join(5_000)

        val detached = resultRef.get()
        detached.shouldNotBeNull()
        detached["status"] shouldBe "running"
        detached["detached"] shouldBe true
        detached["buildId"].shouldNotBeNull()
        detached["hint"] shouldBe
            "Use background: true for builds that may exceed ~30s. Poll without includeOutput until terminal; " +
            "on failure read testFailures/buildSummary before enabling includeOutput."
        manager.hasActiveBuild().shouldBeTrue()

        releaseBuild.countDown()
        var attempts = 0
        while (manager.hasActiveBuild() && attempts < 50) {
            Thread.sleep(100)
            attempts++
        }
        manager.hasActiveBuild().shouldBeFalse()
    }

    @Test
    fun `runForeground returns detached response when coroutine is cancelled`() = runBlocking {
        val connectionManager = GradleConnectionManager()
        val buildEntered = CountDownLatch(1)
        val releaseBuild = CountDownLatch(1)
        connectionManager.seedConnectionForTests(blockingProjectConnection(buildEntered, releaseBuild))
        val manager = BuildExecutionManager(connectionManager)

        val deferred = async(Dispatchers.IO) {
            manager.runForeground(
                request = BuildRunRequest(projectDirectory = testProjectDirectory, kind = BuildKind.TASKS, tasks = listOf("test")),
                notifier = null,
            )
        }

        buildEntered.await(5, TimeUnit.SECONDS).shouldBeTrue()
        deferred.cancel()
        val detached = deferred.await()

        detached["status"] shouldBe "running"
        detached["detached"] shouldBe true
        detached["buildId"].shouldNotBeNull()
        manager.hasActiveBuild().shouldBeTrue()

        releaseBuild.countDown()
        var attempts = 0
        while (manager.hasActiveBuild() && attempts < 50) {
            Thread.sleep(100)
            attempts++
        }
        manager.hasActiveBuild().shouldBeFalse()
    }

    @Test
    fun `runForeground fires the build cancellation token when the request coroutine is cancelled`() =
        runBlocking {
            val connectionManager = GradleConnectionManager()
            val tokenHolder = AtomicReference<org.gradle.tooling.CancellationToken?>()
            val runStarted = CountDownLatch(1)
            connectionManager.seedConnectionForTests(
                cancellationAwareProjectConnection(tokenHolder, runStarted),
            )
            val manager = BuildExecutionManager(connectionManager)

            val deferred = async(Dispatchers.IO) {
                manager.runForeground(
                    request = BuildRunRequest(
                        projectDirectory = testProjectDirectory,
                        kind = BuildKind.TASKS,
                        tasks = listOf("test"),
                    ),
                    notifier = null,
                    foregroundDetachTimeoutMs = 10_000L,
                )
            }

            runStarted.await(5, TimeUnit.SECONDS).shouldBeTrue()
            deferred.cancel()

            // The cancelled MCP request must reach the Tooling API token even
            // though the foreground wait runs in a NonCancellable context.
            var attempts = 0
            while (tokenHolder.get()?.isCancellationRequested != true && attempts < 100) {
                Thread.sleep(50)
                attempts++
            }
            tokenHolder.get()?.isCancellationRequested shouldBe true

            // The worker observes the cancelled token, stops the build, and
            // finalizes the record.
            attempts = 0
            while (manager.hasActiveBuild() && attempts < 100) {
                Thread.sleep(50)
                attempts++
            }
            manager.hasActiveBuild().shouldBeFalse()
        }

    @Test
    fun `runForeground detaches with buildId when promote timeout elapses`() = runBlocking {
        val connectionManager = GradleConnectionManager()
        val buildEntered = CountDownLatch(1)
        val releaseBuild = CountDownLatch(1)
        connectionManager.seedConnectionForTests(blockingProjectConnection(buildEntered, releaseBuild))
        val manager = BuildExecutionManager(connectionManager)

        val deferred = async(Dispatchers.IO) {
            manager.runForeground(
                request = BuildRunRequest(
                    projectDirectory = testProjectDirectory,
                    kind = BuildKind.TASKS,
                    tasks = listOf("test"),
                ),
                notifier = null,
                foregroundDetachTimeoutMs = 50L,
            )
        }

        buildEntered.await(5, TimeUnit.SECONDS).shouldBeTrue()
        val detached = deferred.await()

        detached["status"] shouldBe "running"
        detached["detached"] shouldBe true
        detached["buildId"].shouldNotBeNull()
        detached["hint"] shouldBe
            "Use background: true for builds that may exceed ~30s. Poll without includeOutput until terminal; " +
            "on failure read testFailures/buildSummary before enabling includeOutput."
        manager.hasActiveBuild().shouldBeTrue()

        releaseBuild.countDown()
        var attempts = 0
        while (manager.hasActiveBuild() && attempts < 50) {
            Thread.sleep(100)
            attempts++
        }
        manager.hasActiveBuild().shouldBeFalse()
    }

    @Test
    fun `runForeground detaches immediately when detach timeout is non-positive`() {
        val connectionManager = GradleConnectionManager()
        val buildEntered = CountDownLatch(1)
        val releaseBuild = CountDownLatch(1)
        connectionManager.seedConnectionForTests(blockingProjectConnection(buildEntered, releaseBuild))
        val manager = BuildExecutionManager(connectionManager)
        val resultRef = AtomicReference<Map<String, Any?>>()

        val waiterThread = Thread {
            resultRef.set(
                runBlocking {
                    manager.runForeground(
                        request = BuildRunRequest(
                            projectDirectory = testProjectDirectory,
                            kind = BuildKind.TASKS,
                            tasks = listOf("test"),
                        ),
                        notifier = null,
                        foregroundDetachTimeoutMs = 0L,
                    )
                },
            )
        }.apply { isDaemon = true }
        waiterThread.start()

        buildEntered.await(5, TimeUnit.SECONDS).shouldBeTrue()
        waiterThread.join(5_000)
        releaseBuild.countDown()

        val detached = resultRef.get()
        detached.shouldNotBeNull()
        detached["status"] shouldBe "running"
        detached["detached"] shouldBe true
        detached["buildId"].shouldNotBeNull()

        var attempts = 0
        while (manager.hasActiveBuild() && attempts < 50) {
            Thread.sleep(100)
            attempts++
        }
        manager.hasActiveBuild().shouldBeFalse()
    }

    @Test
    fun `runForeground falls back to BuildLauncher when TestLauncher cannot resolve taskPath`() = runBlocking {
        val connectionManager = GradleConnectionManager()
        val buildLauncherCalls = mutableListOf<LauncherCall>()
        val testLauncherRunCount = AtomicInteger(0)
        val buildLauncherRunCount = AtomicInteger(0)
        connectionManager.seedConnectionForTests(
            testLauncherFailureThenBuildLauncherConnection(
                testLauncherFailure = RuntimeException(
                    "Could not execute tests using connection to Gradle distribution.",
                    RuntimeException("Requested test task with path ':plugin:test' cannot be found."),
                ),
                buildLauncherCalls = buildLauncherCalls,
                testLauncherRunCount = testLauncherRunCount,
                buildLauncherRunCount = buildLauncherRunCount,
            ),
        )
        val manager = BuildExecutionManager(connectionManager)

        val result = manager.runForeground(
            request = BuildRunRequest(
                projectDirectory = testProjectDirectory,
                kind = BuildKind.TESTS,
                selection = TestRunSelection.Methods(
                    methods = mapOf(
                        "com.linecorp.intellij.plugins.armeria.test.ArmeriaTestMethodInserterTest" to
                            listOf("testDoesNotModuleFallbackWhenMainSourceEditorFocused"),
                    ),
                    taskPath = ":plugin:test",
                ),
                testScopeValidatedAtPreflight = true,
            ),
            notifier = null,
        )

        result["status"] shouldBe "succeeded"
        testLauncherRunCount.get() shouldBe 1
        buildLauncherRunCount.get() shouldBe 1
        buildLauncherCalls.any { it.method == "forTasks" && it.args == listOf(":plugin:test") }.shouldBeTrue()
        buildLauncherCalls.any { call ->
            call.method == "addArguments" &&
                call.args == listOf(
                    "--tests",
                    "com.linecorp.intellij.plugins.armeria.test.ArmeriaTestMethodInserterTest.testDoesNotModuleFallbackWhenMainSourceEditorFocused",
                )
        }.shouldBeTrue()
        buildLauncherCalls.any { it.method == "addArguments" && it.args == listOf("--rerun") }.shouldBeTrue()
    }

    @Test
    fun `runForeground does not fall back when TestLauncher fails without a scoped task`() = runBlocking {
        val connectionManager = GradleConnectionManager()
        val buildLauncherCalls = mutableListOf<LauncherCall>()
        val buildLauncherRunCount = AtomicInteger(0)
        connectionManager.seedConnectionForTests(
            testLauncherFailureThenBuildLauncherConnection(
                testLauncherFailure = RuntimeException(
                    "Requested test task with path ':plugin:test' cannot be found.",
                ),
                buildLauncherCalls = buildLauncherCalls,
                buildLauncherRunCount = buildLauncherRunCount,
            ),
        )
        val manager = BuildExecutionManager(connectionManager)

        val result = manager.runForeground(
            request = BuildRunRequest(
                projectDirectory = testProjectDirectory,
                kind = BuildKind.TESTS,
                selection = TestRunSelection.Classes(listOf("com.example.FooTest")),
                testScopeValidatedAtPreflight = true,
            ),
            notifier = null,
        )

        result["status"] shouldBe "failed"
        result["error"] shouldBe "Requested test task with path ':plugin:test' cannot be found."
        buildLauncherRunCount.get() shouldBe 0
        buildLauncherCalls.size shouldBe 0
    }

    @Test
    fun `interrupted build emits exactly one final progress notification`() {
        val connectionManager = GradleConnectionManager()
        connectionManager.seedConnectionForTests(
            com.example.gradle.mcp.support.interruptedOnRunProjectConnection(),
        )
        val runner = BuildRunner(
            connectionManager,
            BuildRegistry(),
            com.example.gradle.mcp.build.persistence.BuildRecordStore(),
        )
        val record = testBuildRecord(
            id = "interrupted-build",
            tracker = runningTracker(),
            projectDirectory = testProjectDirectory.absolutePath,
        )
        val progressCalls = java.util.concurrent.CopyOnWriteArrayList<Pair<Double, Double>>()
        val notifier = BuildProgressNotifier(
            object : com.example.gradle.mcp.protocol.McpBuildNotifier {
                override fun notifyProgress(progress: Double, total: Double, message: String) {
                    progressCalls += progress to total
                }

                override fun notifyLog(message: String, level: io.modelcontextprotocol.kotlin.sdk.types.LoggingLevel) = Unit
            },
        )

        runner.runBuild(
            record,
            BuildRunRequest(
                projectDirectory = testProjectDirectory,
                kind = BuildKind.TASKS,
                tasks = listOf("build"),
            ),
            notifier,
        )

        record.progressTracker.snapshot().status shouldBe BuildProgressTracker.STATUS_CANCELLED
        // The final notification sends progress == total; it must fire once.
        progressCalls.count { it.first == it.second } shouldBe 1
    }

    @Test
    fun `task failure caused by a cancellation request finalizes as cancelled`() {
        val connectionManager = GradleConnectionManager()
        connectionManager.seedConnectionForTests(
            com.example.gradle.mcp.support.throwingOnRunProjectConnection(
                org.gradle.tooling.BuildException(
                    "Could not execute build using connection to Gradle distribution",
                    RuntimeException(
                        "Execution failed for task ':test'.",
                        RuntimeException("Build cancelled while executing task ':test'"),
                    ),
                ),
            ),
        )
        val runner = BuildRunner(
            connectionManager,
            BuildRegistry(),
            com.example.gradle.mcp.build.persistence.BuildRecordStore(),
        )
        val record = testBuildRecord(
            id = "cancelled-task-build",
            tracker = runningTracker(),
            projectDirectory = testProjectDirectory.absolutePath,
        )
        record.requestCancellation()

        runCatching {
            runner.runBuild(
                record,
                BuildRunRequest(
                    projectDirectory = testProjectDirectory,
                    kind = BuildKind.TASKS,
                    tasks = listOf("test"),
                ),
                BuildProgressNotifier(null),
            )
        }

        record.progressTracker.snapshot().status shouldBe BuildProgressTracker.STATUS_CANCELLED
        record.failureKind shouldBe FailureKind.CANCELLED
    }

    @Test
    fun `pre-start connection failure surfaces underlying cause in error`() {
        val wrapper = "Could not execute build using connection to Gradle distribution " +
            "'https://services.gradle.org/distributions/gradle-9.7.0-bin.zip'."
        val connectionManager = GradleConnectionManager()
        connectionManager.seedConnectionForTests(
            com.example.gradle.mcp.support.throwingOnRunProjectConnection(
                org.gradle.tooling.GradleConnectionException(
                    wrapper,
                    RuntimeException("Unable to start the daemon process."),
                ),
            ),
        )
        val runner = BuildRunner(
            connectionManager,
            BuildRegistry(),
            com.example.gradle.mcp.build.persistence.BuildRecordStore(),
        )
        val record = testBuildRecord(
            id = "connection-failure-build",
            tracker = runningTracker(),
            projectDirectory = testProjectDirectory.absolutePath,
        )

        runCatching {
            runner.runBuild(
                record,
                BuildRunRequest(
                    projectDirectory = testProjectDirectory,
                    kind = BuildKind.TASKS,
                    tasks = listOf("build"),
                ),
                BuildProgressNotifier(null),
            )
        }

        record.progressTracker.snapshot().status shouldBe BuildProgressTracker.STATUS_FAILED
        record.failureKind shouldBe FailureKind.CONNECTION_FAILURE
        record.errorMessage shouldBe "$wrapper Cause: Unable to start the daemon process."
    }

    @Test
    fun `error during build run finalizes the record instead of leaving it running`() {
        val connectionManager = GradleConnectionManager()
        connectionManager.seedConnectionForTests(
            com.example.gradle.mcp.support.throwingOnRunProjectConnection(AssertionError("simulated error")),
        )
        val runner = BuildRunner(
            connectionManager,
            BuildRegistry(),
            com.example.gradle.mcp.build.persistence.BuildRecordStore(),
        )
        val record = testBuildRecord(
            id = "error-build",
            tracker = runningTracker(),
            projectDirectory = testProjectDirectory.absolutePath,
        )

        shouldThrow<AssertionError> {
            runner.runBuild(
                record,
                BuildRunRequest(
                    projectDirectory = testProjectDirectory,
                    kind = BuildKind.TASKS,
                    tasks = listOf("build"),
                ),
                BuildProgressNotifier(null),
            )
        }

        record.progressTracker.snapshot().status shouldBe BuildProgressTracker.STATUS_FAILED
    }
}
