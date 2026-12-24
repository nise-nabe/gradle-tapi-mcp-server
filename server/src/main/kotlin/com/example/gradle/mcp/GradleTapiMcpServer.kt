package com.example.gradle.mcp

import com.example.gradle.mcp.build.BuildExecutionManager
import com.example.gradle.mcp.build.registerBuildTools
import com.example.gradle.mcp.cache.registerCacheTools
import com.example.gradle.mcp.connection.GradleConnectionManager
import com.example.gradle.mcp.connection.ProjectAccessPolicy
import com.example.gradle.mcp.connection.ProjectDirectoryResolver
import com.example.gradle.mcp.connection.SessionProjectContext
import com.example.gradle.mcp.connection.closePhysicalConnections
import com.example.gradle.mcp.connection.registerConnectionTools
import com.example.gradle.mcp.connection.registerJavaRuntimeTools
import com.example.gradle.mcp.dependency.registerDependencySourceTools
import com.example.gradle.mcp.model.registerModelTools
import com.example.gradle.mcp.model.resolution.registerDependencyResolutionTools
import com.example.gradle.mcp.protocol.QueryStrippingPathSegmentMatcher
import com.example.gradle.mcp.protocol.SessionLogLevelStore
import com.example.gradle.mcp.protocol.ToolSelection
import com.example.gradle.mcp.protocol.registerGradleTapiResources
import com.example.gradle.mcp.protocol.registerSelectedTools
import com.example.gradle.mcp.server.EofSignalingInputStream
import com.example.gradle.mcp.server.McpTransport
import com.example.gradle.mcp.server.ServerCliOptions
import com.example.gradle.mcp.server.captureProtocolStdout
import com.example.gradle.mcp.server.serveStreamableHttp
import io.ktor.server.routing.RoutingContext
import io.ktor.utils.io.streams.asInput
import io.modelcontextprotocol.kotlin.sdk.server.Server
import io.modelcontextprotocol.kotlin.sdk.server.ServerOptions
import io.modelcontextprotocol.kotlin.sdk.server.ServerSession
import io.modelcontextprotocol.kotlin.sdk.server.StdioServerTransport
import io.modelcontextprotocol.kotlin.sdk.types.EmptyResult
import io.modelcontextprotocol.kotlin.sdk.types.Implementation
import io.modelcontextprotocol.kotlin.sdk.types.Method
import io.modelcontextprotocol.kotlin.sdk.types.ServerCapabilities
import io.modelcontextprotocol.kotlin.sdk.types.SetLevelRequest
import kotlinx.coroutines.CompletableJob
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.io.asSink
import kotlinx.io.buffered
import kotlin.time.Duration.Companion.minutes
import java.io.PrintStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean

fun runGradleTapiMcpServer(options: ServerCliOptions = ServerCliOptions()) {
    val projectAccessPolicy = ProjectAccessPolicy.fromDirectories(options.allowedProjectRoots)
    ProjectDirectoryResolver.workspaceFromEnvironment()?.let(projectAccessPolicy::requireAllowed)

    val connectionManager = GradleConnectionManager()
    val buildExecutionManager = BuildExecutionManager(connectionManager)
    val serverScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val runtime = DefaultGradleMcpRuntime(connectionManager, buildExecutionManager)

    val shutdownOnce = AtomicBoolean(false)
    suspend fun shutdownRuntime() {
        if (!shutdownOnce.compareAndSet(false, true)) {
            return
        }
        runCatching {
            closePhysicalConnections(
                connectionManager = connectionManager,
                buildExecutionManager = buildExecutionManager,
                projectDirectory = null,
                terminal = true,
                detachConnections = { connectionManager.detachAll() },
            )
        }
        runCatching { runtime.shutdownDependencySources() }
        runCatching { serverScope.cancel() }
    }

    // Reject a bad --tools list before a transport is bound, so the process
    // exits on stderr and stdio stdout stays free of MCP frames. Close the
    // probe so its onClose handler releases the session. The served server is
    // still created when the transport starts, after auto-connect is launched.
    val toolSelection = options.toolEntries?.let(::ToolSelection)
    if (toolSelection != null) {
        closeServer(
            createGradleTapiServer(
                runtime = runtime,
                serverScope = serverScope,
                toolSelection = toolSelection,
            ),
        )
    }

    when (options.transport) {
        McpTransport.STDIO -> {
            // Capture the real stdout for JSON-RPC before any Tooling API
            // call: the Gradle distribution installer writes progress to
            // System.out, which is redirected to stderr from here on.
            val protocolOut = captureProtocolStdout()
            // Detached: a first-time distribution download must not delay
            // the transport startup (initialize would be unanswered).
            val autoConnectEpoch = connectionManager.currentDisconnectAllEpoch()
            serverScope.launch(Dispatchers.IO) {
                connectionManager.tryAutoConnectFromEnvironment(
                    expectedDisconnectAllEpoch = autoConnectEpoch,
                )
            }
            serveStdio(runtime, serverScope, ::shutdownRuntime, protocolOut, toolSelection, projectAccessPolicy)
        }
        McpTransport.STREAMABLE_HTTP -> {
            val autoConnectEpoch = connectionManager.currentDisconnectAllEpoch()
            serverScope.launch(Dispatchers.IO) {
                connectionManager.tryAutoConnectFromEnvironment(
                    expectedDisconnectAllEpoch = autoConnectEpoch,
                )
            }
            serveStreamableHttp(
                endpoint = options.http,
                newServer = { context ->
                    // A session close may have released the startup workspace
                    // since the previous session. Reconnecting with the new
                    // session as holder keeps the ambient default available
                    // even when teardown wins the handoff race.
                    val session = sessionFromHttpContext(
                        context = context,
                        projectAccessPolicy = projectAccessPolicy,
                        allowServerWideDisconnect = options.allowServerWideDisconnect,
                    )
                    val sessionAutoConnectEpoch = connectionManager.currentDisconnectAllEpoch()
                    serverScope.launch(Dispatchers.IO) {
                        connectionManager.tryAutoConnectFromEnvironment(
                            holder = session,
                            expectedDisconnectAllEpoch = sessionAutoConnectEpoch,
                        )
                    }
                    createGradleTapiServer(
                        runtime = runtime,
                        serverScope = serverScope,
                        session = session,
                        toolSelection = toolSelection,
                        closeConnectionsOnLastSessionClose = false,
                    )
                },
                shutdownRuntime = ::shutdownRuntime,
                projectAccessPolicy = projectAccessPolicy,
            )
        }
    }
}

/**
 * Builds the per-session project context for an incoming HTTP session. The
 * X-Gradle-Project-Dir request header (sent on the initialize POST by clients
 * that support custom headers) seeds the session default project up front.
 * Tools resolve it as the session default before any `gradle_connect` call,
 * but no connection is created here: only GRADLE_PROJECT_DIR triggers
 * startup auto-connect, and operations still need an explicit connect.
 */
internal fun sessionFromHttpContext(
    context: RoutingContext,
    projectAccessPolicy: ProjectAccessPolicy = ProjectAccessPolicy.UNRESTRICTED,
    allowServerWideDisconnect: Boolean = true,
): SessionProjectContext {
    val seed = context.call.request.headers[HTTP_PROJECT_DIRECTORY_HEADER]
        ?.takeIf { it.isNotBlank() }
        ?.let { ProjectDirectoryResolver.bestEffortDirectory(it.trim()) }
    return SessionProjectContext(
        seedProjectDirectories = listOfNotNull(seed),
        projectAccessPolicy = projectAccessPolicy,
        allowServerWideDisconnect = allowServerWideDisconnect,
    )
}

internal const val HTTP_PROJECT_DIRECTORY_HEADER = "X-Gradle-Project-Dir"

internal fun createGradleTapiServer(
    runtime: GradleMcpRuntime,
    serverScope: CoroutineScope,
    session: SessionProjectContext = SessionProjectContext(),
    toolSelection: ToolSelection? = null,
    closeConnectionsOnLastSessionClose: Boolean = true,
): Server {
    runtime.connectionManager.attachAmbientHolder(session)
    val server = Server(
        serverInfo = Implementation(
            name = "gradle-tapi-mcp-server",
            version = mcpServerVersion(),
        ),
        instructions = SERVER_INSTRUCTIONS,
        options = ServerOptions(
            capabilities = ServerCapabilities(
                tools = ServerCapabilities.Tools(),
                logging = ServerCapabilities.Logging,
                resources = ServerCapabilities.Resources(
                    subscribe = false,
                    listChanged = false,
                ),
            ),
            resourceTemplateMatcherFactory = QueryStrippingPathSegmentMatcher.factory,
        ).apply {
            timeout = 30.minutes
        },
    )

    // Server.onClose does not run when an individual streamable-HTTP session
    // ends, so hook each connected ServerSession as well. Pooled connections
    // stay alive while other sessions still hold them.
    val releasedHolders = AtomicBoolean(false)
    fun releaseSessionHolders() {
        if (releasedHolders.compareAndSet(false, true)) {
            SessionLogLevelStore.clear(server)
            runtime.connectionManager.releaseSession(
                session,
                preparePhysicalClose = { projectDirectory ->
                    runtime.buildExecutionManager.prepareDisconnect(projectDirectory)
                },
                beforePhysicalClose = { projectDirectory ->
                    runtime.buildExecutionManager.completeDisconnect(projectDirectory)
                },
                // In streamable-HTTP mode the server is a long-lived shared
                // process: pooled Gradle connections outlive client sessions
                // (explicit gradle_disconnect and server shutdown still close
                // them), so reconnecting clients reuse warm connections
                // instead of paying a reconnect per session.
                closeUnheldConnections = closeConnectionsOnLastSessionClose,
            )
        }
    }
    val hookedSessions = mutableSetOf<ServerSession>()
    server.onConnect {
        val newSessions = synchronized(hookedSessions) {
            server.sessions.values.filter { it !in hookedSessions }
                .also { hookedSessions.addAll(it) }
        }
        newSessions.forEach { serverSession ->
            // kotlin-sdk 0.16.0 implements no logging/setLevel handler, so
            // register one per session: the threshold is stored per server
            // (= per session here) and log notifications below it are dropped
            // in ClientConnectionBuildNotifier.
            serverSession.setRequestHandler<SetLevelRequest>(Method.Defined.LoggingSetLevel) { request, _ ->
                SessionLogLevelStore.setMinLevel(server, request.level)
                EmptyResult()
            }
            serverSession.onClose {
                if (server.sessions.isEmpty()) {
                    releaseSessionHolders()
                }
            }
        }
    }
    server.onClose {
        releaseSessionHolders()
    }

    try {
        server.registerSelectedTools(toolSelection) {
            registerGradleTools(this, runtime, serverScope, session)
        }
        // Resources call the same payload functions as the tools and stay registered
        // when a tool is omitted from --tools.
        with(runtime) {
            server.registerGradleTapiResources(session)
        }
    } catch (exception: Exception) {
        closeServer(server)
        throw exception
    }
    return server
}

private fun closeServer(server: Server) {
    runCatching { runBlocking { server.close() } }
}

private fun registerGradleTools(
    server: Server,
    runtime: GradleMcpRuntime,
    serverScope: CoroutineScope,
    session: SessionProjectContext,
) {
    with(runtime) {
        server.registerConnectionTools(serverScope, session)
        server.registerJavaRuntimeTools(serverScope, session)
        server.registerCacheTools(serverScope, session)
        server.registerModelTools(serverScope, session)
        server.registerDependencyResolutionTools(serverScope, session)
        server.registerBuildTools(serverScope, session)
        server.registerDependencySourceTools(serverScope, session)
    }
}

private fun serveStdio(
    runtime: GradleMcpRuntime,
    serverScope: CoroutineScope,
    shutdownRuntime: suspend () -> Unit,
    protocolOut: PrintStream,
    toolSelection: ToolSelection?,
    projectAccessPolicy: ProjectAccessPolicy = ProjectAccessPolicy.UNRESTRICTED,
) {
    val transportClosed = CountDownLatch(1)
    val server = createGradleTapiServer(
        runtime,
        serverScope,
        session = SessionProjectContext(projectAccessPolicy = projectAccessPolicy),
        toolSelection = toolSelection,
    )
    val transport = StdioServerTransport(
        input = EofSignalingInputStream(System.`in`, transportClosed).asInput(),
        output = protocolOut.asSink().buffered(),
    ) {
        scope = serverScope
        ioDispatcher = Dispatchers.IO
    }

    suspend fun shutdown() {
        runCatching { server.close() }
        transportClosed.countDown()
        shutdownRuntime()
    }

    Runtime.getRuntime().addShutdownHook(Thread { runBlocking { shutdown() } })

    runBlocking {
        val session = server.createSession(transport)
        val done = Job()
        session.onClose { done.complete() }
        try {
            transportClosed.await()
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        } finally {
            shutdown()
            awaitSessionClose(done, SESSION_CLOSE_TIMEOUT_MS)
        }
    }
}

/**
 * Waits for the session's onClose callback so transport teardown can finish,
 * bounded so a session that never fires onClose cannot hang the JVM forever.
 */
internal suspend fun awaitSessionClose(done: CompletableJob, timeoutMs: Long): Boolean =
    withTimeoutOrNull(timeoutMs) {
        done.join()
        true
    } ?: false

private const val SESSION_CLOSE_TIMEOUT_MS = 10_000L

private const val SERVER_INSTRUCTIONS =
    "Start with gradle_get_project_overview to learn the project's structure and task counts. " +
        "Run gradle_run_tasks or gradle_run_tests to execute builds; for long runs set background=true " +
        "and poll gradle_get_build_status (or read the builds/{buildId}/status resource) until finished, " +
        "and use gradle_cancel_build to stop a running build."

private fun mcpServerVersion(): String =
    GradleTapiMcpServerLauncher::class.java.`package`?.implementationVersion ?: "dev"
