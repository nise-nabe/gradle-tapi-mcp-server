package com.example.gradle.mcp.build

internal class ProgressEventAccumulator {
    private val completedTasks = LinkedHashSet<String>()
    private val runningTasks = LinkedHashSet<String>()
    private val failedTasks = LinkedHashSet<String>()
    private val failedGradleTasks = LinkedHashSet<String>()

    fun apply(
        eventType: String,
        displayName: String,
        recordTestFailure: Boolean = true,
        taskPath: String? = null,
    ) {
        val key = TaskProgressKey.fromDisplayName(displayName, eventType, taskPath)
        when (eventType) {
            ProgressEventTypes.TASK_START, ProgressEventTypes.TEST_START -> {
                runningTasks.add(key)
            }
            ProgressEventTypes.TASK_SUCCESS,
            ProgressEventTypes.TASK_SKIP,
            ProgressEventTypes.TEST_SKIP,
            -> {
                runningTasks.remove(key)
                completedTasks.add(key)
            }
            ProgressEventTypes.TEST_SUCCESS -> {
                runningTasks.remove(key)
                completedTasks.add(key)
                failedTasks.remove(key)
            }
            ProgressEventTypes.TASK_FAIL -> {
                runningTasks.remove(key)
                failedTasks.add(key)
                failedGradleTasks.add(key)
            }
            ProgressEventTypes.TEST_FAIL -> {
                runningTasks.remove(key)
                if (recordTestFailure) {
                    failedTasks.add(key)
                }
            }
            ProgressEventTypes.TASK_CANCEL, ProgressEventTypes.TEST_CANCEL -> {
                runningTasks.remove(key)
            }
        }
    }

    fun clearRunning() {
        runningTasks.clear()
    }

    fun snapshot(
        status: String,
        currentOperation: String?,
        recentEvents: List<ProgressEventSnapshot>,
        totalEventCount: Int,
        problems: List<BuildProblemSnapshot> = emptyList(),
        liveProblems: List<BuildProblemSnapshot> = emptyList(),
        recentDownloads: List<DownloadProgressSnapshot> = emptyList(),
        activeDownloadCount: Int = 0,
        failedTests: List<FailedTestSnapshot> = emptyList(),
        testTimings: TestTimingSnapshot = TestTimingSnapshot.UNAVAILABLE_SNAPSHOT,
        flakyTests: List<FailedTestSnapshot> = emptyList(),
    ): BuildProgressSnapshot =
        BuildProgressSnapshot(
            status = status,
            currentOperation = currentOperation ?: recentEvents.lastOrNull()?.displayName,
            completedTaskCount = completedTasks.size,
            runningTaskCount = runningTasks.size,
            failedTaskCount = failedTasks.size,
            failedGradleTaskCount = failedGradleTasks.size,
            failedTestCount = failedTests.size,
            completedTasks = completedTasks.toList(),
            runningTasks = runningTasks.toList(),
            failedTasks = failedTasks.toList(),
            failedGradleTasks = failedGradleTasks.toList(),
            failedTestNames = FailedTestSnapshots.qualifiedNames(failedTests),
            recentEvents = recentEvents,
            totalEventCount = totalEventCount,
            problems = problems,
            liveProblems = liveProblems,
            recentDownloads = recentDownloads,
            activeDownloadCount = activeDownloadCount,
            failedTests = failedTests,
            testTimings = testTimings,
            flakyTests = flakyTests,
        )
}

internal object TaskProgressKey {
    private val taskDisplayPattern = Regex("^Task (\\S+)")
    private val testDisplayPattern = Regex("^Test (.+)$")
    private val testOutcomeSuffix = Regex(""" (?:started|failed|succeeded)$""")

    fun fromDisplayName(
        displayName: String,
        eventType: String? = null,
        taskPath: String? = null,
    ): String {
        taskDisplayPattern.find(displayName)?.groupValues?.get(1)?.let { return it }
        val testBody = testDisplayPattern.find(displayName)?.groupValues?.get(1)
        val key = if (testBody != null) {
            canonicalTestKeyBody(testBody.replace(testOutcomeSuffix, ""))
        } else {
            displayName
        }
        // Prefix TEST_* keys with the Gradle task path so the same method in
        // two tasks stays distinct in live snapshots and disk reconstruction.
        return if (eventType?.startsWith("TEST_") == true && !taskPath.isNullOrBlank()) {
            "$taskPath > $key"
        } else {
            key
        }
    }

    /**
     * Rewrites the Tooling API's JUnit-style `methodName()(com.example.Class)`
     * test body to the `com.example.Class.methodName()` form that disk
     * reconstruction writes, so live and disk running-test keys agree for the
     * same in-flight test. Bodies without a qualified trailing class group
     * (free-form display names) pass through unchanged.
     */
    private val junitStyleBody = Regex("^(.+)\\(([^()\\s]+)\\)\$")

    fun canonicalTestKeyBody(body: String): String {
        val match = junitStyleBody.find(body) ?: return body
        val methodPart = match.groupValues[1]
        val classPart = match.groupValues[2]
        if (!classPart.contains('.')) {
            return body
        }
        return "$classPart.$methodPart"
    }
}
