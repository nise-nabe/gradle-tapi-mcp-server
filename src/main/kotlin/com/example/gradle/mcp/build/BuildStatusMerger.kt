package com.example.gradle.mcp.build

import com.example.gradle.mcp.protocol.ProblemsSerializer
import com.example.gradle.mcp.protocol.ProgressResponseOptions

/**
 * Merges in-memory and disk [BuildStatusView]s for status polling.
 * While memory reports `running`, memory status is authoritative and disk contributes
 * streams, [BuildStatusView.recordDirectory], and task events from `events.ndjson`.
 * When memory is terminal or absent, Gradle on-disk records win when status disagrees
 * (for example MCP marked a build failed on disconnect while Gradle kept running),
 * except that memory `failed` beats disk `succeeded` when Gradle's output reports `BUILD FAILED`.
 */
internal object BuildStatusMerger {
    fun merge(memory: BuildStatusView, disk: BuildStatusView): BuildStatusView {
        if (memory.status == BuildProgressTracker.STATUS_RUNNING) {
            val mergedProgress = mergeRunningProgress(memory.progress, disk.progress)
            return memory.copy(
                recordDirectory = disk.recordDirectory,
                stdout = pickStream(disk.stdout, memory.stdout),
                stderr = pickStream(disk.stderr, memory.stderr),
                progress = mergedProgress,
                progressAvailable = mergedProgress != null || memory.progressAvailable || disk.progressAvailable,
            )
        }
        if (memoryFailureOverridesDiskSuccess(memory, disk)) {
            return memory.copy(
                recordDirectory = disk.recordDirectory,
                stdout = pickStream(disk.stdout, memory.stdout),
                stderr = pickStream(disk.stderr, memory.stderr),
            )
        }
        if (disk.status != memory.status) {
            return preferDisk(disk, memory)
        }
        return preferDisk(disk, memory).copy(statusSource = memory.statusSource)
    }

    private fun memoryFailureOverridesDiskSuccess(memory: BuildStatusView, disk: BuildStatusView): Boolean =
        memory.status == BuildProgressTracker.STATUS_FAILED &&
            disk.status == BuildProgressTracker.STATUS_SUCCEEDED &&
            BuildOutputParser.reportsBuildFailed(
                pickStream(disk.stdout, memory.stdout).text,
                pickStream(disk.stderr, memory.stderr).text,
            ) == true

    private fun preferDisk(disk: BuildStatusView, memory: BuildStatusView): BuildStatusView {
        val stdout = pickStream(disk.stdout, memory.stdout)
        val stderr = pickStream(disk.stderr, memory.stderr)
        val progress = mergedProgress(disk, memory)
        return disk.copy(
            stdout = stdout,
            stderr = stderr,
            buildSummary = mergedTerminalBuildSummary(disk.status, stdout, stderr, disk.buildSummary),
            progress = progress,
            progressAvailable = progress != null,
            taskPathInferred = memory.taskPathInferred || disk.taskPathInferred,
            testTimings = preferCapturedTestTimings(memory.testTimings, disk.testTimings),
        )
    }

    private fun mergedProgress(disk: BuildStatusView, memory: BuildStatusView): BuildProgressSnapshot? =
        if (disk.status == memory.status) {
            pickProgress(disk.progress, memory.progress)
        } else {
            disk.progress
        }

    private fun mergeRunningProgress(
        memory: BuildProgressSnapshot?,
        disk: BuildProgressSnapshot?,
    ): BuildProgressSnapshot? =
        when {
            memory == null && disk == null -> null
            memory == null -> disk?.asRunningProgress()
            disk == null -> memory
            else -> {
                val mergedRecentEvents = mergeRecentEvents(memory.recentEvents, disk.recentEvents)
                val mergedRunningTasks = mergeRunningTasks(memory, disk)
                memory.copy(
                    status = BuildProgressTracker.STATUS_RUNNING,
                    currentOperation = disk.currentOperation
                        ?: memory.currentOperation
                        ?: mergedRecentEvents.lastOrNull()?.displayName,
                    completedTaskCount = maxOf(memory.completedTaskCount, disk.completedTaskCount),
                    runningTaskCount = mergedRunningTasks.size,
                    failedTaskCount = memory.failedTaskCount,
                    failedGradleTaskCount = memory.failedGradleTaskCount,
                    failedTestCount = memory.failedTestCount,
                    completedTasks = pickRicherTaskList(memory.completedTasks, disk.completedTasks),
                    runningTasks = mergedRunningTasks,
                    failedTasks = memory.failedTasks,
                    failedGradleTasks = memory.failedGradleTasks,
                    failedTestNames = memory.failedTestNames,
                    recentEvents = mergedRecentEvents,
                    totalEventCount = maxOf(
                        memory.totalEventCount,
                        disk.totalEventCount,
                        mergedRecentEvents.size,
                    ),
                    problems = memory.problems,
                    failedTests = memory.failedTests,
                )
            }
        }

    private fun BuildProgressSnapshot.asRunningProgress(): BuildProgressSnapshot =
        copy(
            status = BuildProgressTracker.STATUS_RUNNING,
            failedTaskCount = 0,
            failedGradleTaskCount = 0,
            failedTestCount = 0,
            failedTasks = emptyList(),
            failedGradleTasks = emptyList(),
            failedTestNames = emptyList(),
            problems = emptyList(),
            failedTests = emptyList(),
        )

    private fun mergeRecentEvents(
        memory: List<ProgressEventSnapshot>,
        disk: List<ProgressEventSnapshot>,
    ): List<ProgressEventSnapshot> =
        (memory + disk)
            .distinctBy { "${it.timestamp}|${it.eventType}|${it.displayName}" }
            .sortedBy { it.timestamp }
            .takeLast(ProgressResponseOptions.MAX_RECENT_EVENTS_IN_RESPONSE)

    /**
     * Running lists shrink as tasks finish, so the longer list is not the live one.
     * Memory is authoritative while the build is running; drop any task that either
     * snapshot already recorded as completed or failed.
     */
    private fun mergeRunningTasks(
        memory: BuildProgressSnapshot,
        disk: BuildProgressSnapshot,
    ): List<String> {
        val finished = finishedTaskKeys(memory, disk)
        return memory.runningTasks.filterNot { it in finished }
    }

    private fun finishedTaskKeys(
        memory: BuildProgressSnapshot,
        disk: BuildProgressSnapshot,
    ): Set<String> =
        buildSet {
            addAll(memory.completedTasks)
            addAll(disk.completedTasks)
            addAll(memory.failedTasks)
            addAll(disk.failedTasks)
            addAll(memory.failedGradleTasks)
            addAll(disk.failedGradleTasks)
        }

    private fun pickRicherTaskList(memory: List<String>, disk: List<String>): List<String> =
        if (disk.size > memory.size) disk else memory

    private fun mergedTerminalBuildSummary(
        status: String,
        stdout: CapturedStreamSnapshot,
        stderr: CapturedStreamSnapshot,
        diskSummary: Map<String, Any?>?,
    ): Map<String, Any?>? {
        if (status == BuildProgressTracker.STATUS_RUNNING) {
            return null
        }
        BuildOutputParser.summaryForTerminalStatus(status, stdout.text, stderr.text)?.let { return it }
        return BuildOutputParser.alignStoredSummary(status, diskSummary)
    }

    private fun preferCapturedTestTimings(
        memory: TestTimingSnapshot,
        disk: TestTimingSnapshot,
    ): TestTimingSnapshot =
        if (memory.availability == TestTimingSnapshot.UNAVAILABLE) disk else memory

    private fun pickStream(
        disk: CapturedStreamSnapshot,
        memory: CapturedStreamSnapshot,
    ): CapturedStreamSnapshot =
        when {
            disk.totalChars > memory.totalChars -> disk
            memory.totalChars > disk.totalChars -> memory
            else -> disk
        }

    private fun pickProgress(
        disk: BuildProgressSnapshot?,
        memory: BuildProgressSnapshot?,
    ): BuildProgressSnapshot? =
        when {
            disk == null -> memory
            memory == null -> disk
            else -> {
                val (base, other) = when {
                    disk.failedTaskCount > memory.failedTaskCount -> disk to memory
                    memory.failedTaskCount > disk.failedTaskCount -> memory to disk
                    disk.totalEventCount > memory.totalEventCount -> disk to memory
                    memory.totalEventCount > disk.totalEventCount -> memory to disk
                    else -> memory to disk
                }
                val mergedProblems = base.problems.toMutableList()
                ProblemsSerializer.mergeDistinct(mergedProblems, other.problems)
                val outcomes = FailedTestSnapshots.mergeOutcomes(
                    failedLists = listOf(base.failedTests, other.failedTests),
                    flakyLists = listOf(base.flakyTests, other.flakyTests),
                )
                val mergedFailedTestNames = FailedTestSnapshots.qualifiedNames(outcomes.failedTests)
                if (
                    mergedProblems == base.problems &&
                    outcomes.failedTests == base.failedTests &&
                    outcomes.flakyTests == base.flakyTests &&
                    mergedFailedTestNames == base.failedTestNames
                ) {
                    base
                } else {
                    base.copy(
                        problems = mergedProblems,
                        failedTests = outcomes.failedTests,
                        flakyTests = outcomes.flakyTests,
                        failedTestCount = outcomes.failedTests.size,
                        failedTestNames = mergedFailedTestNames,
                    )
                }
            }
        }
}
