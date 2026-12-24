package com.example.gradle.mcp.server

import com.example.gradle.mcp.connection.ProjectAccessPolicy
import com.example.gradle.mcp.connection.ProjectDirectoryResolver
import com.example.gradle.mcp.HTTP_PROJECT_DIRECTORY_HEADER
import com.example.gradle.mcp.protocol.McpException
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.ApplicationCallPipeline
import io.ktor.server.application.call
import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import io.ktor.server.request.header
import io.ktor.server.request.httpMethod
import io.ktor.server.request.path
import io.ktor.server.response.header
import io.ktor.server.response.respondText
import io.ktor.server.routing.RoutingContext
import io.modelcontextprotocol.kotlin.sdk.server.Server
import io.modelcontextprotocol.kotlin.sdk.server.mcpStreamableHttp
import kotlinx.coroutines.runBlocking
import java.net.InetAddress
import java.security.MessageDigest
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
    projectAccessPolicy: ProjectAccessPolicy = ProjectAccessPolicy.UNRESTRICTED,
) {
    validateStreamableHttpBind(endpoint)
    val engine = embeddedServer(CIO, port = endpoint.port, host = endpoint.host) {
        endpoint.bearerToken?.let { expectedToken ->
            intercept(ApplicationCallPipeline.Setup) {
                if (!isAuthorizedBearer(call, expectedToken)) {
                    call.response.header(HttpHeaders.WWWAuthenticate, "Bearer")
                    call.respondText(
                        text = "{\"error\":\"unauthorized\"}",
                        contentType = ContentType.Application.Json,
                        status = HttpStatusCode.Unauthorized,
                    )
                    finish()
                }
            }
        }
        intercept(ApplicationCallPipeline.Setup) {
            if (call.request.httpMethod == HttpMethod.Post && call.request.path() == endpoint.path) {
                val seed = call.request.header(HTTP_PROJECT_DIRECTORY_HEADER)
                    ?.takeIf { it.isNotBlank() }
                if (seed != null) {
                    val rejection = try {
                        projectAccessPolicy.requireAllowed(ProjectDirectoryResolver.bestEffortDirectory(seed.trim()))
                        null
                    } catch (e: McpException) {
                        e.message
                    }
                    if (rejection != null) {
                        call.respondText(
                            text = rejection,
                            contentType = ContentType.Text.Plain,
                            status = HttpStatusCode.Forbidden,
                        )
                        finish()
                    }
                }
            }
        }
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
            if (endpoint.bearerToken == null) {
                System.err.println(
                    "WARNING: streamable-http is bound to non-loopback host '${endpoint.host}'. " +
                        "The server has no authentication: anyone who can reach this port can run " +
                        "arbitrary Gradle tasks (i.e. execute code) in connected projects. Bind to " +
                        "127.0.0.1 or configure bearer authentication behind TLS.",
                )
            } else {
                System.err.println(
                    "WARNING: streamable-http uses bearer authentication over cleartext HTTP. " +
                        "Front non-loopback deployments with TLS so the token and build traffic are protected.",
                )
            }
        }
        engine.start(wait = true)
    } finally {
        runBlocking { shutdownRuntime() }
    }
}

// Loopback binding is the default safety boundary for streamable-http. Without
// bearer authentication, a reachable non-loopback bind exposes task execution to
// the network. Unknown/unresolvable hosts count as non-loopback so the rejection
// is never silently skipped.
internal fun validateStreamableHttpBind(endpoint: HttpEndpoint) {
    require(
        endpoint.allowUnauthenticatedRemote ||
            endpoint.bearerToken != null ||
            isLoopbackBindHost(endpoint.host),
    ) {
        "Refusing to bind unauthenticated streamable-http to non-loopback host '${endpoint.host}'. " +
            "Bind to 127.0.0.1, configure --bearer-token (or GRADLE_TAPI_HTTP_BEARER_TOKEN), " +
            "or pass --allow-unauthenticated-remote."
    }
}

private fun isAuthorizedBearer(call: ApplicationCall, expectedToken: String): Boolean {
    val authorization = call.request.header(HttpHeaders.Authorization) ?: return false
    val prefix = "Bearer "
    if (!authorization.startsWith(prefix, ignoreCase = true)) return false
    val presented = authorization.substring(prefix.length)
    return MessageDigest.isEqual(
        presented.toByteArray(Charsets.UTF_8),
        expectedToken.toByteArray(Charsets.UTF_8),
    )
}

internal fun isLoopbackBindHost(host: String): Boolean =
    try {
        InetAddress.getByName(host).isLoopbackAddress
    } catch (_: Exception) {
        false
    }
