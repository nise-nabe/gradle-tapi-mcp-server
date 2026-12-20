package com.example.gradle.mcp.server

import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import io.ktor.server.routing.RoutingContext
import io.modelcontextprotocol.kotlin.sdk.server.Server
import io.modelcontextprotocol.kotlin.sdk.server.mcpStreamableHttp
import kotlinx.coroutines.runBlocking
import java.net.InetAddress
import kotlin.time.Duration.Companion.seconds

/**
 * Serves MCP over Streamable HTTP until the JVM exits or the engine is stopped.
 *
 * Every client session gets its own [Server] from [newServer]; all sessions share the
 * Gradle runtime captured by the factory (connection pool and build registry are
 * process-wide, matching stdio mode). Per-session state such as the session's
 * default project lives in the SessionProjectContext created inside [newServer].
 *
 * The SSE heartbeat keeps the standalone GET stream (the only channel for
 * server-initiated notifications in JSON-response mode) alive through proxies
 * and idle timeouts.
 *
 * Known upstream limitation (observed with kotlin-sdk 0.15.0; not yet re-verified
 * against the 0.16.0 session manager): `mcpStreamableHttp` creates the transport
 * and calls `newServer` before validating that a POST is an initialize request,
 * so repeated session-id-less POSTs that are rejected with 400 may leave unclosed
 * Server/session objects behind until the process ends.
 */
internal fun serveStreamableHttp(
    endpoint: HttpEndpoint,
    newServer: (RoutingContext) -> Server,
    shutdownRuntime: suspend () -> Unit,
) {
    validateStreamableHttpBind(endpoint)
    val engine = embeddedServer(CIO, port = endpoint.port, host = endpoint.host) {
        mcpStreamableHttp(
            path = endpoint.path,
            allowedHosts = endpoint.allowedHosts,
            allowedOrigins = endpoint.allowedOrigins,
            sseHeartbeatConfig = { period = 15.seconds },
        ) {
            newServer(this)
        }
    }
    Runtime.getRuntime().addShutdownHook(Thread { runBlocking { shutdownRuntime() } })
    try {
        System.err.println(
            "gradle-tapi-mcp-server serving MCP streamable-http on " +
                "http://${endpoint.host}:${endpoint.port}${endpoint.path}",
        )
        if (!isLoopbackBindHost(endpoint.host)) {
            System.err.println(
                "WARNING: streamable-http is bound to non-loopback host '${endpoint.host}'. " +
                    "The server has no authentication: anyone who can reach this port can run " +
                    "arbitrary Gradle tasks (i.e. execute code) in connected projects. Bind to " +
                    "127.0.0.1 or front it with authenticated TLS.",
            )
        }
        engine.start(wait = true)
    } finally {
        runBlocking { shutdownRuntime() }
    }
}

// Loopback binding is the default safety boundary for streamable-http: the server
// has no authentication, so a reachable non-loopback bind exposes task execution
// to the network. Unknown/unresolvable hosts count as non-loopback so the
// rejection is never silently skipped.
internal fun validateStreamableHttpBind(endpoint: HttpEndpoint) {
    require(endpoint.allowUnauthenticatedRemote || isLoopbackBindHost(endpoint.host)) {
        "Refusing to bind unauthenticated streamable-http to non-loopback host '${endpoint.host}'. " +
            "Bind to 127.0.0.1 or pass --allow-unauthenticated-remote."
    }
}

internal fun isLoopbackBindHost(host: String): Boolean =
    try {
        InetAddress.getByName(host).isLoopbackAddress
    } catch (_: Exception) {
        false
    }
