package com.example.gradle.mcp.build

import com.example.gradle.mcp.support.appendStdoutForTests
import com.example.gradle.mcp.support.appendStderrForTests
import com.example.gradle.mcp.build.persistence.PersistedBuildArtifacts
import com.example.gradle.mcp.build.persistence.PersistedBuildViewFactory
import com.example.gradle.mcp.protocol.ProgressResponseOptions
import com.example.gradle.mcp.support.TEST_ISO_FINISH
import com.example.gradle.mcp.support.TEST_ISO_START
import com.example.gradle.mcp.support.failedTestSnapshot
import com.example.gradle.mcp.support.testBuildRecord
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import java.io.File

class BuildStatusMergerTest {
    @Test
    fun `pickStream prefers memory when it has more characters`() {
        val memory = BuildStatusView.fromRecord(
            recordWithStdout(
                "partial\nBUILD SUCCESSFUL in 2s\n2 actionable tasks: 2 executed\n",
            ),
        )
        val disk = diskView(
            buildId = memory.buildId,
            status = BuildProgressTracker.STATUS_SUCCEEDED,
            stdout = CapturedStreamSnapshot(text = "partial\n", totalChars = "partial\n".length),
            buildSummary = null,
            recordDirectory = "/tmp/record",
        )

        val merged = BuildStatusMerger.merge(memory, disk)

        merged.stdout.text shouldBe memory.stdout.text
        merged.stdout.totalChars shouldBe memory.stdout.totalChars
        (merged.buildSummary as Map<*, *>)["resultLine"] shouldBe "BUILD SUCCESSFUL in 2s"
    }

    @Test
    fun `pickStream prefers disk when it has more characters`() {
        val memory = BuildStatusView.fromRecord(
            recordWithStdout("short\n"),
        )
        val disk = diskView(
            buildId = memory.buildId,
            status = BuildProgressTracker.STATUS_SUCCEEDED,
            stdout = CapturedStreamSnapshot(
                text = "BUILD SUCCESSFUL in 1s\n",
                totalChars = "BUILD SUCCESSFUL in 1s\n".length,
            ),
            buildSummary = mapOf("resultLine" to "BUILD SUCCESSFUL in 1s"),
            recordDirectory = "/tmp/record",
        )

        val merged = BuildStatusMerger.merge(memory, disk)

        merged.stdout.text shouldBe disk.stdout.text
        (merged.buildSummary as Map<*, *>)["resultLine"] shouldBe "BUILD SUCCESSFUL in 1s"
    }

    @Test
    fun `merge enriches streams when status matches`() {
        val memory = BuildStatusView.fromRecord(
            recordWithStdout("short\n"),
        )
        val disk = diskView(
            buildId = memory.buildId,
            status = BuildProgressTracker.STATUS_FAILED,
            stdout = CapturedStreamSnapshot(
                text = "BUILD FAILED in 1s\n> Task :app:broken FAILED\n",
                totalChars = "BUILD FAILED in 1s\n> Task :app:broken FAILED\n".length,
            ),
            buildSummary = mapOf("resultLine" to "BUILD FAILED in 1s"),
            recordDirectory = "/tmp/record",
        )

        val merged = BuildStatusMerger.merge(memory, disk)

        merged.status shouldBe BuildProgressTracker.STATUS_FAILED
        merged.statusSource shouldBe BuildStatusView.SOURCE_MEMORY
        merged.stdout.text shouldBe disk.stdout.text
        (merged.buildSummary as Map<*, *>)["resultLine"] shouldBe "BUILD FAILED in 1s"
    }

    @Test
    fun `merge keeps failureSummary when stdout lacks result line`() {
        val memory = BuildStatusView.fromRecord(
            recordWithStdout("short\n"),
        )
        val disk = diskView(
            buildId = memory.buildId,
            status = BuildProgressTracker.STATUS_FAILED,
            stdout = CapturedStreamSnapshot(
                text = "> Task :app:broken FAILED\n",
                totalChars = "> Task :app:broken FAILED\n".length,
            ),
            buildSummary = mapOf("resultLine" to "BUILD FAILED in 1s"),
            recordDirectory = "/tmp/record",
        )

        val merged = BuildStatusMerger.merge(memory, disk)

        (merged.buildSummary as Map<*, *>)["failureSummary"] shouldBe listOf(":app:broken")
        (merged.buildSummary as Map<*, *>)["resultLine"] shouldBe null
    }

    @Test
    fun `merge keeps memory failed over disk succeeded when stdout reports BUILD FAILED`() {
        val memory = BuildStatusView.fromRecord(recordWithStdout("BUILD FAILED in 1s\n"))
        val disk = diskView(
            buildId = memory.buildId,
            status = BuildProgressTracker.STATUS_SUCCEEDED,
            stdout = CapturedStreamSnapshot(text = "", totalChars = 0),
            buildSummary = null,
            recordDirectory = "/tmp/record",
        )

        val merged = BuildStatusMerger.merge(memory, disk)

        merged.status shouldBe BuildProgressTracker.STATUS_FAILED
        merged.outcome shouldBe "FAILED"
        merged.error shouldBe "Gradle connection closed"
        merged.recordDirectory shouldBe "/tmp/record"
    }

    @Test
    fun `merge prefers disk succeeded when memory failed but stdout reports BUILD SUCCESSFUL`() {
        val memory = BuildStatusView.fromRecord(recordWithStdout("BUILD SUCCESSFUL in 1s\n"))
        val disk = diskView(
            buildId = memory.buildId,
            status = BuildProgressTracker.STATUS_SUCCEEDED,
            stdout = CapturedStreamSnapshot(text = "", totalChars = 0),
            buildSummary = null,
            recordDirectory = "/tmp/record",
        )

        val merged = BuildStatusMerger.merge(memory, disk)

        merged.status shouldBe BuildProgressTracker.STATUS_SUCCEEDED
    }

    @Test
    fun `merge keeps memory status when disk has stale terminal state`() {
        val memory = BuildStatusView.fromRecord(runningRecord("running-merge"))
        val disk = failedView(
            buildId = "running-merge",
            progress = progressSnapshot(
                totalEventCount = 2,
                recentEvents = listOf(
                    ProgressEventSnapshot(
                        timestamp = "2026-06-14T10:00:30Z",
                        eventType = "TASK_START",
                        displayName = ":app:compileJava",
                    ),
                ),
            ),
        ).copy(
            status = BuildProgressTracker.STATUS_FAILED,
            statusSource = BuildStatusView.SOURCE_DISK,
            recordDirectory = "/tmp/record",
        )

        val merged = BuildStatusMerger.merge(memory, disk)

        merged.status shouldBe BuildProgressTracker.STATUS_RUNNING
        merged.statusSource shouldBe BuildStatusView.SOURCE_MEMORY
        merged.recordDirectory shouldBe "/tmp/record"
        merged.progress?.status shouldBe BuildProgressTracker.STATUS_RUNNING
        merged.progress?.totalEventCount shouldBe 2
        merged.progress?.recentEvents.orEmpty().map { it.displayName } shouldContain ":app:compileJava"
    }

    @Test
    fun `merge unions disk task events when memory has more total events`() {
        val memory = BuildStatusView.fromRecord(runningRecord("running-merge")).copy(
            progress = progressSnapshot(
                status = BuildProgressTracker.STATUS_RUNNING,
                totalEventCount = 3,
                recentEvents = listOf(
                    ProgressEventSnapshot(
                        timestamp = "2026-06-14T10:00:10Z",
                        eventType = "CONFIG_START",
                        displayName = "Configure project",
                    ),
                    ProgressEventSnapshot(
                        timestamp = "2026-06-14T10:00:20Z",
                        eventType = "CONFIG_FINISH",
                        displayName = "Configure project",
                    ),
                    ProgressEventSnapshot(
                        timestamp = "2026-06-14T10:00:25Z",
                        eventType = "CONFIG_START",
                        displayName = "Configure :app",
                    ),
                ),
            ),
            progressAvailable = true,
        )
        val disk = diskView(
            buildId = "running-merge",
            status = BuildProgressTracker.STATUS_RUNNING,
            stdout = CapturedStreamSnapshot(text = "", totalChars = 0),
            buildSummary = null,
            recordDirectory = "/tmp/record",
            progress = progressSnapshot(
                status = BuildProgressTracker.STATUS_RUNNING,
                totalEventCount = 1,
                recentEvents = listOf(
                    ProgressEventSnapshot(
                        timestamp = "2026-06-14T10:00:30Z",
                        eventType = "TASK_START",
                        displayName = ":app:compileJava",
                    ),
                ),
                currentOperation = ":app:compileJava",
            ),
        )

        val merged = BuildStatusMerger.merge(memory, disk)

        merged.progress?.status shouldBe BuildProgressTracker.STATUS_RUNNING
        merged.progress?.totalEventCount shouldBe 4
        merged.progress?.recentEvents.orEmpty().map { it.eventType } shouldBe listOf(
            "CONFIG_START",
            "CONFIG_FINISH",
            "CONFIG_START",
            "TASK_START",
        )
        merged.progress?.currentOperation shouldBe ":app:compileJava"
    }

    @Test
    fun `merge merges disk progress when both are running`() {
        val memory = BuildStatusView.fromRecord(runningRecord("running-merge"))
        val disk = diskView(
            buildId = "running-merge",
            status = BuildProgressTracker.STATUS_RUNNING,
            stdout = CapturedStreamSnapshot(text = "", totalChars = 0),
            buildSummary = null,
            recordDirectory = "/tmp/record",
            progress = progressSnapshot(
                status = BuildProgressTracker.STATUS_RUNNING,
                totalEventCount = 2,
                recentEvents = listOf(
                    ProgressEventSnapshot(
                        timestamp = "2026-06-14T10:00:30Z",
                        eventType = "TASK_START",
                        displayName = ":app:compileJava",
                    ),
                ),
                currentOperation = ":app:compileJava",
            ),
        )

        val merged = BuildStatusMerger.merge(memory, disk)

        merged.status shouldBe BuildProgressTracker.STATUS_RUNNING
        merged.statusSource shouldBe BuildStatusView.SOURCE_MEMORY
        merged.recordDirectory shouldBe "/tmp/record"
        merged.progress?.status shouldBe BuildProgressTracker.STATUS_RUNNING
        merged.progress?.totalEventCount shouldBe 2
        merged.progress?.recentEvents.orEmpty() shouldHaveSize 2
        merged.progress?.recentEvents.orEmpty().map { it.displayName } shouldContain ":app:compileJava"
        merged.progress?.currentOperation shouldBe ":app:compileJava"
    }

    @Test
    fun `merge drops finished tasks from a longer disk running list`() {
        val memory = BuildStatusView.fromRecord(runningRecord("running-merge")).copy(
            progress = progressSnapshot(
                status = BuildProgressTracker.STATUS_RUNNING,
                completedTaskCount = 1,
                runningTaskCount = 1,
                completedTasks = listOf(":app:processResources"),
                runningTasks = listOf(":app:compileJava"),
                totalEventCount = 4,
                currentOperation = ":app:compileJava",
            ),
            progressAvailable = true,
        )
        val disk = diskView(
            buildId = "running-merge",
            status = BuildProgressTracker.STATUS_RUNNING,
            stdout = CapturedStreamSnapshot(text = "", totalChars = 0),
            buildSummary = null,
            recordDirectory = "/tmp/record",
            progress = progressSnapshot(
                status = BuildProgressTracker.STATUS_RUNNING,
                completedTaskCount = 0,
                runningTaskCount = 2,
                completedTasks = emptyList(),
                runningTasks = listOf(":app:processResources", ":app:compileJava"),
                totalEventCount = 8,
                currentOperation = ":app:compileJava",
            ),
        )

        val merged = BuildStatusMerger.merge(memory, disk)

        merged.status shouldBe BuildProgressTracker.STATUS_RUNNING
        merged.progress?.runningTasks shouldBe listOf(":app:compileJava")
        merged.progress?.runningTaskCount shouldBe 1
        merged.progress?.completedTasks shouldBe listOf(":app:processResources")
        merged.progress?.completedTaskCount shouldBe 1
    }

    @Test
    fun `merge keeps a retried test that is running after a recorded failure`() {
        val retrying = "com.example.FlakyTest.failsThenPasses"
        val memory = BuildStatusView.fromRecord(runningRecord("running-merge")).copy(
            progress = progressSnapshot(
                status = BuildProgressTracker.STATUS_RUNNING,
                runningTaskCount = 1,
                runningTasks = listOf(retrying),
                failedTaskCount = 1,
                failedTasks = listOf(retrying),
                totalEventCount = 3,
                currentOperation = retrying,
            ),
            progressAvailable = true,
        )
        val disk = diskView(
            buildId = "running-merge",
            status = BuildProgressTracker.STATUS_RUNNING,
            stdout = CapturedStreamSnapshot(text = "", totalChars = 0),
            buildSummary = null,
            recordDirectory = "/tmp/record",
            progress = progressSnapshot(
                status = BuildProgressTracker.STATUS_RUNNING,
                runningTaskCount = 1,
                runningTasks = listOf(retrying),
                failedTaskCount = 1,
                failedTasks = listOf(retrying),
                totalEventCount = 3,
                currentOperation = retrying,
            ),
        )

        val merged = BuildStatusMerger.merge(memory, disk)

        merged.progress?.runningTasks shouldBe listOf(retrying)
        merged.progress?.runningTaskCount shouldBe 1
        merged.progress?.failedTasks shouldBe listOf(retrying)
    }

    @Test
    fun `merge does not union a finished test back under a disk test key`() {
        val memoryKey = "failsThenPasses()(com.example.FlakyTest)"
        val diskKey = "com.example.FlakyTest.failsThenPasses()"
        val memory = BuildStatusView.fromRecord(runningRecord("running-merge")).copy(
            progress = progressSnapshot(
                status = BuildProgressTracker.STATUS_RUNNING,
                completedTaskCount = 1,
                runningTaskCount = 1,
                completedTasks = listOf(memoryKey),
                runningTasks = listOf(":test"),
                totalEventCount = 4,
            ),
            progressAvailable = true,
        )
        val disk = diskView(
            buildId = "running-merge",
            status = BuildProgressTracker.STATUS_RUNNING,
            stdout = CapturedStreamSnapshot(text = "", totalChars = 0),
            buildSummary = null,
            recordDirectory = "/tmp/record",
            progress = progressSnapshot(
                status = BuildProgressTracker.STATUS_RUNNING,
                runningTaskCount = 2,
                runningTasks = listOf(":test", diskKey),
                totalEventCount = 8,
            ),
        )

        val merged = BuildStatusMerger.merge(memory, disk)

        merged.progress?.runningTasks shouldBe listOf(":test")
        merged.progress?.runningTaskCount shouldBe 1
        merged.progress?.completedTasks shouldBe listOf(memoryKey)
    }

    @Test
    fun `merge keeps a memory retry when disk still records only the failure`() {
        val retrying = "com.example.FlakyTest.failsThenPasses"
        val memory = BuildStatusView.fromRecord(runningRecord("running-merge")).copy(
            progress = progressSnapshot(
                status = BuildProgressTracker.STATUS_RUNNING,
                runningTaskCount = 1,
                runningTasks = listOf(retrying),
                failedTaskCount = 1,
                failedTasks = listOf(retrying),
                totalEventCount = 4,
                currentOperation = retrying,
            ),
            progressAvailable = true,
        )
        val disk = diskView(
            buildId = "running-merge",
            status = BuildProgressTracker.STATUS_RUNNING,
            stdout = CapturedStreamSnapshot(text = "", totalChars = 0),
            buildSummary = null,
            recordDirectory = "/tmp/record",
            progress = progressSnapshot(
                status = BuildProgressTracker.STATUS_RUNNING,
                runningTaskCount = 0,
                runningTasks = emptyList(),
                failedTaskCount = 1,
                failedTasks = listOf(retrying),
                totalEventCount = 7,
                currentOperation = retrying,
            ),
        )

        val merged = BuildStatusMerger.merge(memory, disk)

        merged.progress?.runningTasks shouldBe listOf(retrying)
        merged.progress?.runningTaskCount shouldBe 1
    }

    @Test
    fun `merge does not resurrect a cancelled task from a stale disk running list`() {
        val memory = BuildStatusView.fromRecord(runningRecord("running-merge")).copy(
            progress = progressSnapshot(
                status = BuildProgressTracker.STATUS_RUNNING,
                runningTaskCount = 3,
                runningTasks = listOf(":app:compileJava", ":app:compileTestJava", ":app:classes"),
                totalEventCount = 6,
                recentEvents = listOf(
                    ProgressEventSnapshot(
                        timestamp = "2026-06-14T10:00:30Z",
                        eventType = "TASK_START",
                        displayName = "Task :app:processResources",
                    ),
                    ProgressEventSnapshot(
                        timestamp = "2026-06-14T10:00:40Z",
                        eventType = "TASK_CANCEL",
                        displayName = "Task :app:processResources",
                    ),
                ),
            ),
            progressAvailable = true,
        )
        val disk = diskView(
            buildId = "running-merge",
            status = BuildProgressTracker.STATUS_RUNNING,
            stdout = CapturedStreamSnapshot(text = "", totalChars = 0),
            buildSummary = null,
            recordDirectory = "/tmp/record",
            progress = progressSnapshot(
                status = BuildProgressTracker.STATUS_RUNNING,
                runningTaskCount = 4,
                runningTasks = listOf(
                    ":app:compileJava",
                    ":app:compileTestJava",
                    ":app:classes",
                    ":app:processResources",
                ),
                totalEventCount = 9,
            ),
        )

        val merged = BuildStatusMerger.merge(memory, disk)

        merged.progress?.runningTasks shouldBe listOf(
            ":app:compileJava",
            ":app:compileTestJava",
            ":app:classes",
        )
        merged.progress?.runningTaskCount shouldBe 3
    }

    @Test
    fun `merge unions problems from disk and memory progress`() {
        val memory = failedView(
            buildId = "failed-merge",
            progress = progressSnapshot(
                failedTaskCount = 1,
                failedTasks = listOf(":app:broken"),
                totalEventCount = 3,
                problems = listOf(
                    BuildProblemSnapshot(label = "From memory", details = "memory-only"),
                ),
            ),
        )
        val disk = failedView(
            buildId = "failed-merge",
            progress = progressSnapshot(
                failedTaskCount = 0,
                totalEventCount = 1,
                problems = listOf(
                    BuildProblemSnapshot(label = "From disk", details = "disk-only"),
                ),
            ),
        )

        val merged = BuildStatusMerger.merge(memory, disk)

        merged.progress?.failedTaskCount shouldBe 1
        merged.progress?.failedTasks shouldBe listOf(":app:broken")
        merged.progress?.totalEventCount shouldBe 3
        merged.progress?.problems.orEmpty() shouldHaveSize 2
        merged.progress?.problems?.map { it.label } shouldBe listOf("From memory", "From disk")
    }

    @Test
    fun `merge refreshes failed test order so takeLast keeps the most recent failure`() {
        val initialFailures = (1..11).map { index ->
            failedTestSnapshot(
                className = "com.example.Test$index",
                methodName = "fails$index",
                failureMessage = "first failure $index",
            )
        }
        val memory = failedView(
            buildId = "failed-merge",
            progress = progressSnapshot(
                failedTaskCount = 1,
                totalEventCount = 13,
                failedTests = initialFailures,
            ),
        )
        val disk = failedView(
            buildId = "failed-merge",
            progress = progressSnapshot(
                failedTaskCount = 1,
                totalEventCount = 12,
                failedTests = listOf(initialFailures.first().copy(failureMessage = "latest failure")),
            ),
        )

        val merged = BuildStatusMerger.merge(memory, disk)
        val failedTests = merged.progress?.failedTests.orEmpty()
            .takeLast(ProgressResponseOptions.MAX_RECENT_EVENTS_IN_RESPONSE)

        failedTests.map { it.failureMessage } shouldBe (3..11).map { "first failure $it" } +
            listOf("latest failure")
    }

    @Test
    fun `merge unions solutions when disk and memory share the same problem`() {
        val sharedProblem = BuildProblemSnapshot(
            label = "Compilation failed",
            details = "cannot find symbol",
            solutions = listOf("Fix imports"),
        )
        val memory = failedView(
            buildId = "failed-merge",
            progress = progressSnapshot(
                problems = listOf(sharedProblem),
            ),
        )
        val disk = failedView(
            buildId = "failed-merge",
            progress = progressSnapshot(
                problems = listOf(
                    sharedProblem.copy(solutions = listOf("Add dependency")),
                ),
            ),
        )

        val merged = BuildStatusMerger.merge(memory, disk)

        merged.progress?.problems.orEmpty() shouldHaveSize 1
        merged.progress?.problems?.single()?.solutions shouldBe listOf("Fix imports", "Add dependency")
    }

    @Test
    fun `merge preserves taskPathInferred from memory when disk view omits it`() {
        val memory = BuildStatusView.fromRecord(
            testBuildRecord(
                id = "inferred-test",
                kind = BuildKind.TESTS,
                selection = TestRunSelection.Classes(
                    classes = listOf("com.example.app.FooTest"),
                    taskPath = ":app:test",
                ),
            ).apply { taskPathInferred = true },
        )
        val disk = diskView(
            buildId = memory.buildId,
            status = BuildProgressTracker.STATUS_SUCCEEDED,
            stdout = CapturedStreamSnapshot(text = "", totalChars = 0),
            buildSummary = mapOf("resultLine" to "BUILD SUCCESSFUL"),
            recordDirectory = "/tmp/record",
        )

        val merged = BuildStatusMerger.merge(memory, disk)

        merged.taskPathInferred shouldBe true
        merged.taskPath shouldBe ":app:test"
    }

    private fun recordWithStdout(stdout: String): BuildRecord {
        val streams = CapturingStreams()
        streams.appendStdoutForTests(stdout)
        val tracker = BuildProgressTracker()
        tracker.markStarting("Gradle tasks: build")
        tracker.markFailed("Gradle connection closed")
        return BuildRecord(
            id = "merge-build",
            kind = BuildKind.TASKS,
            tasks = listOf("build"),
            startedAt = java.time.Instant.parse("2026-06-14T10:00:00Z"),
            progressTracker = tracker,
            streams = streams,
            projectDirectory = null,
        ).also {
            it.finishedAt = java.time.Instant.parse("2026-06-14T10:01:00Z")
            it.errorMessage = "Gradle connection closed"
        }
    }

    private fun runningRecord(buildId: String): BuildRecord {
        val tracker = BuildProgressTracker()
        tracker.markStarting("Gradle tasks: build")
        return BuildRecord(
            id = buildId,
            kind = BuildKind.TASKS,
            tasks = listOf("build"),
            startedAt = java.time.Instant.parse("2026-06-14T10:00:00Z"),
            progressTracker = tracker,
            streams = CapturingStreams(),
            projectDirectory = null,
        )
    }

    private fun diskView(
        buildId: String,
        status: String,
        stdout: CapturedStreamSnapshot,
        buildSummary: Map<String, Any?>?,
        recordDirectory: String,
        progress: BuildProgressSnapshot? = null,
    ): BuildStatusView =
        PersistedBuildViewFactory.fromArtifacts(
            buildId,
            PersistedBuildArtifacts(
                recordDir = File(recordDirectory),
                gradleResult = null,
                mcpResult = null,
                stdout = stdout,
                stderr = CapturedStreamSnapshot(text = "", totalChars = 0),
                events = emptyList(),
            ),
        ).copy(
            status = status,
            buildSummary = buildSummary,
            recordDirectory = recordDirectory,
            progress = progress,
            progressAvailable = progress != null,
        )

    private fun failedView(
        buildId: String,
        progress: BuildProgressSnapshot,
    ): BuildStatusView =
        BuildStatusView(
            buildId = buildId,
            kind = "tasks",
            status = BuildProgressTracker.STATUS_FAILED,
            startedAt = TEST_ISO_START,
            finishedAt = TEST_ISO_FINISH,
            tasks = listOf("build"),
            error = "Build failed",
            outcome = "FAILED",
            buildSummary = null,
            progress = progress,
            progressAvailable = true,
            stdout = CapturedStreamSnapshot(text = "", totalChars = 0),
            stderr = CapturedStreamSnapshot(text = "", totalChars = 0),
            statusSource = BuildStatusView.SOURCE_MEMORY,
            recordDirectory = null,
        )

    private fun progressSnapshot(
        status: String = BuildProgressTracker.STATUS_FAILED,
        completedTaskCount: Int = 0,
        runningTaskCount: Int = 0,
        failedTaskCount: Int = 0,
        completedTasks: List<String> = emptyList(),
        runningTasks: List<String> = emptyList(),
        failedTasks: List<String> = emptyList(),
        totalEventCount: Int = 0,
        problems: List<BuildProblemSnapshot> = emptyList(),
        failedTests: List<FailedTestSnapshot> = emptyList(),
        recentEvents: List<ProgressEventSnapshot> = emptyList(),
        currentOperation: String? = null,
    ): BuildProgressSnapshot =
        BuildProgressSnapshot(
            status = status,
            currentOperation = currentOperation,
            completedTaskCount = completedTaskCount,
            runningTaskCount = runningTaskCount,
            failedTaskCount = failedTaskCount,
            completedTasks = completedTasks,
            runningTasks = runningTasks,
            failedTasks = failedTasks,
            recentEvents = recentEvents,
            totalEventCount = totalEventCount,
            problems = problems,
            failedTests = failedTests,
        )
}
