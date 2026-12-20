package com.example.gradle.mcp.build.persistence

import com.example.gradle.mcp.build.BuildProblemSnapshot
import com.example.gradle.mcp.build.BuildProgressSnapshot
import com.example.gradle.mcp.build.BuildProgressTracker
import com.example.gradle.mcp.build.FailedTestSnapshots
import com.example.gradle.mcp.build.ProgressEventAccumulator
import com.example.gradle.mcp.build.ProgressEventSnapshot
import com.example.gradle.mcp.build.ProgressEventTypes
import com.example.gradle.mcp.build.TestProgressDetailsSnapshot
import com.example.gradle.mcp.protocol.ProblemsSerializer

data class DiskBuildEvent(
    val timestamp: String,
    val eventType: String,
    val displayName: String,
    val outcome: String? = null,
    val testDetails: TestProgressDetailsSnapshot? = null,
    val problem: BuildProblemSnapshot? = null,
) {
    fun toProgressEvent(): ProgressEventSnapshot =
        ProgressEventSnapshot(
            timestamp = timestamp,
            eventType = eventType,
            displayName = displayName,
            outcome = outcome,
            testDetails = testDetails,
        )
}

internal object DiskBuildProgress {
    fun snapshotFromEvents(
        events: List<DiskBuildEvent>,
        status: String,
        currentOperation: String?,
    ): BuildProgressSnapshot {
        val accumulator = ProgressEventAccumulator()
        val recentEvents = events.map { it.toProgressEvent() }
        for (event in recentEvents) {
            accumulator.apply(
                event.eventType,
                event.displayName,
                recordTestFailure = event.eventType != ProgressEventTypes.TEST_FAIL ||
                    FailedTestSnapshots.isReportableFailure(event.toFailedTestSnapshot()),
                taskPath = event.testDetails?.taskPath,
            )
        }
        val outcomes = FailedTestSnapshots.foldOutcomes(recentEvents)
        val problems = mutableListOf<BuildProblemSnapshot>()
        for (event in events) {
            event.problem?.let { ProblemsSerializer.mergeDistinct(problems, listOf(it)) }
        }
        if (isTerminalStatus(status)) {
            accumulator.clearRunning()
        }
        return accumulator.snapshot(
            status = status,
            currentOperation = currentOperation,
            recentEvents = recentEvents,
            totalEventCount = recentEvents.size,
            problems = problems,
            failedTests = outcomes.failedTests,
            flakyTests = outcomes.flakyTests,
        )
    }

    fun hasActionableProgress(events: List<DiskBuildEvent>): Boolean =
        events.any { event -> event.eventType !in ProgressEventTypes.NON_ACTIONABLE }

    private fun isTerminalStatus(status: String): Boolean =
        status == BuildProgressTracker.STATUS_SUCCEEDED ||
            status == BuildProgressTracker.STATUS_FAILED ||
            status == BuildProgressTracker.STATUS_CANCELLED
}
