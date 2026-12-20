package com.example.gradle.mcp.build.persistence

import com.example.gradle.mcp.build.BuildProblemSnapshot
import com.example.gradle.mcp.build.BuildProgressTracker
import com.example.gradle.mcp.build.CapturedStreamSnapshot
import com.example.gradle.mcp.build.FailedTestSnapshot
import com.example.gradle.mcp.build.ProblemLocationSnapshot
import com.example.gradle.mcp.build.ProgressEventTypes
import com.example.gradle.mcp.build.TestProgressDetailsSnapshot
import com.example.gradle.mcp.protocol.ProblemsSerializer
import com.example.gradle.mcp.protocol.encodeMcpJson
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.charset.StandardCharsets
import java.time.Instant

class PersistedBuildViewFactoryTest {

    @Test
    fun `synthesizes progress when only gradle-failures records flaky tests on succeeded build`(
        @TempDir tempDir: File,
    ) {
        val flaky = FailedTestSnapshot(
            className = "com.example.RetryTest",
            methodName = "flakyMethod",
            displayName = "Test flakyMethod()(com.example.RetryTest)",
            failureMessage = "transient timeout",
            exceptionType = "org.opentest4j.AssertionFailedError",
            failureType = "assertion",
            taskPath = ":test",
        )
        val artifacts = PersistedBuildArtifacts(
            recordDir = tempDir,
            gradleResult = GradleBuildResult(
                buildId = "build-flaky-only",
                status = BuildProgressTracker.STATUS_SUCCEEDED,
                startedAt = "2026-06-14T10:00:00Z",
                finishedAt = "2026-06-14T10:00:05Z",
                taskNames = listOf(":test"),
            ),
            gradleFailures = GradleBuildFailures(flakyTests = listOf(flaky)),
            mcpResult = null,
            stdout = CapturedStreamSnapshot("BUILD SUCCESSFUL in 5s\n", 23),
            stderr = CapturedStreamSnapshot("", 0),
            events = emptyList(),
        )

        val view = PersistedBuildViewFactory.fromArtifacts("build-flaky-only", artifacts)

        view.status shouldBe BuildProgressTracker.STATUS_SUCCEEDED
        view.progressAvailable shouldBe true
        val progress = view.progress.shouldNotBeNull()
        progress.failedTests.shouldBeEmpty()
        progress.failedTestCount shouldBe 0
        progress.flakyTests.map { it.methodName } shouldContainExactly listOf("flakyMethod")
        progress.flakyTests.single().failureMessage shouldBe "transient timeout"
    }

    @Test
    fun `flaky outcome in gradle-failures supersedes earlier test failure in events`(
        @TempDir tempDir: File,
    ) {
        val failureEvent = DiskBuildEvent(
            timestamp = "2026-06-14T10:00:01Z",
            eventType = ProgressEventTypes.TEST_FAIL,
            displayName = "Test flakyMethod()(com.example.RetryTest)",
            outcome = "first attempt failed",
            testDetails = TestProgressDetailsSnapshot(
                className = "com.example.RetryTest",
                methodName = "flakyMethod",
                failureMessage = "first attempt failed",
                taskPath = ":test",
            ),
        )
        val flaky = FailedTestSnapshot(
            className = "com.example.RetryTest",
            methodName = "flakyMethod",
            displayName = "Test flakyMethod()(com.example.RetryTest)",
            failureType = "assertion",
            taskPath = ":test",
        )
        val artifacts = PersistedBuildArtifacts(
            recordDir = tempDir,
            gradleResult = GradleBuildResult(
                buildId = "build-flaky-supersedes",
                status = BuildProgressTracker.STATUS_FAILED,
                startedAt = "2026-06-14T10:00:00Z",
                finishedAt = "2026-06-14T10:00:05Z",
                taskNames = listOf(":test", ":check"),
                failure = "Execution failed for task ':check'.",
            ),
            gradleFailures = GradleBuildFailures(flakyTests = listOf(flaky)),
            mcpResult = null,
            stdout = CapturedStreamSnapshot("BUILD FAILED in 5s\n", 17),
            stderr = CapturedStreamSnapshot("", 0),
            events = listOf(failureEvent),
        )

        val view = PersistedBuildViewFactory.fromArtifacts("build-flaky-supersedes", artifacts)

        val progress = view.progress.shouldNotBeNull()
        progress.failedTests.shouldBeEmpty()
        progress.failedTestCount shouldBe 0
        progress.failedTestNames.shouldBeEmpty()
        progress.flakyTests.shouldHaveSize(1)
        progress.flakyTests.single().failureMessage shouldBe "first attempt failed"
        progress.flakyTests.single().failureType shouldBe "assertion"
    }

    @Test
    fun `reclaims stale gradle running status and merges event progress into mcp terminal view`(
        @TempDir tempDir: File,
    ) {
        val staleFinishedAt = Instant.now().minusSeconds(120)
        val staleStartedAt = staleFinishedAt.minusSeconds(10)
        val preFinalizeEventAt = staleFinishedAt.minusSeconds(5)
        val mcpProblem = BuildProblemSnapshot(label = "MCP recorded problem")
        val eventProblem = BuildProblemSnapshot(label = "Event recorded problem")
        val artifacts = PersistedBuildArtifacts(
            recordDir = tempDir,
            gradleResult = GradleBuildResult(
                buildId = "build-stale-running",
                status = BuildProgressTracker.STATUS_RUNNING,
                startedAt = staleStartedAt.toString(),
                taskNames = listOf(":compileKotlin"),
            ),
            gradleFailures = null,
            mcpResult = McpBuildResult(
                buildId = "build-stale-running",
                kind = "tasks",
                tasks = listOf(":compileKotlin"),
                testClasses = emptyList(),
                projectDirectory = tempDir.absolutePath,
                startedAt = staleStartedAt.toString(),
                finishedAt = staleFinishedAt.toString(),
                status = BuildProgressTracker.STATUS_FAILED,
                outcome = "failed",
                error = "Execution failed for task ':compileKotlin'.",
                failedTaskCount = 1,
                failedTasks = listOf(":compileKotlin"),
                failedGradleTaskCount = 1,
                failedGradleTasks = listOf(":compileKotlin"),
                problems = listOf(mcpProblem),
            ),
            stdout = CapturedStreamSnapshot("BUILD FAILED\n", 13),
            stderr = CapturedStreamSnapshot("", 0),
            events = listOf(
                DiskBuildEvent(
                    timestamp = preFinalizeEventAt.toString(),
                    eventType = ProgressEventTypes.TASK_SUCCESS,
                    displayName = "Task :processResources",
                ),
                DiskBuildEvent(
                    timestamp = preFinalizeEventAt.toString(),
                    eventType = ProgressEventTypes.PROBLEM,
                    displayName = "Problem",
                    problem = eventProblem,
                ),
            ),
            eventsLastModified = preFinalizeEventAt,
        )

        val view = PersistedBuildViewFactory.fromArtifacts("build-stale-running", artifacts)

        view.status shouldBe BuildProgressTracker.STATUS_FAILED
        view.possiblyOrphaned shouldBe false
        val progress = view.progress.shouldNotBeNull()
        progress.completedTasks shouldContainExactly listOf(":processResources")
        progress.failedGradleTasks shouldContainExactly listOf(":compileKotlin")
        progress.problems.map { it.label } shouldContainExactly listOf(
            "MCP recorded problem",
            "Event recorded problem",
        )
    }

    @Test
    fun `mergeRecoveredProblemsIntoFailures replaces covered compiler line and preserves flaky tests`(
        @TempDir recordDir: File,
    ) {
        val store = BuildRecordStore()
        val bareCompilerLine = BuildProblemSnapshot(
            label = ProblemsSerializer.COMPILER_MESSAGE_LABEL,
            details = "e: file:///src/App.kt:12:5 Unresolved reference 'missingSymbol'",
        )
        val existingFlaky = FailedTestSnapshot(
            className = "com.example.FlakyTest",
            methodName = "retriesOnce",
            displayName = "retriesOnce()",
            failureMessage = "transient",
        )
        val failuresFile = File(recordDir, McpBuildRecordPaths.GRADLE_FAILURES_FILE)
        failuresFile.writeText(
            encodeMcpJson(
                GradleBuildFailures(
                    problems = listOf(bareCompilerLine),
                    flakyTests = listOf(existingFlaky),
                ),
            ),
            StandardCharsets.UTF_8,
        )
        val reportDiagnostic = BuildProblemSnapshot(
            label = "Unresolved reference",
            details = "Unresolved reference 'missingSymbol'",
            severity = "error",
            originLocations = listOf(ProblemLocationSnapshot(path = "/src/App.kt", line = 12, column = 5)),
        )

        val updated = store.mergeRecoveredProblemsIntoFailures(recordDir, listOf(reportDiagnostic))

        updated.problems.map { it.label } shouldContainExactly listOf("Unresolved reference")
        updated.flakyTests shouldContainExactly listOf(existingFlaky)

        val lastModifiedBefore = failuresFile.lastModified()
        val idempotent = store.mergeRecoveredProblemsIntoFailures(recordDir, listOf(reportDiagnostic))
        idempotent.problems.map { it.label } shouldContainExactly listOf("Unresolved reference")
        failuresFile.lastModified() shouldBe lastModifiedBefore
    }
}
