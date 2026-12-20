package com.example.gradle.mcp.build

import com.example.gradle.mcp.protocol.truncateResponseText
import kotlinx.serialization.Serializable

data class TestProgressDetailsSnapshot(
    val className: String? = null,
    val methodName: String? = null,
    val sourceType: String? = null,
    val sourcePath: String? = null,
    val sourceLine: Int? = null,
    val sourceColumn: Int? = null,
    val failureMessage: String? = null,
    val exceptionType: String? = null,
    val failureType: String? = null,
    val taskPath: String? = null,
)

@Serializable
data class FailedTestSnapshot(
    val className: String? = null,
    val methodName: String? = null,
    val displayName: String,
    val failureMessage: String? = null,
    val exceptionType: String? = null,
    val failureType: String? = null,
    val sourceFile: String? = null,
    val line: Int? = null,
    val taskPath: String? = null,
) {
    fun qualifiedName(): String? {
        val base = when {
            className != null && methodName != null -> "$className.$methodName"
            className != null -> className
            methodName != null -> methodName
            else -> null
        } ?: return null
        // The same test can fail in two Gradle tasks; the task path prefix
        // keeps failedTestNames entries unique in that case.
        return if (taskPath.isNullOrBlank()) base else "$taskPath $base"
    }

    fun toTestFailureMap(maxMessageChars: Int? = null): Map<String, Any?> =
        buildMap {
            className?.let { put("className", it) }
            methodName?.let { put("methodName", it) }
            exceptionType?.let { put("exceptionType", it) }
            failureType?.let { put("failureType", it) }
            failureMessage?.let { message ->
                val (capped, truncated) = truncateResponseText(message, maxMessageChars)
                put("message", capped)
                if (truncated) put("messageTruncated", true)
            }
            sourceFile?.let { put("sourceFile", it) }
            line?.let { put("line", it) }
            taskPath?.let { put("taskPath", it) }
        }
}

data class ProgressEventSnapshot(
    val timestamp: String,
    val eventType: String,
    val displayName: String,
    val outcome: String? = null,
    val testDetails: TestProgressDetailsSnapshot? = null,
) {
    fun toFailedTestSnapshot(): FailedTestSnapshot? =
        if (eventType != ProgressEventTypes.TEST_FAIL) {
            null
        } else {
            FailedTestSnapshots.fromTestFailure(displayName, outcome, testDetails)
        }
}

data class DownloadProgressSnapshot(
    val uri: String,
    val status: String,
    val displayName: String? = null,
    val bytesDownloaded: Long? = null,
)

data class BuildProgressSnapshot(
    val status: String,
    val currentOperation: String?,
    val completedTaskCount: Int,
    val runningTaskCount: Int,
    val failedTaskCount: Int,
    val failedGradleTaskCount: Int = failedTaskCount,
    val failedTestCount: Int = 0,
    val completedTasks: List<String>,
    val runningTasks: List<String>,
    val failedTasks: List<String>,
    val failedGradleTasks: List<String> = failedTasks,
    val failedTestNames: List<String> = emptyList(),
    val recentEvents: List<ProgressEventSnapshot>,
    val totalEventCount: Int,
    val problems: List<BuildProblemSnapshot> = emptyList(),
    val liveProblems: List<BuildProblemSnapshot> = emptyList(),
    val recentDownloads: List<DownloadProgressSnapshot> = emptyList(),
    val activeDownloadCount: Int = 0,
    val failedTests: List<FailedTestSnapshot> = emptyList(),
    val testTimings: TestTimingSnapshot = TestTimingSnapshot.UNAVAILABLE_SNAPSHOT,
    /** Tests that failed an attempt and later passed. Not counted in [failedTests]. */
    val flakyTests: List<FailedTestSnapshot> = emptyList(),
)
