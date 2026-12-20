package com.example.gradle.mcp.build.persistence

import com.example.gradle.mcp.build.BuildOutputParser
import com.example.gradle.mcp.build.BuildProgressSnapshot
import com.example.gradle.mcp.build.BuildProgressTracker
import com.example.gradle.mcp.build.BuildFailureClassifier
import com.example.gradle.mcp.build.BuildStatusView
import com.example.gradle.mcp.build.FailedTestSnapshots
import com.example.gradle.mcp.build.FailureKind
import com.example.gradle.mcp.build.TaskExecutionPlanParser
import com.example.gradle.mcp.protocol.ProblemsSerializer

internal object PersistedBuildViewFactory {
    fun fromArtifacts(
        buildId: String,
        artifacts: PersistedBuildArtifacts,
    ): BuildStatusView {
        val events = artifacts.events
        val resolved = BuildPersistenceContract.resolve(
            artifacts.gradleResult,
            artifacts.mcpResult,
            events,
            artifacts.eventsLastModified,
            artifacts.stdout.text,
            artifacts.stderr.text,
        )
        val status = resolved.status
        val terminalSource = resolved.terminalSource
        val isRunning = status == BuildProgressTracker.STATUS_RUNNING
        val progressFromEvents = when {
            isRunning && DiskBuildProgress.hasActionableProgress(events) -> {
                diskProgressFromEvents(artifacts, events, status)
            }
            !isRunning &&
                terminalSource == BuildPersistenceContract.TerminalStatusSource.GRADLE &&
                status == BuildProgressTracker.STATUS_FAILED &&
                DiskBuildProgress.hasActionableProgress(events) -> {
                diskProgressFromEvents(artifacts, events, status)
            }
            else -> {
                null
            }
        }
        val progressFromMcp = if (!isRunning && terminalSource == BuildPersistenceContract.TerminalStatusSource.MCP) {
            artifacts.mcpResult?.let { mcp ->
                BuildProgressSnapshot(
                    status = status,
                    currentOperation = null,
                    completedTaskCount = 0,
                    runningTaskCount = 0,
                    failedTaskCount = mcp.failedTaskCount,
                    failedGradleTaskCount = mcp.failedGradleTaskCount,
                    failedTestCount = mcp.failedTestCount,
                    completedTasks = emptyList(),
                    runningTasks = emptyList(),
                    failedTasks = mcp.failedTasks,
                    failedGradleTasks = mcp.failedGradleTasks,
                    failedTestNames = mcp.failedTestNames,
                    recentEvents = emptyList(),
                    totalEventCount = 0,
                    problems = mcp.problems,
                    failedTests = mcp.testFailures,
                    flakyTests = mcp.flakyTests,
                )
            }
        } else {
            null
        }
        val progress = mergePersistedTestOutcomes(
            progress = attachPersistedProblems(
                progress = progressFromEvents
                    ?: mergeEventDerivedProgress(progressFromMcp, artifacts, events, status),
                artifacts = artifacts,
                gradleFailures = artifacts.gradleFailures,
                mcpResult = artifacts.mcpResult,
                status = status,
                isRunning = isRunning,
            ),
            gradleFailures = artifacts.gradleFailures,
            mcpResult = artifacts.mcpResult,
            status = status,
            isRunning = isRunning,
        )
        val progressAvailable = progress != null
        val rawError = BuildPersistenceContract.resolveError(
            artifacts.gradleResult,
            artifacts.mcpResult,
            terminalSource,
        )
        val classified = BuildFailureClassifier.classify(
            status = status,
            kind = artifacts.mcpResult?.kind,
            error = rawError,
            progress = progress,
            stdout = artifacts.stdout.text,
        )

        return BuildStatusView(
            buildId = buildId,
            kind = artifacts.mcpResult?.kind,
            status = status,
            startedAt = artifacts.mcpResult?.startedAt ?: artifacts.gradleResult?.startedAt,
            finishedAt = if (isRunning) {
                artifacts.gradleResult?.finishedAt
            } else {
                artifacts.gradleResult?.finishedAt ?: artifacts.mcpResult?.finishedAt
            },
            tasks = artifacts.mcpResult?.tasks?.takeIf { it.isNotEmpty() }
                ?: artifacts.gradleResult?.taskNames.orEmpty(),
            selection = artifacts.mcpResult?.selection,
            taskPathInferred = artifacts.mcpResult?.taskPathInferred ?: false,
            error = classified.error,
            failureKind = classified.failureKind
                ?: artifacts.mcpResult?.failureKind?.let { runCatching { FailureKind.valueOf(it) }.getOrNull() },
            outcome = BuildOutputParser.outcomeFromStatus(status),
            buildSummary = if (!isRunning) {
                BuildPersistenceContract.terminalBuildSummary(artifacts, terminalSource, status)
            } else {
                null
            },
            taskPlan = if (artifacts.mcpResult?.kind == "plan" && !isRunning) {
                TaskExecutionPlanParser.toResponseMap(
                    TaskExecutionPlanParser.parse(artifacts.stdout.text),
                )
            } else {
                null
            },
            progress = progress,
            progressAvailable = progressAvailable,
            stdout = artifacts.stdout,
            stderr = artifacts.stderr,
            statusSource = BuildStatusView.SOURCE_DISK,
            recordDirectory = artifacts.recordDir.absolutePath,
            possiblyOrphaned = BuildPersistenceContract.isPossiblyOrphaned(
                status = status,
                events = events,
                eventsLastModified = artifacts.eventsLastModified,
                startedAt = artifacts.mcpResult?.startedAt ?: artifacts.gradleResult?.startedAt,
            ),
        )
    }

    private fun attachPersistedProblems(
        progress: BuildProgressSnapshot?,
        artifacts: PersistedBuildArtifacts,
        gradleFailures: GradleBuildFailures?,
        mcpResult: McpBuildResult?,
        status: String,
        isRunning: Boolean,
    ): BuildProgressSnapshot? {
        val persistedProblems = ProblemsSerializer.mergedDistinct(
            ProblemsSerializer.mergedDistinct(
                gradleFailures?.problems.orEmpty(),
                mcpResult?.problems.orEmpty(),
            ),
            GradleProblemsReportReader.problemsForFailedCompile(artifacts, status, isRunning),
        ).ifEmpty {
            if (progress?.problems.isNullOrEmpty() && (status == "failed" || isRunning)) {
                GradleProblemsReportReader.compileFailureProblems(artifacts.events)
            } else {
                emptyList()
            }
        }
        if (persistedProblems.isEmpty()) {
            return progress
        }
        if (progress != null) {
            val mergedProblems = progress.problems.toMutableList()
            ProblemsSerializer.mergeDistinct(mergedProblems, persistedProblems)
            return if (mergedProblems == progress.problems) {
                progress
            } else {
                progress.copy(problems = mergedProblems)
            }
        }
        if (isRunning) {
            return null
        }
        val failedTests = FailedTestSnapshots.mergeOutcomes(
            failedLists = listOf(
                gradleFailures?.testFailures.orEmpty(),
                mcpResult?.testFailures.orEmpty(),
            ),
            flakyLists = listOf(
                gradleFailures?.flakyTests.orEmpty(),
                mcpResult?.flakyTests.orEmpty(),
            ),
        )
        return BuildProgressSnapshot(
            status = status,
            currentOperation = null,
            completedTaskCount = 0,
            runningTaskCount = 0,
            failedTaskCount = mcpResult?.failedTaskCount ?: 0,
            failedGradleTaskCount = mcpResult?.failedGradleTaskCount ?: 0,
            failedTestCount = failedTests.failedTests.size,
            completedTasks = emptyList(),
            runningTasks = emptyList(),
            failedTasks = mcpResult?.failedTasks.orEmpty(),
            failedGradleTasks = mcpResult?.failedGradleTasks.orEmpty(),
            failedTestNames = FailedTestSnapshots.qualifiedNames(failedTests.failedTests),
            recentEvents = emptyList(),
            totalEventCount = 0,
            problems = persistedProblems,
            failedTests = failedTests.failedTests,
            flakyTests = failedTests.flakyTests,
        )
    }

    private fun diskProgressFromEvents(
        artifacts: PersistedBuildArtifacts,
        events: List<DiskBuildEvent>,
        status: String,
    ): BuildProgressSnapshot =
        DiskBuildProgress.snapshotFromEvents(
            events = events,
            status = status,
            currentOperation = artifacts.gradleResult?.taskNames?.let { names ->
                if (names.isEmpty()) null else "Gradle tasks: ${names.joinToString()}"
            },
        )

    private fun mergeEventDerivedProgress(
        base: BuildProgressSnapshot?,
        artifacts: PersistedBuildArtifacts,
        events: List<DiskBuildEvent>,
        status: String,
    ): BuildProgressSnapshot? {
        if (!DiskBuildProgress.hasActionableProgress(events)) {
            return base
        }
        val fromEvents = diskProgressFromEvents(artifacts, events, status)
        if (base == null) {
            return fromEvents
        }
        val outcomes = FailedTestSnapshots.mergeOutcomes(
            failedLists = listOf(base.failedTests, fromEvents.failedTests),
            flakyLists = listOf(base.flakyTests, fromEvents.flakyTests),
        )
        return base.copy(
            completedTaskCount = maxOf(base.completedTaskCount, fromEvents.completedTaskCount),
            runningTaskCount = fromEvents.runningTaskCount,
            failedTaskCount = maxOf(base.failedTaskCount, fromEvents.failedTaskCount),
            failedGradleTaskCount = maxOf(base.failedGradleTaskCount, fromEvents.failedGradleTaskCount),
            failedTestCount = outcomes.failedTests.size,
            completedTasks = fromEvents.completedTasks.ifEmpty { base.completedTasks },
            runningTasks = fromEvents.runningTasks,
            failedTasks = if (base.failedTasks.isNotEmpty()) base.failedTasks else fromEvents.failedTasks,
            failedGradleTasks = if (base.failedGradleTasks.isNotEmpty()) {
                base.failedGradleTasks
            } else {
                fromEvents.failedGradleTasks
            },
            failedTestNames = FailedTestSnapshots.qualifiedNames(outcomes.failedTests),
            recentEvents = fromEvents.recentEvents,
            totalEventCount = maxOf(base.totalEventCount, fromEvents.totalEventCount),
            problems = ProblemsSerializer.mergedDistinct(base.problems, fromEvents.problems),
            failedTests = outcomes.failedTests,
            flakyTests = outcomes.flakyTests,
        )
    }

    /**
     * Gradle-terminal progress is built from `events.ndjson`, which older recorders wrote
     * without `failureType`. `gradle-failures.json` and `mcp-result.json` already have the
     * Tooling API classification. Merge so a missing event field does not drop it.
     */
    private fun mergePersistedTestOutcomes(
        progress: BuildProgressSnapshot?,
        gradleFailures: GradleBuildFailures?,
        mcpResult: McpBuildResult?,
        status: String,
        isRunning: Boolean,
    ): BuildProgressSnapshot? {
        val persistedFailed = gradleFailures?.testFailures.orEmpty() + mcpResult?.testFailures.orEmpty()
        val persistedFlaky = gradleFailures?.flakyTests.orEmpty() + mcpResult?.flakyTests.orEmpty()
        if (persistedFailed.isEmpty() && persistedFlaky.isEmpty()) {
            return progress
        }
        if (progress == null) {
            if (isRunning) {
                return null
            }
            val outcomes = FailedTestSnapshots.mergeOutcomes(
                failedLists = listOf(
                    gradleFailures?.testFailures.orEmpty(),
                    mcpResult?.testFailures.orEmpty(),
                ),
                flakyLists = listOf(
                    gradleFailures?.flakyTests.orEmpty(),
                    mcpResult?.flakyTests.orEmpty(),
                ),
            )
            return BuildProgressSnapshot(
                status = status,
                currentOperation = null,
                completedTaskCount = 0,
                runningTaskCount = 0,
                failedTaskCount = mcpResult?.failedTaskCount ?: 0,
                failedGradleTaskCount = mcpResult?.failedGradleTaskCount ?: 0,
                failedTestCount = outcomes.failedTests.size,
                completedTasks = emptyList(),
                runningTasks = emptyList(),
                failedTasks = mcpResult?.failedTasks.orEmpty(),
                failedGradleTasks = mcpResult?.failedGradleTasks.orEmpty(),
                failedTestNames = FailedTestSnapshots.qualifiedNames(outcomes.failedTests),
                recentEvents = emptyList(),
                totalEventCount = 0,
                problems = ProblemsSerializer.mergedDistinct(
                    gradleFailures?.problems.orEmpty(),
                    mcpResult?.problems.orEmpty(),
                ),
                failedTests = outcomes.failedTests,
                flakyTests = outcomes.flakyTests,
            )
        }
        val outcomes = FailedTestSnapshots.mergeOutcomes(
            failedLists = listOf(
                mcpResult?.testFailures.orEmpty(),
                gradleFailures?.testFailures.orEmpty(),
                progress.failedTests,
            ),
            flakyLists = listOf(
                mcpResult?.flakyTests.orEmpty(),
                gradleFailures?.flakyTests.orEmpty(),
                progress.flakyTests,
            ),
        )
        if (outcomes.failedTests == progress.failedTests && outcomes.flakyTests == progress.flakyTests) {
            return progress
        }
        return progress.copy(
            failedTests = outcomes.failedTests,
            flakyTests = outcomes.flakyTests,
            failedTestCount = outcomes.failedTests.size,
            failedTestNames = FailedTestSnapshots.qualifiedNames(outcomes.failedTests),
        )
    }
}
