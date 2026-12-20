package com.example.gradle.mcp.protocol

import com.example.gradle.mcp.build.BuildProblemSnapshot
import com.example.gradle.mcp.build.BuildProgressSnapshot
import com.example.gradle.mcp.build.BuildProgressTracker
import com.example.gradle.mcp.build.BuildStatusView
import com.example.gradle.mcp.build.FailedTestSnapshot
import com.example.gradle.mcp.build.FailedTestSnapshots
import com.example.gradle.mcp.build.TestProgressDetailsSnapshot
import com.example.gradle.mcp.build.TestTimingSnapshot

internal fun optionalProgressFields(
    progressOptions: ProgressResponseOptions,
    snapshot: BuildProgressSnapshot,
    statusSource: String = BuildStatusView.SOURCE_MEMORY,
): Map<String, Any?> =
    buildMap {
        if (progressOptions.includeProgress) {
            val includeDownloads =
                progressOptions.includeDownloads && statusSource == BuildStatusView.SOURCE_MEMORY
            put("progress", snapshot.toResponseMap(progressOptions, includeDownloads))
        }
        if (progressOptions.includeProblems &&
            snapshot.status != BuildProgressTracker.STATUS_FAILED &&
            snapshot.liveProblems.isNotEmpty()
        ) {
            put("liveProblems", cappedLiveProblemResponse(snapshot.liveProblems))
        }
    }

internal fun testTimingResponseFields(timings: TestTimingSnapshot?): Map<String, Any?> {
    val capture = timings ?: TestTimingSnapshot.UNAVAILABLE_SNAPSHOT
    return mapOf(
        "testTimings" to capture.entries.map { it.toResponseMap() },
        "testTimingsTruncated" to capture.truncated,
        "testTimingsAvailability" to capture.availability,
    )
}

internal fun optionalDownloadFields(
    progressOptions: ProgressResponseOptions,
    snapshot: BuildProgressSnapshot,
    statusSource: String,
): Map<String, Any?> =
    buildMap {
        if (
            progressOptions.includeDownloads &&
            !progressOptions.includeProgress &&
            statusSource == BuildStatusView.SOURCE_MEMORY
        ) {
            putAll(snapshot.downloadResponseFields())
        }
    }

internal fun terminalFailureFields(
    snapshot: BuildProgressSnapshot,
    progressOptions: ProgressResponseOptions,
): Map<String, Any?> =
    if (snapshot.status == BuildProgressTracker.STATUS_RUNNING ||
        snapshot.status == BuildProgressTracker.STATUS_QUEUED
    ) {
        emptyMap()
    } else {
        buildMap {
            put("failedTaskCount", snapshot.failedTaskCount)
            put("failedTasks", snapshot.failedTasks)
            put("failedGradleTaskCount", snapshot.failedGradleTaskCount)
            put("failedGradleTasks", snapshot.failedGradleTasks)
            if (snapshot.failedTestCount > 0) {
                put("failedTestCount", snapshot.failedTestCount)
                put("failedTestNames", snapshot.failedTestNames)
            }
            val flakyTests = FailedTestSnapshots.testFailureMaps(
                snapshot.flakyTests,
                progressOptions.maxFailureMessageChars,
            )
            if (flakyTests.isNotEmpty()) {
                put("flakyTestCount", flakyTests.size)
                put("flakyTests", flakyTests)
            }
            val problems = ProblemsSerializer.mergedDistinct(snapshot.problems, snapshot.liveProblems)
            if (snapshot.status == BuildProgressTracker.STATUS_FAILED && problems.isNotEmpty()) {
                put("problems", cappedTerminalProblemResponse(problems))
            }
            if (progressOptions.includeTestDetails && shouldIncludeFailedTests(snapshot)) {
                val failedTests = snapshot.failedTests
                    .takeLast(ProgressResponseOptions.MAX_RECENT_EVENTS_IN_RESPONSE)
                    .map { it.toResponseMap(progressOptions.maxFailureMessageChars) }
                if (failedTests.isNotEmpty()) {
                    put("failedTests", failedTests)
                }
            }
            val testFailures = FailedTestSnapshots.testFailureMaps(
                snapshot.failedTests,
                progressOptions.maxFailureMessageChars,
            )
            if (snapshot.status == BuildProgressTracker.STATUS_FAILED && testFailures.isNotEmpty()) {
                put("testFailures", testFailures)
            }
        }
    }

private fun cappedLiveProblemResponse(problems: List<BuildProblemSnapshot>): List<Map<String, Any?>> =
    ProblemsSerializer.toResponseMaps(
        problems.takeLast(ProgressResponseOptions.MAX_PROBLEMS_IN_RESPONSE),
    )

private fun cappedTerminalProblemResponse(problems: List<BuildProblemSnapshot>): List<Map<String, Any?>> =
    ProblemsSerializer.toResponseMaps(capTerminalProblems(problems))

internal fun capTerminalProblems(problems: List<BuildProblemSnapshot>): List<BuildProblemSnapshot> {
    val max = ProgressResponseOptions.MAX_PROBLEMS_IN_RESPONSE
    if (problems.size <= max) {
        return problems
    }
    val errors = problems.filter { it.severity == "error" }
    val nonErrors = problems.filter { it.severity != "error" }
    return if (errors.size >= max) {
        errors.take(max)
    } else {
        errors + nonErrors.takeLast(max - errors.size)
    }
}

private fun shouldIncludeFailedTests(snapshot: BuildProgressSnapshot): Boolean =
    snapshot.failedTests.isNotEmpty() &&
        (snapshot.status == BuildProgressTracker.STATUS_FAILED ||
            snapshot.status == BuildProgressTracker.STATUS_CANCELLED)

internal fun BuildProgressSnapshot.toResponseMap(
    progressOptions: ProgressResponseOptions,
    includeDownloads: Boolean = false,
): Map<String, Any?> =
    buildMap {
        put("status", status)
        put("currentOperation", currentOperation)
        put("completedTaskCount", completedTaskCount)
        put("runningTaskCount", runningTaskCount)
        put("failedTaskCount", failedTaskCount)
        put("completedTasks", completedTasks.takeLast(ProgressResponseOptions.MAX_COMPLETED_TASKS_IN_RESPONSE))
        put("runningTasks", runningTasks)
        put("failedTasks", failedTasks)
        put(
            "recentEvents",
            recentEvents
                .takeLast(ProgressResponseOptions.MAX_RECENT_EVENTS_IN_RESPONSE)
                .map { event ->
                    buildMap<String, Any?> {
                        put("timestamp", event.timestamp)
                        put("eventType", event.eventType)
                        put("displayName", event.displayName)
                        put("outcome", event.outcome)
                        if (progressOptions.includeTestDetails) {
                            event.testDetails?.let { details ->
                                put("test", details.toResponseMap(progressOptions.maxFailureMessageChars))
                            }
                        }
                    }
                },
        )
        put("totalEventCount", totalEventCount)
        if (includeDownloads) {
            putAll(downloadResponseFields())
        }
    }

internal fun BuildProgressSnapshot.downloadResponseFields(): Map<String, Any?> =
    mapOf(
        "activeDownloadCount" to activeDownloadCount,
        "recentDownloads" to recentDownloads
            .takeLast(ProgressResponseOptions.MAX_RECENT_DOWNLOADS_IN_RESPONSE)
            .map { download ->
                buildMap<String, Any?> {
                    put("uri", download.uri)
                    put("status", download.status)
                    download.displayName?.let { put("displayName", it) }
                    download.bytesDownloaded?.let { put("bytesDownloaded", it) }
                }
            },
    )

private fun TestProgressDetailsSnapshot.toResponseMap(
    maxMessageChars: Int? = null,
): Map<String, Any?> =
    buildMap {
        className?.let { put("className", it) }
        methodName?.let { put("methodName", it) }
        sourceType?.let { put("sourceType", it) }
        sourcePath?.let { put("sourcePath", it) }
        sourceLine?.let { put("sourceLine", it) }
        sourceColumn?.let { put("sourceColumn", it) }
        failureMessage?.let { message ->
            val (capped, truncated) = truncateResponseText(message, maxMessageChars)
            put("failureMessage", capped)
            if (truncated) put("failureMessageTruncated", true)
        }
        failureType?.let { put("failureType", it) }
        taskPath?.let { put("taskPath", it) }
    }

private fun FailedTestSnapshot.toResponseMap(
    maxMessageChars: Int? = null,
): Map<String, Any?> =
    buildMap {
        put("displayName", displayName)
        className?.let { put("className", it) }
        methodName?.let { put("methodName", it) }
        failureMessage?.let { message ->
            val (capped, truncated) = truncateResponseText(message, maxMessageChars)
            put("failureMessage", capped)
            if (truncated) put("failureMessageTruncated", true)
        }
        failureType?.let { put("failureType", it) }
        taskPath?.let { put("taskPath", it) }
    }

/**
 * Caps a response text field at [maxChars]; the second element reports whether
 * the text was cut so callers can mark the entry as truncated.
 */
internal fun truncateResponseText(text: String, maxChars: Int?): Pair<String, Boolean> =
    if (maxChars == null || text.length <= maxChars) {
        text to false
    } else {
        text.take(maxChars) to true
    }
