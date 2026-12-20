package com.example.gradle.mcp.support

import com.example.gradle.mcp.build.BuildExecutionManager
import com.example.gradle.mcp.build.BuildKind
import com.example.gradle.mcp.build.BuildProgressTracker
import com.example.gradle.mcp.build.BuildRecord
import com.example.gradle.mcp.build.CapturingStreams
import com.example.gradle.mcp.build.TestRunSelection
import com.example.gradle.mcp.cache.CompletedBuildSnapshot
import com.example.gradle.mcp.connection.GradleConnectionManager
import com.example.gradle.mcp.model.ResilientModelPayload
import com.example.gradle.mcp.model.phasedConnection
import org.gradle.tooling.CancellationToken
import org.gradle.tooling.CancellationTokenSource
import org.gradle.tooling.GradleConnector
import org.gradle.tooling.ProjectConnection
import org.gradle.tooling.model.GradleProject
import java.io.File
import java.lang.reflect.InvocationHandler
import java.lang.reflect.Proxy
import java.time.Instant
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

internal fun queuedTracker(): BuildProgressTracker =
    BuildProgressTracker(initialStatus = BuildProgressTracker.STATUS_QUEUED)

internal fun runningTracker(label: String = "Gradle tasks: build"): BuildProgressTracker =
    BuildProgressTracker().also { it.markStarting(label) }

internal fun succeededTracker(label: String = "Gradle tasks: build"): BuildProgressTracker =
    runningTracker(label).also { it.markSucceeded() }

internal fun failedTracker(
    label: String = "Gradle tasks: build",
    message: String = "Build failed",
): BuildProgressTracker =
    runningTracker(label).also { it.markFailed(message) }

internal fun cancelledTracker(
    label: String = "Gradle tasks: build",
    message: String = "already done",
): BuildProgressTracker =
    runningTracker(label).also { it.markCancelled(message) }

internal fun testBuildRecord(
    id: String,
    kind: BuildKind = BuildKind.TASKS,
    tasks: List<String> = listOf("build"),
    selection: TestRunSelection? = null,
    startedAt: Instant = TEST_INSTANT_START,
    tracker: BuildProgressTracker = runningTracker(),
    streams: CapturingStreams = CapturingStreams(),
    projectDirectory: String? = null,
    cancellationTokenSource: CancellationTokenSource = GradleConnector.newCancellationTokenSource(),
    configure: BuildRecord.() -> Unit = {},
): BuildRecord =
    BuildRecord(
        id = id,
        kind = kind,
        tasks = tasks,
        selection = selection,
        startedAt = startedAt,
        progressTracker = tracker,
        streams = streams,
        projectDirectory = projectDirectory,
        cancellationTokenSource = cancellationTokenSource,
    ).also(configure)

internal fun succeededBuildRecord(
    projectDir: File,
    buildId: String,
    stdout: String = "BUILD SUCCESSFUL in 1s\n",
): BuildRecord =
    testBuildRecord(
        id = buildId,
        tracker = succeededTracker(),
        streams = CapturingStreams().also { it.appendStdoutForTests(stdout) },
        projectDirectory = projectDir.absolutePath,
    ) {
        finishedAt = TEST_INSTANT_FINISH
    }

internal fun testCompletedSnapshot(
    buildId: String,
    projectDirectory: String,
    kind: BuildKind = BuildKind.TASKS,
    tasks: List<String> = listOf("build"),
    testClasses: List<String> = emptyList(),
    outcome: String = "SUCCESS",
    stdout: String = "BUILD SUCCESSFUL in 1s\n",
    finishedAt: Instant = TEST_INSTANT_FINISH,
): CompletedBuildSnapshot =
    CompletedBuildSnapshot(
        buildId = buildId,
        kind = kind,
        tasks = tasks,
        testClasses = testClasses,
        finishedAt = finishedAt,
        outcome = outcome,
        stdout = stdout,
        projectDirectory = projectDirectory,
    )

internal fun BuildExecutionManager.testExecutor(): ExecutorService =
    executorForTests()

internal fun noopProjectConnection(): ProjectConnection =
    Proxy.newProxyInstance(
        ProjectConnection::class.java.classLoader,
        arrayOf(ProjectConnection::class.java),
        InvocationHandler { _, method, _ -> defaultProxyReturn(method) },
    ) as ProjectConnection

internal fun GradleConnectionManager.seedNoopConnection(projectDirectory: File? = null) {
    seedConnectionForTests(
        connection = noopProjectConnection(),
        projectDirectory = projectDirectory ?: File("."),
    )
}

/**
 * ProjectConnection that serves [GradleProject] via getModel (counted) and completes
 * newBuild / newTestLauncher immediately — for preflight + runBuild call-count tests.
 */
internal fun testRunProjectConnection(
    project: GradleProject,
    getModelCalls: AtomicInteger,
): ProjectConnection =
    Proxy.newProxyInstance(
        ProjectConnection::class.java.classLoader,
        arrayOf(ProjectConnection::class.java),
        InvocationHandler { _, method, args ->
            when (method.name) {
                "getModel" -> {
                    getModelCalls.incrementAndGet()
                    val modelType = args?.get(0) as Class<*>
                    if (modelType == GradleProject::class.java) {
                        project
                    } else {
                        null
                    }
                }
                "newBuild" -> chainingProxy(
                    Class.forName("org.gradle.tooling.BuildLauncher"),
                    onRun = {},
                )
                "newTestLauncher" -> chainingProxy(
                    Class.forName("org.gradle.tooling.TestLauncher"),
                    onRun = {},
                )
                "action" -> {
                    getModelCalls.incrementAndGet()
                    phasedConnection(
                        ResilientModelPayload(project, emptyList(), false),
                    ).connection.action()
                }
                else -> defaultProxyReturn(method)
            }
        },
    ) as ProjectConnection

internal fun blockingProjectConnection(
    buildEntered: CountDownLatch,
    releaseBuild: CountDownLatch,
): ProjectConnection =
    Proxy.newProxyInstance(
        ProjectConnection::class.java.classLoader,
        arrayOf(ProjectConnection::class.java),
        InvocationHandler { _, method, _ ->
            when (method.name) {
                "newBuild" -> chainingProxy(
                    Class.forName("org.gradle.tooling.BuildLauncher"),
                    onRun = {
                        buildEntered.countDown()
                        releaseBuild.await(5, TimeUnit.SECONDS)
                    },
                )
                "newTestLauncher" -> chainingProxy(
                    Class.forName("org.gradle.tooling.TestLauncher"),
                    onRun = {
                        buildEntered.countDown()
                        releaseBuild.await(5, TimeUnit.SECONDS)
                    },
                )
                else -> defaultProxyReturn(method)
            }
        },
    ) as ProjectConnection

/**
 * BuildLauncher captures the [CancellationToken] passed to
 * `withCancellationToken` and blocks in `run()` until it is cancelled,
 * then throws — letting tests observe the token fired by MCP request
 * cancellation.
 */
internal fun cancellationAwareProjectConnection(
    tokenHolder: AtomicReference<CancellationToken?>,
    runStarted: CountDownLatch,
): ProjectConnection =
    Proxy.newProxyInstance(
        ProjectConnection::class.java.classLoader,
        arrayOf(ProjectConnection::class.java),
        InvocationHandler { _, method, _ ->
            when (method.name) {
                "newBuild" -> selfReturningProxy(
                    Class.forName("org.gradle.tooling.BuildLauncher"),
                ) { self, launcherMethod, args ->
                    when (launcherMethod.name) {
                        "withCancellationToken" -> {
                            tokenHolder.set(args?.firstOrNull() as CancellationToken)
                            self
                        }
                        "run" -> {
                            runStarted.countDown()
                            val deadline = System.currentTimeMillis() + 10_000
                            while (tokenHolder.get()?.isCancellationRequested != true &&
                                System.currentTimeMillis() < deadline
                            ) {
                                Thread.sleep(10)
                            }
                            throw IllegalStateException("build stopped")
                        }
                        else -> self
                    }
                }
                else -> defaultProxyReturn(method)
            }
        },
    ) as ProjectConnection

internal fun interruptedOnRunProjectConnection(): ProjectConnection =
    Proxy.newProxyInstance(
        ProjectConnection::class.java.classLoader,
        arrayOf(ProjectConnection::class.java),
        InvocationHandler { _, method, _ ->
            when (method.name) {
                "newBuild" -> chainingProxy(
                    Class.forName("org.gradle.tooling.BuildLauncher"),
                    onRun = { throw InterruptedException("simulated interrupt") },
                )
                else -> defaultProxyReturn(method)
            }
        },
    ) as ProjectConnection

internal fun throwingOnTestLauncherProjectConnection(failure: Throwable): ProjectConnection =
    Proxy.newProxyInstance(
        ProjectConnection::class.java.classLoader,
        arrayOf(ProjectConnection::class.java),
        InvocationHandler { _, method, _ ->
            when (method.name) {
                "newTestLauncher" -> chainingProxy(
                    Class.forName("org.gradle.tooling.TestLauncher"),
                    onRun = { throw failure },
                )
                "newBuild" -> chainingProxy(
                    Class.forName("org.gradle.tooling.BuildLauncher"),
                    onRun = { throw failure },
                )
                else -> defaultProxyReturn(method)
            }
        },
    ) as ProjectConnection

internal fun throwingOnRunProjectConnection(failure: Throwable): ProjectConnection =
    Proxy.newProxyInstance(
        ProjectConnection::class.java.classLoader,
        arrayOf(ProjectConnection::class.java),
        InvocationHandler { _, method, _ ->
            when (method.name) {
                "newBuild" -> chainingProxy(
                    Class.forName("org.gradle.tooling.BuildLauncher"),
                    onRun = { throw failure },
                )
                else -> defaultProxyReturn(method)
            }
        },
    ) as ProjectConnection

internal data class LauncherCall(
    val method: String,
    val args: List<Any?>,
)

/**
 * TestLauncher.run() throws [testLauncherFailure]; BuildLauncher records calls and succeeds.
 */
internal fun testLauncherFailureThenBuildLauncherConnection(
    testLauncherFailure: Throwable,
    buildLauncherCalls: MutableList<LauncherCall>,
    testLauncherRunCount: AtomicInteger = AtomicInteger(0),
    buildLauncherRunCount: AtomicInteger = AtomicInteger(0),
): ProjectConnection =
    Proxy.newProxyInstance(
        ProjectConnection::class.java.classLoader,
        arrayOf(ProjectConnection::class.java),
        InvocationHandler { _, method, _ ->
            when (method.name) {
                "newTestLauncher" -> chainingProxy(
                    Class.forName("org.gradle.tooling.TestLauncher"),
                    onRun = {
                        testLauncherRunCount.incrementAndGet()
                        throw testLauncherFailure
                    },
                )
                "newBuild" -> recordingLauncherProxy(
                    Class.forName("org.gradle.tooling.BuildLauncher"),
                    calls = buildLauncherCalls,
                    onRun = { buildLauncherRunCount.incrementAndGet() },
                )
                else -> defaultProxyReturn(method)
            }
        },
    ) as ProjectConnection

private fun recordingLauncherProxy(
    interfaceClass: Class<*>,
    calls: MutableList<LauncherCall>,
    onRun: () -> Unit,
): Any =
    selfReturningProxy(interfaceClass) { self, method, args ->
        when (method.name) {
            "run" -> {
                onRun()
                null
            }
            else -> {
                calls += LauncherCall(method.name, normalizeLauncherArgs(args))
                self
            }
        }
    }

private fun normalizeLauncherArgs(args: Array<out Any?>?): List<Any?> {
    val raw = args?.toList().orEmpty()
    if (raw.size == 1 && raw[0] is Array<*>) {
        return (raw[0] as Array<*>).toList()
    }
    return raw.map { arg ->
        when (arg) {
            is Array<*> -> arg.toList()
            is Iterable<*> -> arg.toList()
            else -> arg
        }
    }
}

private fun chainingProxy(
    interfaceClass: Class<*>,
    onRun: () -> Unit,
): Any =
    selfReturningProxy(interfaceClass) { self, method, _ ->
        when (method.name) {
            "run" -> {
                onRun()
                null
            }
            else -> self
        }
    }

/** Writes [text] through the same print-stream wiring production builds use. */
fun CapturingStreams.appendStdoutForTests(text: String) {
    val stream = stdoutPrintStream()
    stream.print(text)
    stream.flush()
}

fun CapturingStreams.appendStderrForTests(text: String) {
    val stream = stderrPrintStream()
    stream.print(text)
    stream.flush()
}
