package com.example.gradle.mcp.build

import com.example.gradle.mcp.connection.ProjectDirectoryResolver
import org.gradle.tooling.CancellationTokenSource
import org.gradle.tooling.GradleConnector
import java.io.File
import java.time.Instant

data class BuildRecord(
    val id: String,
    val kind: BuildKind,
    val tasks: List<String>,
    @Volatile var selection: TestRunSelection? = null,
    val startedAt: Instant,
    val progressTracker: BuildProgressTracker,
    val streams: CapturingStreams,
    val projectDirectory: String? = null,
    val cancellationTokenSource: CancellationTokenSource = GradleConnector.newCancellationTokenSource(),
) {
    val testClasses: List<String> get() = selection.testClassesForReporting()
    val testMethods: Map<String, List<String>> get() = selection.testMethodsOrEmpty()
    val taskPath: String? get() = selection.taskPathOrNull()
    val includePatterns: List<String> get() = selection.includePatternsOrEmpty()

    @Volatile
    var taskPathInferred: Boolean = false

    @Volatile
    var finishedAt: Instant? = null

    @Volatile
    var errorMessage: String? = null

    @Volatile
    var failureKind: FailureKind? = null

    /** Set when disconnect handling already cleared this build's completion snapshot. */
    @Volatile
    var suppressCompletionSnapshot: Boolean = false

    /**
     * Fire the Tooling API cancellation token. The tracker is told first so task and test
     * failures Gradle reports while stopping are recorded as cancelled, not failed.
     */
    fun requestCancellation() {
        progressTracker.markCancellationRequested()
        cancellationTokenSource.cancel()
    }

    /** Counted down when the build worker running this record leaves [BuildRunner.runBuild]. */
    val workerFinished: java.util.concurrent.CountDownLatch = java.util.concurrent.CountDownLatch(1)

    val cancellationRequested: Boolean
        get() = cancellationTokenSource.token().isCancellationRequested

    fun matchesProject(projectDirectory: File?): Boolean =
        projectDirectory == null ||
            ProjectDirectoryResolver.sameProject(this.projectDirectory, projectDirectory)
}
