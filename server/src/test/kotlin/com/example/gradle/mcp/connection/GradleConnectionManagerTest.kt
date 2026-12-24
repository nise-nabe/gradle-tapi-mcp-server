package com.example.gradle.mcp.connection

import com.example.gradle.mcp.protocol.McpErrorCode
import com.example.gradle.mcp.protocol.McpException
import com.example.gradle.mcp.support.defaultProxyReturn
import com.example.gradle.mcp.support.getModelCountingConnection
import com.example.gradle.mcp.support.noopProjectConnection
import com.example.gradle.mcp.support.seedCountingConnections
import com.example.gradle.mcp.support.seedNoopConnections
import com.example.gradle.mcp.support.statusBool
import com.example.gradle.mcp.support.statusStr
import com.example.gradle.mcp.support.withWorkspaceDirectory
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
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
import java.util.concurrent.atomic.AtomicReference

class GradleConnectionManagerTest {
    private val manager = GradleConnectionManager()

    @Test
    fun `status reports disconnected initially`() {
        val status = manager.status()

        status.statusBool("connected").shouldBeFalse()
        status.statusStr("projectDirectory").shouldBeNull()
        status.statusStr("gradleVersion").shouldBeNull()
        status.statusStr("versionInfo").shouldBeNull()
        status.statusStr("javaHome").shouldBeNull()
        status.statusStr("javaVersion").shouldBeNull()
        status.statusBool("runtimeStackAvailable").shouldBeFalse()
    }

    @Test
    fun `status returns seeded runtime stack without calling getModel`() {
        val getModelCalls = AtomicInteger(0)
        val snapshot = BuildEnvironmentSnapshot(
            gradleVersion = "9.6",
            gradleUserHome = "/gradle/home",
            javaHome = "/jdk/home",
            javaVersion = "21.0.2",
            jvmArguments = listOf("-Xmx2g"),
            versionInfo = "Gradle 9.6\nBuild time: 2026-01-01",
        )
        manager.seedConnectionForTests(getModelCountingConnection(getModelCalls), environment = snapshot)

        val status = manager.status()

        status.statusBool("connected").shouldBeTrue()
        status.statusStr("gradleVersion") shouldBe "9.6"
        status.statusStr("versionInfo") shouldBe "Gradle 9.6\nBuild time: 2026-01-01"
        status.statusStr("javaHome") shouldBe "/jdk/home"
        status.statusStr("javaVersion") shouldBe "21.0.2"
        status.statusBool("runtimeStackAvailable").shouldBeTrue()
        getModelCalls.get() shouldBe 0
    }

    @Test
    fun `status omits versionInfo when snapshot has none`() {
        manager.seedConnectionForTests(
            getModelCountingConnection(),
            environment = BuildEnvironmentSnapshot(
                gradleVersion = "8.14",
                gradleUserHome = "/gradle/home",
                javaHome = "/jdk/home",
                javaVersion = "21.0.2",
                jvmArguments = emptyList(),
            ),
        )

        manager.status().statusStr("versionInfo").shouldBeNull()
    }

    @Test
    fun `status reports connected without runtime stack when cache is missing`() {
        val getModelCalls = AtomicInteger(0)
        manager.seedConnectionForTests(getModelCountingConnection(getModelCalls))

        val status = manager.status()

        status.statusBool("connected").shouldBeTrue()
        status.statusStr("gradleVersion").shouldBeNull()
        status.statusStr("versionInfo").shouldBeNull()
        status.statusStr("javaHome").shouldBeNull()
        status.statusStr("javaVersion").shouldBeNull()
        status.statusBool("runtimeStackAvailable").shouldBeFalse()
        getModelCalls.get() shouldBe 0
    }

    @Test
    fun `status refreshes missing cached environment when refresh is true`(@TempDir javaHome: File) {
        File(javaHome, "release").writeText("JAVA_VERSION=\"21.0.2\"\n")
        val getModelCalls = AtomicInteger(0)
        val connection = com.example.gradle.mcp.connection.support.projectConnectionProxy(
            getModelCalls = getModelCalls,
            buildEnvironment = com.example.gradle.mcp.connection.support.buildEnvironmentProxy(
                com.example.gradle.mcp.connection.support.BuildEnvironmentProxyOptions(
                    javaHome = javaHome.path,
                    gradleVersion = "9.6.1",
                    versionInfo = "Gradle 9.6.1",
                ),
            ),
            launcher = com.example.gradle.mcp.connection.support.recordingBuildLauncher().launcher,
        )
        manager.seedConnectionForTests(connection, environment = null)

        val status = manager.status(refresh = true)

        status.statusBool("runtimeStackAvailable").shouldBeTrue()
        status.statusStr("gradleVersion") shouldBe "9.6.1"
        getModelCalls.get() shouldBe 1
        manager.cachedEnvironment(File("."))?.gradleVersion shouldBe "9.6.1"
    }

    @Test
    fun `status does not refresh missing cached environment by default`() {
        val getModelCalls = AtomicInteger(0)
        manager.seedConnectionForTests(getModelCountingConnection(getModelCalls), environment = null)

        manager.status(refresh = false).statusBool("runtimeStackAvailable").shouldBeFalse()
        getModelCalls.get() shouldBe 0
    }

    @Test
    fun `cacheEnvironmentSnapshot updates status without reconnecting`() {
        manager.seedConnectionForTests(getModelCountingConnection(), environment = null)

        manager.cacheEnvironmentSnapshot(
            File("."),
            BuildEnvironmentSnapshot(
                gradleVersion = "9.6.1",
                gradleUserHome = null,
                javaHome = "/jdk/home",
                javaVersion = "21.0.2",
                jvmArguments = emptyList(),
            ),
        )

        val status = manager.status()
        status.statusBool("runtimeStackAvailable").shouldBeTrue()
        status.statusStr("gradleVersion") shouldBe "9.6.1"
    }

    @Test
    fun `disconnect clears runtime stack from status`() {
        manager.seedConnectionForTests(
            getModelCountingConnection(),
            environment = BuildEnvironmentSnapshot(
                gradleVersion = "8.14",
                gradleUserHome = null,
                javaHome = "/jdk/home",
                javaVersion = "21.0.2",
                jvmArguments = emptyList(),
            ),
        )

        manager.disconnect()

        val status = manager.status()
        status.statusBool("connected").shouldBeFalse()
        status.statusBool("runtimeStackAvailable").shouldBeFalse()
        status.statusStr("gradleVersion").shouldBeNull()
        status.statusStr("versionInfo").shouldBeNull()
    }

    @Test
    fun `connect rejects missing project directory`() {
        val missingDirectory = File("build/tmp/nonexistent-project-dir").absolutePath

        val error = shouldThrow<McpException> {
            manager.ensureConnected(ConnectionConfig(projectDirectory = missingDirectory))
        }

        error.code shouldBe McpErrorCode.PROJECT_NOT_FOUND
        error.message shouldBe "Project directory does not exist: $missingDirectory"
    }

    @Test
    fun `withConnectionResult requires an active connection`() {
        val error = shouldThrow<McpException> {
            manager.withConnectionResult { }
        }

        error.code shouldBe McpErrorCode.NOT_CONNECTED
        error.message shouldBe
            "Not connected to a Gradle project. Call gradle_connect first or set GRADLE_PROJECT_DIR."
    }

    @Test
    fun `disconnect without connection returns null`() {
        manager.disconnect().shouldBeNull()
    }

    @Test
    fun `ensureConnected keeps other project connections`(@TempDir projectA: File, @TempDir projectB: File) {
        manager.seedCountingConnections(projectA, projectB)

        manager.connectedProjectDirectories().shouldHaveSize(2)
        manager.isConnected(projectA).shouldBeTrue()
        manager.isConnected(projectB).shouldBeTrue()

        manager.disconnect(projectA)
        manager.isConnected(projectA).shouldBeFalse()
        manager.isConnected(projectB).shouldBeTrue()
    }

    @Test
    fun `ensureConnected rejects mismatched Gradle settings for an existing connection`(@TempDir project: File) {
        manager.seedConnectionForTests(
            getModelCountingConnection(),
            projectDirectory = project,
            config = ConnectionConfig(
                projectDirectory = project.path,
                gradleVersion = "8.14",
            ),
        )

        val error = shouldThrow<McpException> {
            manager.ensureConnected(
                ConnectionConfig(
                    projectDirectory = project.path,
                    gradleVersion = "9.0",
                ),
            )
        }

        error.code shouldBe McpErrorCode.INVALID_ARGUMENT
        error.message shouldBe
            "Project ${project.canonicalFile.path} is already connected with different Gradle settings. " +
            "Call gradle_disconnect first or use matching gradleUserHome, gradleVersion, " +
            "and gradleInstallation."
    }

    @Test
    fun `ensureConnected accepts matching Gradle settings for an existing connection`(@TempDir project: File) {
        manager.seedConnectionForTests(
            getModelCountingConnection(),
            projectDirectory = project,
            config = ConnectionConfig(
                projectDirectory = project.path,
                gradleVersion = "8.14",
            ),
        )

        val info = manager.ensureConnected(
            ConnectionConfig(
                projectDirectory = project.path,
                gradleVersion = "8.14",
            ),
        )

        info.projectDirectory shouldBe project.canonicalFile.path
        info.state shouldBe "connected"
    }

    @Test
    fun `ensureConnected accepts equivalent gradleUserHome paths`(@TempDir project: File, @TempDir gradleHome: File) {
        manager.seedConnectionForTests(
            getModelCountingConnection(),
            projectDirectory = project,
            config = ConnectionConfig(
                projectDirectory = project.path,
                gradleUserHome = gradleHome.absolutePath,
            ),
        )

        val info = manager.ensureConnected(
            ConnectionConfig(
                projectDirectory = project.path,
                gradleUserHome = File(gradleHome.path).path,
            ),
        )

        info.state shouldBe "connected"
    }

    @Test
    fun `gradleUserHome prefers cached environment over connect config`(
        @TempDir project: File,
        @TempDir configHome: File,
        @TempDir envHome: File,
    ) {
        manager.seedConnectionForTests(
            getModelCountingConnection(),
            projectDirectory = project,
            environment = BuildEnvironmentSnapshot(
                gradleVersion = "9.8.0",
                gradleUserHome = envHome.absolutePath,
                javaHome = "/jdk",
                javaVersion = "17",
                jvmArguments = emptyList(),
            ),
            config = ConnectionConfig(
                projectDirectory = project.path,
                gradleUserHome = configHome.absolutePath,
            ),
        )

        manager.gradleUserHome(project)?.canonicalFile shouldBe envHome.canonicalFile
    }

    @Test
    fun `gradleUserHome falls back to connect config when environment missing`(
        @TempDir project: File,
        @TempDir configHome: File,
    ) {
        manager.seedConnectionForTests(
            getModelCountingConnection(),
            projectDirectory = project,
            environment = null,
            config = ConnectionConfig(
                projectDirectory = project.path,
                gradleUserHome = configHome.absolutePath,
            ),
        )

        manager.gradleUserHome(project)?.canonicalFile shouldBe configHome.canonicalFile
    }

    @Test
    fun `gradleUserHome is null when project is not connected`(@TempDir project: File) {
        manager.gradleUserHome(project).shouldBeNull()
    }

    @Test
    fun `ensureConnected accepts equivalent gradleInstallation paths`(
        @TempDir project: File,
        @TempDir gradleInstallation: File,
    ) {
        manager.seedConnectionForTests(
            getModelCountingConnection(),
            projectDirectory = project,
            config = ConnectionConfig(
                projectDirectory = project.path,
                gradleInstallation = gradleInstallation.absolutePath,
            ),
        )

        val info = manager.ensureConnected(
            ConnectionConfig(
                projectDirectory = project.path,
                gradleInstallation = File(gradleInstallation.path).path,
            ),
        )

        info.state shouldBe "connected"
    }

    @Test
    fun `disconnect finds connection after project directory is removed`(@TempDir project: File) {
        manager.seedCountingConnections(project)
        manager.isConnected(project).shouldBeTrue()

        project.deleteRecursively()
        val removedPath = project.absolutePath

        val disconnected = manager.disconnect(ProjectDirectoryResolver.bestEffortDirectory(removedPath))

        disconnected?.state shouldBe "disconnected"
        manager.isConnected(ProjectDirectoryResolver.bestEffortDirectory(removedPath)).shouldBeFalse()
    }

    @Test
    fun `status finds connection after project directory is removed`(@TempDir project: File) {
        val canonicalPath = project.canonicalFile.path
        manager.seedCountingConnections(project)
        project.deleteRecursively()

        manager.status(ProjectDirectoryResolver.bestEffortDirectory(canonicalPath)).statusBool("connected").shouldBeTrue()
    }

    @Test
    fun `status omits misleading legacy flat fields when default project is ambiguous`(
        @TempDir projectA: File,
        @TempDir projectB: File,
    ) {
        manager.seedCountingConnections(projectA, projectB)

        val status = manager.status()

        status.statusBool("connected").shouldBeFalse()
        status.statusBool("connectedAny").shouldBeTrue()
        status.statusStr("defaultProjectDirectory").shouldBeNull()
        status.statusStr("gradleVersion").shouldBeNull()
        (status["connections"] as List<*>).shouldHaveSize(2)
    }

    @Test
    fun `defaultProjectDirectory is null when multiple projects are connected without workspace env`(
        @TempDir projectA: File,
        @TempDir projectB: File,
    ) {
        manager.seedCountingConnections(projectA, projectB)
        manager.defaultProjectDirectory().shouldBeNull()
    }

    @Test
    fun `defaultProjectDirectory is null when workspace env is set but not connected`(
        @TempDir workspace: File,
        @TempDir connected: File,
    ) {
        withWorkspaceDirectory(workspace) {
            manager.seedCountingConnections(connected)
            manager.defaultProjectDirectory().shouldBeNull()
        }
    }

    @Test
    fun `status reports effective defaultProjectDirectory when workspace env is set but not connected`(
        @TempDir workspace: File,
        @TempDir connected: File,
    ) {
        withWorkspaceDirectory(workspace) {
            manager.seedCountingConnections(connected)

            val status = manager.status()

            status.statusStr("defaultProjectDirectory") shouldBe connected.canonicalFile.path
            status.statusStr("projectDirectory") shouldBe connected.canonicalFile.path
            status.statusBool("connected").shouldBeTrue()
        }
    }

    @Test
    fun `defaultProjectDirectory returns sole connection when only one project is connected`(@TempDir project: File) {
        manager.seedCountingConnections(project)
        manager.defaultProjectDirectory() shouldBe project.canonicalFile
    }

    @Test
    fun `status lists all connections when projectDirectory is omitted`(@TempDir projectA: File, @TempDir projectB: File) {
        manager.seedCountingConnections(projectA, projectB)
        (manager.status()["connections"] as List<*>).shouldHaveSize(2)
    }

    @Test
    fun `disconnect does not wait for long withConnectionResult block`() {
        manager.seedNoopConnections(File("."))

        val blockEntered = CountDownLatch(1)
        val releaseBlock = CountDownLatch(1)
        val disconnectCompleted = AtomicBoolean(false)

        val buildThread = Thread {
            manager.withConnectionResult {
                blockEntered.countDown()
                releaseBlock.await(5, TimeUnit.SECONDS)
            }
        }.apply { isDaemon = true }
        buildThread.start()
        blockEntered.await(5, TimeUnit.SECONDS).shouldBeTrue()

        val disconnectThread = Thread {
            manager.disconnect()
            disconnectCompleted.set(true)
        }.apply { isDaemon = true }
        disconnectThread.start()
        disconnectThread.join(2_000)

        disconnectCompleted.get().shouldBeTrue()
        releaseBlock.countDown()
        buildThread.join(2_000)
        buildThread.isAlive.shouldBeFalse()
    }

    @Test
    fun `physical close is deferred until an active connection use finishes`() {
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
        manager.seedConnectionForTests(connection)

        val blockEntered = CountDownLatch(1)
        val releaseBlock = CountDownLatch(1)
        val useThread = Thread {
            manager.withConnectionResult {
                blockEntered.countDown()
                releaseBlock.await(5, TimeUnit.SECONDS)
            }
        }.apply { isDaemon = true }
        useThread.start()
        blockEntered.await(5, TimeUnit.SECONDS).shouldBeTrue()

        manager.disconnect()
        closeCount.get() shouldBe 0

        releaseBlock.countDown()
        useThread.join(2_000)
        useThread.isAlive.shouldBeFalse()
        closeCount.get() shouldBe 1
    }

    @Test
    fun `withConnectionResult allows overlapping operations`() {
        manager.seedNoopConnections(File("."))

        val firstEntered = CountDownLatch(1)
        val releaseFirst = CountDownLatch(1)
        val firstThread = Thread {
            manager.withConnectionResult {
                firstEntered.countDown()
                releaseFirst.await(5, TimeUnit.SECONDS)
            }
        }.apply { isDaemon = true }
        firstThread.start()
        firstEntered.await(5, TimeUnit.SECONDS).shouldBeTrue()

        manager.withConnectionResult { 42 } shouldBe 42

        releaseFirst.countDown()
        firstThread.join(2_000)
    }

    @Test
    fun `disconnect allows reconnect after hung withConnectionResult block`() {
        val connection = getModelCountingConnection()
        manager.seedConnectionForTests(connection)

        val blockEntered = CountDownLatch(1)
        val releaseBlock = CountDownLatch(1)
        val hungThread = Thread {
            manager.withConnectionResult {
                blockEntered.countDown()
                releaseBlock.await(5, TimeUnit.SECONDS)
            }
        }.apply { isDaemon = true }
        hungThread.start()
        blockEntered.await(5, TimeUnit.SECONDS).shouldBeTrue()

        manager.disconnect()
        manager.seedConnectionForTests(connection)

        var secondOperationRan = false
        manager.withConnectionResult { secondOperationRan = true }
        secondOperationRan.shouldBeTrue()

        releaseBlock.countDown()
        hungThread.join(2_000)
    }

    @Test
    fun `withConnectionResult on different projects does not block each other`(
        @TempDir projectA: File,
        @TempDir projectB: File,
    ) {
        manager.seedCountingConnections(projectA, projectB)

        val blockEntered = CountDownLatch(1)
        val releaseBlock = CountDownLatch(1)
        val buildThread = Thread {
            manager.withConnectionResult(projectA) {
                blockEntered.countDown()
                releaseBlock.await(5, TimeUnit.SECONDS)
            }
        }.apply { isDaemon = true }
        buildThread.start()
        blockEntered.await(5, TimeUnit.SECONDS).shouldBeTrue()

        manager.withConnectionResult(projectB) { 42 } shouldBe 42

        releaseBlock.countDown()
        buildThread.join(2_000)
    }

    @Test
    fun `connect finishing after disconnectAll is closed and reported disconnected`(
        @TempDir project: File,
    ) {
        val connectReturned = CountDownLatch(1)
        val allowPooling = CountDownLatch(1)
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
        val manager = GradleConnectionManager { _, _, _ ->
            connectReturned.countDown()
            // Block between the disconnectAll-epoch capture and the pooling step so
            // the test can interleave disconnectAll deterministically.
            allowPooling.await(5, TimeUnit.SECONDS)
            connection to null
        }

        val resultRef = AtomicReference<ConnectionInfo>()
        val connectThread = Thread {
            resultRef.set(manager.ensureConnected(ConnectionConfig(projectDirectory = project.path)))
        }.apply { isDaemon = true }
        connectThread.start()

        connectReturned.await(5, TimeUnit.SECONDS).shouldBeTrue()
        manager.disconnectAll()
        allowPooling.countDown()
        connectThread.join(5_000)

        resultRef.get().shouldNotBeNull().state shouldBe "disconnected"
        manager.isConnected(project).shouldBeFalse()
        closeCount.get() shouldBe 1
    }

    @Test
    fun `project disconnect cancels an in-flight connect and prevents it from pooling`(@TempDir project: File) {
        val connectEntered = CountDownLatch(1)
        val releaseConnect = CountDownLatch(1)
        val manager = GradleConnectionManager { _, _, _ ->
            connectEntered.countDown()
            releaseConnect.await(5, TimeUnit.SECONDS)
            noopProjectConnection() to null
        }
        val cancellationTokenSource = GradleConnector.newCancellationTokenSource()
        val resultRef = AtomicReference<ConnectionInfo>()

        val connectThread = Thread {
            resultRef.set(
                manager.ensureConnected(
                    ConnectionConfig(projectDirectory = project.path),
                    hooks = ConnectHooks(cancellationTokenSource = cancellationTokenSource),
                ),
            )
        }.apply { isDaemon = true }
        connectThread.start()
        connectEntered.await(5, TimeUnit.SECONDS).shouldBeTrue()

        manager.disconnect(project)

        cancellationTokenSource.token().isCancellationRequested.shouldBeTrue()
        releaseConnect.countDown()
        connectThread.join(5_000)
        resultRef.get().shouldNotBeNull().state shouldBe "disconnected"
        manager.isConnected(project).shouldBeFalse()
    }

    @Test
    fun `disconnectAll cancels an in-flight connect`(@TempDir project: File) {
        val connectEntered = CountDownLatch(1)
        val releaseConnect = CountDownLatch(1)
        val manager = GradleConnectionManager { _, _, _ ->
            connectEntered.countDown()
            releaseConnect.await(5, TimeUnit.SECONDS)
            noopProjectConnection() to null
        }
        val cancellationTokenSource = GradleConnector.newCancellationTokenSource()

        val connectThread = Thread {
            manager.ensureConnected(
                ConnectionConfig(projectDirectory = project.path),
                hooks = ConnectHooks(cancellationTokenSource = cancellationTokenSource),
            )
        }.apply { isDaemon = true }
        connectThread.start()
        connectEntered.await(5, TimeUnit.SECONDS).shouldBeTrue()

        manager.disconnectAll()

        cancellationTokenSource.token().isCancellationRequested.shouldBeTrue()
        releaseConnect.countDown()
        connectThread.join(5_000)
    }

    @Test
    fun `disconnect cancels startup auto-connect download`(@TempDir project: File) {
        val connectEntered = CountDownLatch(1)
        val releaseConnect = CountDownLatch(1)
        val hooksRef = AtomicReference<ConnectHooks>()
        val manager = GradleConnectionManager { _, _, hooks ->
            hooksRef.set(hooks)
            connectEntered.countDown()
            releaseConnect.await(5, TimeUnit.SECONDS)
            noopProjectConnection() to null
        }
        val connectThread = Thread {
            manager.tryAutoConnectFromDirectory(project)
        }.apply { isDaemon = true }
        connectThread.start()
        connectEntered.await(5, TimeUnit.SECONDS).shouldBeTrue()

        try {
            manager.disconnect(project).shouldNotBeNull()

            hooksRef.get().shouldNotBeNull()
                .cancellationTokenSource.shouldNotBeNull()
                .token().isCancellationRequested.shouldBeTrue()
        } finally {
            releaseConnect.countDown()
            connectThread.join(5_000)
        }
        manager.isConnected(project).shouldBeFalse()
    }

    @Test
    fun `disconnect by unrelated session does not cancel an in-flight connect`(@TempDir project: File) {
        val connectEntered = CountDownLatch(1)
        val releaseConnect = CountDownLatch(1)
        val manager = GradleConnectionManager { _, _, _ ->
            connectEntered.countDown()
            releaseConnect.await(5, TimeUnit.SECONDS)
            noopProjectConnection() to null
        }
        val owner = SessionProjectContext(workspaceProject = null)
        val unrelated = SessionProjectContext(workspaceProject = null)
        val cancellationTokenSource = GradleConnector.newCancellationTokenSource()

        val connectThread = Thread {
            manager.ensureConnected(
                ConnectionConfig(projectDirectory = project.path),
                hooks = ConnectHooks(cancellationTokenSource = cancellationTokenSource),
                holder = owner,
            )
        }.apply { isDaemon = true }
        connectThread.start()
        connectEntered.await(5, TimeUnit.SECONDS).shouldBeTrue()

        manager.disconnect(project, unrelated).shouldBeNull()

        cancellationTokenSource.token().isCancellationRequested.shouldBeFalse()
        releaseConnect.countDown()
        connectThread.join(5_000)
        manager.isConnected(project).shouldBeTrue()
    }

    @Test
    fun `a failed concurrent connect does not hide another in-flight connect`(@TempDir project: File) {
        val firstEntered = CountDownLatch(1)
        val secondEntered = CountDownLatch(1)
        val releaseFirst = CountDownLatch(1)
        val releaseSecond = CountDownLatch(1)
        val attempts = AtomicInteger(0)
        val manager = GradleConnectionManager { _, _, _ ->
            if (attempts.incrementAndGet() == 1) {
                firstEntered.countDown()
                releaseFirst.await(5, TimeUnit.SECONDS)
                throw RuntimeException("first connect failed")
            }
            secondEntered.countDown()
            releaseSecond.await(5, TimeUnit.SECONDS)
            noopProjectConnection() to null
        }
        val session = SessionProjectContext(workspaceProject = null)

        val firstThread = Thread {
            runCatching {
                manager.ensureConnected(ConnectionConfig(projectDirectory = project.path), holder = session)
            }
        }.apply { isDaemon = true }
        val secondThread = Thread {
            manager.ensureConnected(ConnectionConfig(projectDirectory = project.path), holder = session)
        }.apply { isDaemon = true }
        firstThread.start()
        firstEntered.await(5, TimeUnit.SECONDS).shouldBeTrue()
        secondThread.start()
        secondEntered.await(5, TimeUnit.SECONDS).shouldBeTrue()

        releaseFirst.countDown()
        firstThread.join(5_000)

        manager.hasInflightConnect(project, session).shouldBeTrue()

        releaseSecond.countDown()
        secondThread.join(5_000)
        manager.isConnected(project).shouldBeTrue()
    }

    @Test
    fun `ensureConnected propagates opener failure and does not pool`(@TempDir project: File) {
        val manager = GradleConnectionManager { _, _, _ ->
            throw RuntimeException("distribution download failed")
        }

        val error = shouldThrow<RuntimeException> {
            manager.ensureConnected(ConnectionConfig(projectDirectory = project.path))
        }

        error.message shouldBe "distribution download failed"
        manager.isConnected(project).shouldBeFalse()
        manager.status(project).statusBool("connected").shouldBeFalse()
        manager.status(project).statusBool("connecting").shouldBeFalse()
    }

    @Test
    fun `status reports connecting while a connect is in flight`(@TempDir project: File) {
        val connectEntered = CountDownLatch(1)
        val releaseConnect = CountDownLatch(1)
        val manager = GradleConnectionManager { _, _, _ ->
            connectEntered.countDown()
            releaseConnect.await(5, TimeUnit.SECONDS)
            noopProjectConnection() to null
        }

        val connectThread = Thread {
            manager.ensureConnected(ConnectionConfig(projectDirectory = project.path))
        }.apply { isDaemon = true }
        connectThread.start()
        connectEntered.await(5, TimeUnit.SECONDS).shouldBeTrue()

        // status echoes the caller-supplied directory, so pass the canonical
        // path: on Windows @TempDir may contain 8.3 short names (RUNNER~1).
        val inFlight = manager.status(project.canonicalFile)
        inFlight.statusBool("connected").shouldBeFalse()
        inFlight.statusBool("connecting").shouldBeTrue()
        inFlight.statusStr("projectDirectory") shouldBe project.canonicalFile.path

        @Suppress("UNCHECKED_CAST")
        val connections = manager.status()["connections"] as List<Map<String, Any?>>
        connections.single { it["projectDirectory"] == project.canonicalFile.path }["connecting"] shouldBe true

        releaseConnect.countDown()
        connectThread.join(5_000)

        manager.status(project).statusBool("connected").shouldBeTrue()
        manager.status(project).statusBool("connecting").shouldBeFalse()
    }

    @Test
    fun `disconnect by one holder retains the pooled connection for the other session`(
        @TempDir project: File,
    ) {
        val manager = GradleConnectionManager { _, _, _ -> noopProjectConnection() to null }
        val sessionA = SessionProjectContext(workspaceProject = null)
        val sessionB = SessionProjectContext(workspaceProject = null)
        val config = ConnectionConfig(projectDirectory = project.path)
        manager.ensureConnected(config, holder = sessionA)
        manager.ensureConnected(config, holder = sessionB)

        val info = manager.disconnect(project, sessionB)

        info.shouldNotBeNull()
        info.state shouldBe "disconnected"
        info.retainedByOtherSessions.shouldBeTrue()
        info.closedPooledConnection.shouldBeFalse()
        manager.isConnected(project).shouldBeTrue()
    }

    @Test
    fun `disconnect closes the pooled connection when the last holder releases it`(
        @TempDir project: File,
    ) {
        val manager = GradleConnectionManager { _, _, _ -> noopProjectConnection() to null }
        val sessionA = SessionProjectContext(workspaceProject = null)
        val sessionB = SessionProjectContext(workspaceProject = null)
        val config = ConnectionConfig(projectDirectory = project.path)
        manager.ensureConnected(config, holder = sessionA)
        manager.ensureConnected(config, holder = sessionB)

        manager.disconnect(project, sessionB)
        val info = manager.disconnect(project, sessionA)

        info.shouldNotBeNull()
        info.closedPooledConnection.shouldBeTrue()
        manager.isConnected(project).shouldBeFalse()
    }

    @Test
    fun `disconnect without a session closes the pooled connection unconditionally`(
        @TempDir project: File,
    ) {
        val manager = GradleConnectionManager { _, _, _ -> noopProjectConnection() to null }
        val sessionA = SessionProjectContext(workspaceProject = null)
        manager.ensureConnected(
            ConnectionConfig(projectDirectory = project.path),
            holder = sessionA,
        )

        val info = manager.disconnect(project)

        info.shouldNotBeNull()
        manager.isConnected(project).shouldBeFalse()
    }

    @Test
    fun `attachAmbientHolder holds seeded projects already in the pool`(@TempDir project: File) {
        val manager = GradleConnectionManager()
        manager.seedConnectionForTests(noopProjectConnection(), projectDirectory = project)
        val ambientSession = SessionProjectContext(
            workspaceProject = null,
            seedProjectDirectories = listOf(project),
        )
        val otherSession = SessionProjectContext(workspaceProject = null)

        manager.attachAmbientHolder(ambientSession)
        val info = manager.disconnect(project, otherSession)

        info.shouldNotBeNull()
        info.retainedByOtherSessions.shouldBeTrue()
        manager.isConnected(project).shouldBeTrue()
    }

    @Test
    fun `resolveRequired lazily holds an ambient connection that arrived after session creation`(
        @TempDir project: File,
    ) {
        val manager = GradleConnectionManager()
        val ambientSession = SessionProjectContext(workspaceProject = project)
        val otherSession = SessionProjectContext(workspaceProject = null)
        manager.attachAmbientHolder(ambientSession)
        manager.seedConnectionForTests(noopProjectConnection(), projectDirectory = project)

        ProjectDirectoryResolver.resolveRequired(emptyMap(), manager, ambientSession)
        val info = manager.disconnect(project, otherSession)

        info.shouldNotBeNull()
        info.retainedByOtherSessions.shouldBeTrue()
        manager.isConnected(project).shouldBeTrue()
    }

    @Test
    fun `releaseSession prevents late auto-connect from retaining a closed session`(
        @TempDir project: File,
    ) {
        val connectStarted = CountDownLatch(1)
        val allowConnect = CountDownLatch(1)
        val manager = GradleConnectionManager { _, _, _ ->
            connectStarted.countDown()
            allowConnect.await(5, TimeUnit.SECONDS)
            noopProjectConnection() to null
        }
        val closingSession = SessionProjectContext(workspaceProject = null)
        val connectThread = Thread {
            manager.tryAutoConnectFromDirectory(project, holder = closingSession)
        }
        connectThread.start()
        connectStarted.await(5, TimeUnit.SECONDS).shouldBeTrue()

        manager.releaseSession(closingSession)
        allowConnect.countDown()
        connectThread.join(5_000)

        val otherSession = SessionProjectContext(workspaceProject = null)
        manager.ensureConnected(ConnectionConfig(projectDirectory = project.path), holder = otherSession)
        val info = manager.disconnect(project, otherSession)

        info.shouldNotBeNull()
        info.closedPooledConnection.shouldBeTrue()
        manager.isConnected(project).shouldBeFalse()
    }

    @Test
    fun `releaseSession during in-flight connect does not leave the connection pooled`(
        @TempDir project: File,
    ) {
        val connectStarted = CountDownLatch(1)
        val allowConnect = CountDownLatch(1)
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
        val manager = GradleConnectionManager { _, _, _ ->
            connectStarted.countDown()
            allowConnect.await(5, TimeUnit.SECONDS)
            connection to null
        }
        val closingSession = SessionProjectContext(workspaceProject = null)
        val resultRef = AtomicReference<ConnectionInfo>()
        val connectThread = Thread {
            resultRef.set(
                manager.ensureConnected(
                    ConnectionConfig(projectDirectory = project.path),
                    holder = closingSession,
                ),
            )
        }.apply { isDaemon = true }
        connectThread.start()
        connectStarted.await(5, TimeUnit.SECONDS).shouldBeTrue()

        manager.releaseSession(closingSession)
        allowConnect.countDown()
        connectThread.join(5_000)

        resultRef.get().shouldNotBeNull().state shouldBe "disconnected"
        manager.isConnected(project).shouldBeFalse()
        closeCount.get() shouldBe 1
    }

    @Test
    fun `releaseSession splits close preparation and blocking completion across the project lock`(
        @TempDir project: File,
    ) {
        val manager = GradleConnectionManager { _, _, _ -> noopProjectConnection() to null }
        val session = SessionProjectContext(workspaceProject = null)
        manager.ensureConnected(ConnectionConfig(projectDirectory = project.path), holder = session)
        val projectLock = ProjectLifecycleLock.forProject(project)
        val prepareHeldProjectLock = AtomicBoolean(false)
        val completionHeldProjectLock = AtomicBoolean(true)

        manager.releaseSession(
            session,
            preparePhysicalClose = {
                prepareHeldProjectLock.set(Thread.holdsLock(projectLock))
            },
            beforePhysicalClose = {
                completionHeldProjectLock.set(Thread.holdsLock(projectLock))
            },
        )

        prepareHeldProjectLock.get().shouldBeTrue()
        completionHeldProjectLock.get().shouldBeFalse()
    }

    @Test
    fun `releaseSession runs the close callback only for physically closed projects`(
        @TempDir project: File,
    ) {
        val manager = GradleConnectionManager { _, _, _ -> noopProjectConnection() to null }
        val sessionA = SessionProjectContext(workspaceProject = null)
        val sessionB = SessionProjectContext(workspaceProject = null)
        val config = ConnectionConfig(projectDirectory = project.path)
        manager.ensureConnected(config, holder = sessionA)
        manager.ensureConnected(config, holder = sessionB)
        var closeCallbacks = 0

        manager.releaseSession(sessionB) { closeCallbacks++ }
        closeCallbacks shouldBe 0
        manager.isConnected(project).shouldBeTrue()

        manager.releaseSession(sessionA) { closingDirectory ->
            closingDirectory shouldBe project.canonicalFile
            closeCallbacks++
        }

        closeCallbacks shouldBe 1
        manager.isConnected(project).shouldBeFalse()
    }

    @Test
    fun `releaseSession keeps unheld connections pooled when close is disabled`(@TempDir project: File) {
        val manager = GradleConnectionManager { _, _, _ -> noopProjectConnection() to null }
        val session = SessionProjectContext(workspaceProject = null)
        manager.ensureConnected(
            ConnectionConfig(projectDirectory = project.path),
            holder = session,
        )

        manager.releaseSession(session, closeUnheldConnections = false)

        // Shared-server behavior: the pooled connection outlives the session
        // and a later session re-attaches to it instead of reconnecting.
        manager.isConnected(project).shouldBeTrue()
        val reconnector = SessionProjectContext(workspaceProject = null)
        manager.attachHolderIfConnected(project, reconnector).shouldBeTrue()
        manager.releaseSession(reconnector, closeUnheldConnections = false)
        manager.isConnected(project).shouldBeTrue()
    }

    @Test
    fun `releaseSession closes pooled connections left without holders`(@TempDir project: File) {
        val manager = GradleConnectionManager { _, _, _ -> noopProjectConnection() to null }
        val session = SessionProjectContext(workspaceProject = null)
        manager.ensureConnected(
            ConnectionConfig(projectDirectory = project.path),
            holder = session,
        )

        manager.releaseSession(session)

        manager.isConnected(project).shouldBeFalse()
    }

    @Test
    fun `releaseSession keeps connections still held by another session`(@TempDir project: File) {
        val manager = GradleConnectionManager { _, _, _ -> noopProjectConnection() to null }
        val sessionA = SessionProjectContext(workspaceProject = null)
        val sessionB = SessionProjectContext(workspaceProject = null)
        val config = ConnectionConfig(projectDirectory = project.path)
        manager.ensureConnected(config, holder = sessionA)
        manager.ensureConnected(config, holder = sessionB)

        manager.releaseSession(sessionB)

        manager.isConnected(project).shouldBeTrue()
    }

    @Test
    fun `statusForSession lists only session-known projects`(
        @TempDir projectA: File,
        @TempDir projectB: File,
    ) {
        val manager = GradleConnectionManager()
        manager.seedNoopConnections(projectA, projectB)
        val session = SessionProjectContext(
            workspaceProject = null,
            seedProjectDirectories = listOf(projectA),
        )

        val status = manager.statusForSession(session)

        @Suppress("UNCHECKED_CAST")
        val connections = status["connections"] as List<Map<String, Any?>>
        connections.map { it["projectDirectory"] } shouldBe listOf(projectA.canonicalFile.path)
        status["defaultProjectDirectory"] shouldBe projectA.canonicalFile.path
        status["connected"] shouldBe true
    }

    @Test
    fun `statusForSession lists the workspace once after reconnecting it`(
        @TempDir workspace: File,
    ) {
        val manager = GradleConnectionManager()
        manager.seedNoopConnections(workspace)
        val session = SessionProjectContext(workspaceProject = workspace)
        session.onConnected(workspace)

        val status = manager.statusForSession(session)

        @Suppress("UNCHECKED_CAST")
        val connections = status["connections"] as List<Map<String, Any?>>
        connections.map { it["projectDirectory"] } shouldBe listOf(workspace.canonicalFile.path)
        connections.shouldHaveSize(1)
        status["defaultProjectDirectory"] shouldBe workspace.canonicalFile.path
        status["connected"] shouldBe true
    }
}
