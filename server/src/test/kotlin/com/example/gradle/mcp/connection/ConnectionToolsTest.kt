package com.example.gradle.mcp.connection

import com.example.gradle.mcp.DefaultGradleMcpRuntime
import com.example.gradle.mcp.build.BuildExecutionManager
import com.example.gradle.mcp.connection.support.buildEnvironmentProxy
import com.example.gradle.mcp.connection.support.projectConnectionProxy
import com.example.gradle.mcp.connection.support.recordingBuildLauncher
import com.example.gradle.mcp.protocol.McpErrorCode
import com.example.gradle.mcp.protocol.McpException
import com.example.gradle.mcp.support.defaultProxyReturn
import com.example.gradle.mcp.support.noopProjectConnection
import com.example.gradle.mcp.support.runningTracker
import com.example.gradle.mcp.support.testBuildRecord
import com.example.gradle.mcp.support.testExecutor
import com.example.gradle.mcp.support.testProjectDirectory
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import org.gradle.tooling.GradleConnector
import org.gradle.tooling.ProjectConnection
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.lang.reflect.InvocationHandler
import java.lang.reflect.Proxy
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class ConnectionToolsTest {
    @Test
    fun `disconnect includes warning when build was active`() {
        val connectionManager = GradleConnectionManager()
        val buildExecutionManager = BuildExecutionManager(connectionManager)
        connectionManager.seedConnectionForTests(noopProjectConnection(), testProjectDirectory)
        buildExecutionManager.seedRunningBuildForTests(
            testBuildRecord(
                id = "active-build",
                tracker = runningTracker(),
                projectDirectory = testProjectDirectory.absolutePath,
            ),
        )
        val runtime = DefaultGradleMcpRuntime(connectionManager, buildExecutionManager)

        val payload = disconnectProjects(runtime, testProjectDirectory.absolutePath)

        payload["warning"].shouldNotBeNull().toString() shouldContain "cancelled"
        payload["state"] shouldBe "disconnected"
        // The build stays active until its worker finalizes the cancelled
        // Tooling API operation; simulate that completion here.
        buildExecutionManager.hasActiveBuild().shouldBe(true)
        buildExecutionManager.completeBuildForTests("active-build").shouldBe(true)
        buildExecutionManager.hasActiveBuild().shouldBe(false)
    }

    @Test
    fun `disconnect cancels builds before closing connection`() {
        val connectionManager = GradleConnectionManager()
        val buildExecutionManager = BuildExecutionManager(connectionManager)
        val connectionClosed = AtomicBoolean(false)
        val tokenSource = GradleConnector.newCancellationTokenSource()
        val connection = closeTrackingConnection(tokenSource, connectionClosed)
        connectionManager.seedConnectionForTests(connection, testProjectDirectory)
        buildExecutionManager.seedRunningBuildForTests(
            testBuildRecord(
                id = "active-build",
                tracker = runningTracker(),
                projectDirectory = testProjectDirectory.absolutePath,
                cancellationTokenSource = tokenSource,
            ),
        )
        val runtime = DefaultGradleMcpRuntime(connectionManager, buildExecutionManager)

        disconnectProjects(runtime, testProjectDirectory.absolutePath)

        tokenSource.token().isCancellationRequested.shouldBeTrue()
        connectionClosed.get().shouldBeTrue()
    }

    @Test
    fun `disconnect without active build omits warning`() {
        val connectionManager = GradleConnectionManager()
        val buildExecutionManager = BuildExecutionManager(connectionManager)
        connectionManager.seedConnectionForTests(noopProjectConnection(), testProjectDirectory)
        val runtime = DefaultGradleMcpRuntime(connectionManager, buildExecutionManager)

        val payload = disconnectProjects(runtime, testProjectDirectory.absolutePath)

        payload.containsKey("warning") shouldBe false
    }

    @Test
    fun `disconnect reports closePending while an active connection use drains`(@TempDir project: File) {
        val connectionManager = GradleConnectionManager()
        val buildExecutionManager = BuildExecutionManager(connectionManager)
        val closeCount = AtomicInteger(0)
        val connection = Proxy.newProxyInstance(
            ProjectConnection::class.java.classLoader,
            arrayOf(ProjectConnection::class.java),
            InvocationHandler { _, method, _ ->
                if (method.name == "close") {
                    closeCount.incrementAndGet()
                }
                defaultProxyReturn(method)
            },
        ) as ProjectConnection
        connectionManager.seedConnectionForTests(connection, project)
        val runtime = DefaultGradleMcpRuntime(connectionManager, buildExecutionManager)

        val useEntered = CountDownLatch(1)
        val releaseUse = CountDownLatch(1)
        val useThread = Thread {
            connectionManager.withConnectionResult(project) {
                useEntered.countDown()
                releaseUse.await(5, TimeUnit.SECONDS)
            }
        }.apply { isDaemon = true }
        useThread.start()
        useEntered.await(5, TimeUnit.SECONDS).shouldBeTrue()

        val payload = disconnectProjects(runtime, project.absolutePath)

        payload["state"] shouldBe "disconnected"
        payload["closePending"] shouldBe true
        closeCount.get() shouldBe 0

        releaseUse.countDown()
        useThread.join(5_000)
        closeCount.get() shouldBe 1
    }

    @Test
    fun `shared disconnect closes the pooled connection when the last session releases it`(@TempDir project: File) {
        val connectionManager = GradleConnectionManager()
        val buildExecutionManager = BuildExecutionManager(connectionManager)
        val closeCount = AtomicInteger(0)
        val connection = Proxy.newProxyInstance(
            ProjectConnection::class.java.classLoader,
            arrayOf(ProjectConnection::class.java),
            InvocationHandler { _, method, _ ->
                if (method.name == "close") {
                    closeCount.incrementAndGet()
                }
                defaultProxyReturn(method)
            },
        ) as ProjectConnection
        connectionManager.seedConnectionForTests(connection, project)
        val sessionA = SessionProjectContext(workspaceProject = null, seedProjectDirectories = listOf(project))
        val sessionB = SessionProjectContext(workspaceProject = null, seedProjectDirectories = listOf(project))
        connectionManager.attachHolderIfConnected(project, sessionA).shouldBeTrue()
        connectionManager.attachHolderIfConnected(project, sessionB).shouldBeTrue()
        val runtime = DefaultGradleMcpRuntime(connectionManager, buildExecutionManager)

        val firstPayload = disconnectProjects(runtime, project.absolutePath, session = sessionA)
        firstPayload["retainedByOtherSessions"] shouldBe true
        closeCount.get() shouldBe 0

        val secondPayload = disconnectProjects(runtime, project.absolutePath, session = sessionB)

        secondPayload["state"] shouldBe "disconnected"
        closeCount.get() shouldBe 1
        connectionManager.isConnected(project).shouldBeFalse()
    }

    @Test
    fun `disconnect cancels a session-owned in-flight connect without a pooled connection`(@TempDir project: File) {
        val connectEntered = CountDownLatch(1)
        val releaseConnect = CountDownLatch(1)
        val connectionManager = GradleConnectionManager { _, _, _ ->
            connectEntered.countDown()
            releaseConnect.await(5, TimeUnit.SECONDS)
            noopProjectConnection() to null
        }
        val buildExecutionManager = BuildExecutionManager(connectionManager)
        val runtime = DefaultGradleMcpRuntime(connectionManager, buildExecutionManager)
        val session = SessionProjectContext(
            workspaceProject = null,
            seedProjectDirectories = listOf(project),
        )
        val cancellationTokenSource = GradleConnector.newCancellationTokenSource()

        val connectThread = Thread {
            connectionManager.ensureConnected(
                ConnectionConfig(projectDirectory = project.path),
                hooks = ConnectHooks(cancellationTokenSource = cancellationTokenSource),
                holder = session,
            )
        }.apply { isDaemon = true }
        connectThread.start()
        connectEntered.await(5, TimeUnit.SECONDS).shouldBeTrue()

        val payload = disconnectProjects(runtime, project.absolutePath, session = session)

        payload["state"] shouldBe "disconnected"
        cancellationTokenSource.token().isCancellationRequested.shouldBeTrue()
        releaseConnect.countDown()
        connectThread.join(5_000)
        connectionManager.isConnected(project).shouldBeFalse()
    }

    @Test
    fun `disconnect unknown project returns not_connected`() {
        val runtime = DefaultGradleMcpRuntime(GradleConnectionManager(), BuildExecutionManager(GradleConnectionManager()))

        val payload = disconnectProjects(runtime, testProjectDirectory.absolutePath)

        payload["state"] shouldBe "not_connected"
    }

    @Test
    fun `disconnect replaces build executor for last connected project`(@TempDir project: File) {
        val connectionManager = GradleConnectionManager()
        val buildExecutionManager = BuildExecutionManager(connectionManager)
        connectionManager.seedConnectionForTests(noopProjectConnection(), project)
        val runtime = DefaultGradleMcpRuntime(connectionManager, buildExecutionManager)
        val executorBefore = buildExecutionManager.testExecutor()

        disconnectProjects(runtime, project.absolutePath)

        buildExecutionManager.testExecutor() shouldNotBe executorBefore
    }

    @Test
    fun `disconnect keeps build executor while a healthy build is running`(
        @TempDir projectA: File,
        @TempDir projectB: File,
    ) {
        val connectionManager = GradleConnectionManager()
        val buildExecutionManager = BuildExecutionManager(connectionManager)
        connectionManager.seedConnectionForTests(noopProjectConnection(), projectA)
        connectionManager.seedConnectionForTests(noopProjectConnection(), projectB)
        buildExecutionManager.seedRunningBuildForTests(
            testBuildRecord(
                id = "healthy-other-project-build",
                tracker = runningTracker(),
                projectDirectory = projectB.absolutePath,
            ),
        )
        val runtime = DefaultGradleMcpRuntime(connectionManager, buildExecutionManager)
        val executorBefore = buildExecutionManager.testExecutor()

        disconnectProjects(runtime, projectA.absolutePath)

        buildExecutionManager.testExecutor() shouldBe executorBefore
    }

    @Test
    fun `disconnect waits for the project build worker before closing its connection`(
        @TempDir projectA: File,
        @TempDir projectB: File,
    ) {
        val connectionManager = GradleConnectionManager()
        val buildExecutionManager = BuildExecutionManager(connectionManager)
        val events = java.util.Collections.synchronizedList(mutableListOf<String>())
        val connectionA = Proxy.newProxyInstance(
            ProjectConnection::class.java.classLoader,
            arrayOf(ProjectConnection::class.java),
            InvocationHandler { _, method, args ->
                if (method.name == "close") {
                    events.add("connectionClosed")
                }
                defaultProxyReturn(method)
            },
        ) as ProjectConnection
        connectionManager.seedConnectionForTests(connectionA, projectA)
        connectionManager.seedConnectionForTests(noopProjectConnection(), projectB)
        val workerRecord = testBuildRecord(
            id = "cancelled-worker-build",
            tracker = runningTracker(),
            projectDirectory = projectA.absolutePath,
        )
        buildExecutionManager.seedRunningBuildForTests(workerRecord, workerActive = true)
        // A healthy build on another project keeps the shared executor from
        // retiring, so the wait must target project A's own worker.
        buildExecutionManager.seedRunningBuildForTests(
            testBuildRecord(
                id = "healthy-other-project-build",
                tracker = runningTracker(),
                projectDirectory = projectB.absolutePath,
            ),
        )
        val runtime = DefaultGradleMcpRuntime(connectionManager, buildExecutionManager)

        val disconnectThread = kotlin.concurrent.thread {
            disconnectProjects(runtime, projectA.absolutePath)
            events.add("disconnectReturned")
        }
        Thread.sleep(300)
        events.contains("connectionClosed") shouldBe false

        workerRecord.workerFinished.countDown()
        disconnectThread.join(5000)
        disconnectThread.isAlive shouldBe false
        events shouldBe listOf("connectionClosed", "disconnectReturned")
    }

    @Test
    fun `connection status refresh skips getModel while a build is active`() {
        val connectionManager = GradleConnectionManager()
        val buildExecutionManager = BuildExecutionManager(connectionManager)
        val getModelCalls = AtomicInteger(0)
        connectionManager.seedConnectionForTests(
            projectConnectionProxy(
                getModelCalls = getModelCalls,
                buildEnvironment = buildEnvironmentProxy(),
                launcher = recordingBuildLauncher().launcher,
            ),
            testProjectDirectory,
        )
        buildExecutionManager.seedRunningBuildForTests(
            testBuildRecord(
                id = "active-build",
                tracker = runningTracker(),
                projectDirectory = testProjectDirectory.absolutePath,
            ),
        )
        val runtime = DefaultGradleMcpRuntime(connectionManager, buildExecutionManager)

        val payload = connectionStatusPayload(
            runtime,
            mapOf(
                "projectDirectory" to testProjectDirectory.absolutePath,
                "refresh" to true,
            ),
        )

        getModelCalls.get() shouldBe 0
        payload["runtimeStackAvailable"] shouldBe false
    }

    @Test
    fun `connection status refresh fetches environment when no build is active`() {
        val connectionManager = GradleConnectionManager()
        val buildExecutionManager = BuildExecutionManager(connectionManager)
        val getModelCalls = AtomicInteger(0)
        connectionManager.seedConnectionForTests(
            projectConnectionProxy(
                getModelCalls = getModelCalls,
                buildEnvironment = buildEnvironmentProxy(),
                launcher = recordingBuildLauncher().launcher,
            ),
            testProjectDirectory,
        )
        val runtime = DefaultGradleMcpRuntime(connectionManager, buildExecutionManager)

        val payload = connectionStatusPayload(
            runtime,
            mapOf(
                "projectDirectory" to testProjectDirectory.absolutePath,
                "refresh" to true,
            ),
        )

        getModelCalls.get() shouldBe 1
        payload["runtimeStackAvailable"] shouldBe true
    }

    @Test
    fun `build environment returns cached snapshot while a build is active`() {
        val connectionManager = GradleConnectionManager()
        val buildExecutionManager = BuildExecutionManager(connectionManager)
        val getModelCalls = AtomicInteger(0)
        connectionManager.seedConnectionForTests(
            connection = projectConnectionProxy(
                getModelCalls = getModelCalls,
                buildEnvironment = buildEnvironmentProxy(),
                launcher = recordingBuildLauncher().launcher,
            ),
            projectDirectory = testProjectDirectory,
            environment = BuildEnvironmentSnapshot(
                gradleVersion = "9.6",
                gradleUserHome = "/gradle/home",
                javaHome = "/jdk/home",
                javaVersion = "21.0.2",
                jvmArguments = emptyList(),
            ),
        )
        buildExecutionManager.seedRunningBuildForTests(
            testBuildRecord(
                id = "active-build",
                tracker = runningTracker(),
                projectDirectory = testProjectDirectory.absolutePath,
            ),
        )
        val runtime = DefaultGradleMcpRuntime(connectionManager, buildExecutionManager)

        val payload = buildEnvironmentPayload(
            runtime,
            mapOf("projectDirectory" to testProjectDirectory.absolutePath),
        )

        getModelCalls.get() shouldBe 0
        @Suppress("UNCHECKED_CAST")
        (payload["gradle"] as Map<String, Any?>)["gradleVersion"] shouldBe "9.6"
    }

    @Test
    fun `build environment throws BUILD_ALREADY_RUNNING while a build is active without cache`() {
        val connectionManager = GradleConnectionManager()
        val buildExecutionManager = BuildExecutionManager(connectionManager)
        val getModelCalls = AtomicInteger(0)
        connectionManager.seedConnectionForTests(
            projectConnectionProxy(
                getModelCalls = getModelCalls,
                buildEnvironment = buildEnvironmentProxy(),
                launcher = recordingBuildLauncher().launcher,
            ),
            testProjectDirectory,
        )
        buildExecutionManager.seedRunningBuildForTests(
            testBuildRecord(
                id = "active-build",
                tracker = runningTracker(),
                projectDirectory = testProjectDirectory.absolutePath,
            ),
        )
        val runtime = DefaultGradleMcpRuntime(connectionManager, buildExecutionManager)

        val error = shouldThrow<McpException> {
            buildEnvironmentPayload(
                runtime,
                mapOf("projectDirectory" to testProjectDirectory.absolutePath),
            )
        }

        error.code shouldBe McpErrorCode.BUILD_ALREADY_RUNNING
        getModelCalls.get() shouldBe 0
    }

    @Test
    fun `disconnect without args releases only the session default project`(
        @TempDir projectA: File,
        @TempDir projectB: File,
    ) {
        val connectionManager = GradleConnectionManager()
        val buildExecutionManager = BuildExecutionManager(connectionManager)
        connectionManager.seedConnectionForTests(noopProjectConnection(), projectA)
        connectionManager.seedConnectionForTests(noopProjectConnection(), projectB)
        val runtime = DefaultGradleMcpRuntime(connectionManager, buildExecutionManager)
        val session = SessionProjectContext(
            workspaceProject = null,
            seedProjectDirectories = listOf(projectA),
        )

        val payload = disconnectProjects(runtime, null, session = session)

        payload["state"] shouldBe "disconnected"
        payload["projectDirectory"] shouldBe projectA.canonicalFile.path
        connectionManager.isConnected(projectA).shouldBeFalse()
        connectionManager.isConnected(projectB).shouldBeTrue()
    }

    @Test
    fun `disconnect with all=true closes every pooled connection`(
        @TempDir projectA: File,
        @TempDir projectB: File,
    ) {
        val connectionManager = GradleConnectionManager()
        val buildExecutionManager = BuildExecutionManager(connectionManager)
        connectionManager.seedConnectionForTests(noopProjectConnection(), projectA)
        connectionManager.seedConnectionForTests(noopProjectConnection(), projectB)
        val runtime = DefaultGradleMcpRuntime(connectionManager, buildExecutionManager)
        val session = SessionProjectContext(
            workspaceProject = null,
            seedProjectDirectories = listOf(projectA),
        )

        val payload = disconnectProjects(runtime, null, all = true, session = session)

        payload["state"] shouldBe "disconnected"
        @Suppress("UNCHECKED_CAST")
        (payload["projectDirectories"] as List<String>)
            .toSet() shouldBe setOf(projectA.canonicalFile.path, projectB.canonicalFile.path)
        connectionManager.isConnected(projectA).shouldBeFalse()
        connectionManager.isConnected(projectB).shouldBeFalse()
    }

    @Test
    fun `disconnect rejects projectDirectory together with all=true`(@TempDir project: File) {
        val connectionManager = GradleConnectionManager()
        val runtime = DefaultGradleMcpRuntime(connectionManager, BuildExecutionManager(connectionManager))

        val error = shouldThrow<McpException> {
            disconnectProjects(runtime, project.absolutePath, all = true)
        }

        error.code shouldBe McpErrorCode.INVALID_ARGUMENT
    }

    @Test
    fun `disconnect reports not_connected when the session does not know the project`(
        @TempDir known: File,
        @TempDir unknown: File,
    ) {
        val connectionManager = GradleConnectionManager()
        val buildExecutionManager = BuildExecutionManager(connectionManager)
        connectionManager.seedConnectionForTests(noopProjectConnection(), known)
        connectionManager.seedConnectionForTests(noopProjectConnection(), unknown)
        val runtime = DefaultGradleMcpRuntime(connectionManager, buildExecutionManager)
        val session = SessionProjectContext(
            workspaceProject = null,
            seedProjectDirectories = listOf(known),
        )

        val payload = disconnectProjects(runtime, unknown.absolutePath, session = session)

        payload["state"] shouldBe "not_connected"
        connectionManager.isConnected(unknown).shouldBeTrue()
    }

    @Test
    fun `disconnect reports not_connected for a session that knows nothing`() {
        val connectionManager = GradleConnectionManager()
        val runtime = DefaultGradleMcpRuntime(connectionManager, BuildExecutionManager(connectionManager))
        val session = SessionProjectContext(workspaceProject = null)

        val payload = disconnectProjects(runtime, null, session = session)

        payload["state"] shouldBe "not_connected"
    }

    @Test
    fun `connection status lists only session-known projects`(
        @TempDir projectA: File,
        @TempDir projectB: File,
    ) {
        val connectionManager = GradleConnectionManager()
        val buildExecutionManager = BuildExecutionManager(connectionManager)
        connectionManager.seedConnectionForTests(noopProjectConnection(), projectA)
        connectionManager.seedConnectionForTests(noopProjectConnection(), projectB)
        val runtime = DefaultGradleMcpRuntime(connectionManager, buildExecutionManager)
        val session = SessionProjectContext(
            workspaceProject = null,
            seedProjectDirectories = listOf(projectA),
        )

        val payload = connectionStatusPayload(runtime, emptyMap(), session)

        @Suppress("UNCHECKED_CAST")
        val connections = payload["connections"] as List<Map<String, Any?>>
        connections.map { it["projectDirectory"] } shouldBe listOf(projectA.canonicalFile.path)
        payload["defaultProjectDirectory"] shouldBe projectA.canonicalFile.path
    }

    @Test
    fun `connection status for an unknown project reports not connected`(
        @TempDir projectA: File,
        @TempDir projectB: File,
    ) {
        val connectionManager = GradleConnectionManager()
        val buildExecutionManager = BuildExecutionManager(connectionManager)
        connectionManager.seedConnectionForTests(noopProjectConnection(), projectA)
        connectionManager.seedConnectionForTests(noopProjectConnection(), projectB)
        val runtime = DefaultGradleMcpRuntime(connectionManager, buildExecutionManager)
        val session = SessionProjectContext(
            workspaceProject = null,
            seedProjectDirectories = listOf(projectA),
        )

        val payload = connectionStatusPayload(
            runtime,
            mapOf("projectDirectory" to projectB.path),
            session,
        )

        payload["connected"] shouldBe false
        payload["projectDirectory"] shouldBe projectB.canonicalFile.path
    }

    @Test
    fun `connect reuses a pooled connection with different settings and warns`(@TempDir project: File) {
        val connectionManager = GradleConnectionManager { _, _, _ ->
            noopProjectConnection() to null
        }
        val buildExecutionManager = BuildExecutionManager(connectionManager)
        val runtime = DefaultGradleMcpRuntime(connectionManager, buildExecutionManager)
        val sessionA = SessionProjectContext(workspaceProject = null)
        val sessionB = SessionProjectContext(workspaceProject = null)
        val base = ConnectionConfig(projectDirectory = project.absolutePath, gradleUserHome = "/home/a")
        connectProject(runtime, project, base, session = sessionA)

        val payload = connectProject(
            runtime,
            project,
            ConnectionConfig(projectDirectory = project.absolutePath, gradleUserHome = "/home/b"),
            session = sessionB,
        )

        payload["state"] shouldBe "connected"
        payload["reusedExistingConnection"] shouldBe true
        payload["warning"].shouldNotBeNull().toString() shouldContain "different Gradle settings"
        connectionManager.isConnected(project).shouldBeTrue()
    }

    @Test
    fun `connect rejects different settings for the session's own project`(@TempDir project: File) {
        val connectionManager = GradleConnectionManager { _, _, _ ->
            noopProjectConnection() to null
        }
        val buildExecutionManager = BuildExecutionManager(connectionManager)
        val runtime = DefaultGradleMcpRuntime(connectionManager, buildExecutionManager)
        val session = SessionProjectContext(workspaceProject = null)
        connectProject(
            runtime,
            project,
            ConnectionConfig(projectDirectory = project.absolutePath, gradleUserHome = "/home/a"),
            session = session,
        )

        val error = shouldThrow<McpException> {
            connectProject(
                runtime,
                project,
                ConnectionConfig(projectDirectory = project.absolutePath, gradleUserHome = "/home/b"),
                session = session,
            )
        }

        error.code shouldBe McpErrorCode.INVALID_ARGUMENT
    }


    @Test
    fun `connect rejects a project outside server allowed roots`(@TempDir tempDir: File) {
        val allowedRoot = File(tempDir, "allowed").also { it.mkdirs() }
        val outside = File(tempDir, "outside").also { it.mkdirs() }
        val openCalls = AtomicInteger()
        val connectionManager = GradleConnectionManager { _, _, _ ->
            openCalls.incrementAndGet()
            noopProjectConnection() to null
        }
        val runtime = DefaultGradleMcpRuntime(connectionManager, BuildExecutionManager(connectionManager))
        val session = SessionProjectContext(
            workspaceProject = null,
            projectAccessPolicy = ProjectAccessPolicy.fromDirectories(listOf(allowedRoot)),
        )

        val error = shouldThrow<McpException> {
            connectProject(
                runtime,
                outside,
                ConnectionConfig(projectDirectory = outside.absolutePath),
                session = session,
            )
        }

        error.code shouldBe McpErrorCode.INVALID_ARGUMENT
        error.message shouldContain "outside the server's allowed project roots"
        openCalls.get() shouldBe 0
        connectionManager.isConnected(outside).shouldBeFalse()
    }

    @Test
    fun `server-wide disconnect is rejected when disabled for a shared session`(
        @TempDir projectA: File,
        @TempDir projectB: File,
    ) {
        val connectionManager = GradleConnectionManager()
        val buildExecutionManager = BuildExecutionManager(connectionManager)
        connectionManager.seedConnectionForTests(noopProjectConnection(), projectA)
        connectionManager.seedConnectionForTests(noopProjectConnection(), projectB)
        val runtime = DefaultGradleMcpRuntime(connectionManager, buildExecutionManager)
        val session = SessionProjectContext(
            workspaceProject = null,
            seedProjectDirectories = listOf(projectA),
            allowServerWideDisconnect = false,
        )

        val error = shouldThrow<McpException> {
            disconnectProjects(runtime, null, all = true, session = session)
        }

        error.code shouldBe McpErrorCode.INVALID_ARGUMENT
        error.message shouldContain "--allow-server-wide-disconnect"
        connectionManager.isConnected(projectA).shouldBeTrue()
        connectionManager.isConnected(projectB).shouldBeTrue()
    }

    @Test
    fun `connection status rejects a project outside server allowed roots`(
        @TempDir tempDir: File,
    ) {
        val allowedRoot = File(tempDir, "allowed").also { it.mkdirs() }
        val outside = File(tempDir, "outside").also { it.mkdirs() }
        val connectionManager = GradleConnectionManager()
        val runtime = DefaultGradleMcpRuntime(connectionManager, BuildExecutionManager(connectionManager))
        val session = SessionProjectContext(
            workspaceProject = null,
            projectAccessPolicy = ProjectAccessPolicy.fromDirectories(listOf(allowedRoot)),
        )

        val error = shouldThrow<McpException> {
            connectionStatusPayload(runtime, mapOf("projectDirectory" to outside.path), session)
        }

        error.code shouldBe McpErrorCode.INVALID_ARGUMENT
        error.message shouldContain "outside the server's allowed project roots"
    }

    private fun closeTrackingConnection(
        tokenSource: org.gradle.tooling.CancellationTokenSource,
        connectionClosed: AtomicBoolean,
    ): ProjectConnection =
        Proxy.newProxyInstance(
            ProjectConnection::class.java.classLoader,
            arrayOf(ProjectConnection::class.java),
            InvocationHandler { _, method, _ ->
                when (method.name) {
                    "close" -> {
                        tokenSource.token().isCancellationRequested.shouldBeTrue()
                        connectionClosed.set(true)
                        null
                    }
                    else -> defaultProxyReturn(method)
                }
            },
        ) as ProjectConnection
}
