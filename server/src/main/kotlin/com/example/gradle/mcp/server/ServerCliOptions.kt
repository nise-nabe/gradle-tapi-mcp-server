package com.example.gradle.mcp.server

import java.io.File

/**
 * Command-line options for the MCP server process.
 *
 * stdout is reserved for MCP JSON-RPC when serving on stdio, so the launcher
 * reports parse errors on stderr and only prints usage to stdout for --help.
 */
enum class McpTransport {
    STDIO,
    STREAMABLE_HTTP,
}

data class HttpEndpoint(
    val host: String = "127.0.0.1",
    val port: Int = 8080,
    val path: String = "/mcp",
    val allowedHosts: List<String>? = null,
    val allowedOrigins: List<String>? = null,
    val allowUnauthenticatedRemote: Boolean = false,
    val bearerToken: String? = null,
)

data class ServerCliOptions(
    val transport: McpTransport = McpTransport.STDIO,
    val http: HttpEndpoint = HttpEndpoint(),
    val showHelp: Boolean = false,
    /**
     * Trimmed `--tools` / `GRADLE_TAPI_TOOLS` entries. `null` registers every tool.
     * An empty list is present and fails at startup.
     */
    val toolEntries: List<String>? = null,
    /** Canonical project roots clients may use; null leaves project selection unrestricted. */
    val allowedProjectRoots: List<File>? = null,
    /** Permits streamable-HTTP sessions to close every server connection with gradle_disconnect(all=true). */
    val allowServerWideDisconnect: Boolean = false,
) {
    companion object {
        const val TOOLS_ENV: String = "GRADLE_TAPI_TOOLS"
        const val HTTP_BEARER_TOKEN_ENV: String = "GRADLE_TAPI_HTTP_BEARER_TOKEN"

        val USAGE: String = """
            Usage: java -jar gradle-tapi-mcp-server-<version>.jar [options]

              --transport=<stdio|streamable-http>  MCP transport to serve (default: stdio).
                                                   "http" is accepted as an alias of streamable-http.
              --host=<host>                        bind host for streamable-http (default: 127.0.0.1)
              --port=<port>                        bind port for streamable-http (default: 8080)
              --path=<path>                        endpoint path for streamable-http (default: /mcp)
              --allowed-hosts=<h1,h2,...>          Host header values allowed by DNS rebinding protection
              --allowed-origins=<o1,o2,...>        Origin header values allowed by DNS rebinding protection
              --allow-unauthenticated-remote       allow streamable-http on a non-loopback host without authentication
              --bearer-token=<token>               require Authorization: Bearer <token> for streamable-http.
                                                   Overrides $HTTP_BEARER_TOKEN_ENV; use the environment
                                                   variable to avoid exposing the token in the process list.
              --allowed-project-root=<path>        Restrict all project access to this root or its children.
                                                   Repeatable; applies to every transport.
              --allow-server-wide-disconnect       Let streamable-http sessions use gradle_disconnect(all=true)
              --tools=<list>                       Comma-separated tool names and/or profiles to register.
                                                   Profiles: all (default), minimal. Overrides $TOOLS_ENV.
              -h, --help                           print this help and exit
        """.trimIndent()

        fun parse(args: Array<String>, env: Map<String, String> = System.getenv()): ServerCliOptions {
            var transport = McpTransport.STDIO
            var host = HttpEndpoint().host
            var port = HttpEndpoint().port
            var path = HttpEndpoint().path
            var allowedHosts: List<String>? = null
            var allowedOrigins: List<String>? = null
            var allowUnauthenticatedRemote = false
            var bearerTokenFromCli = false
            var bearerTokenCli: String? = null
            var showHelp = false
            var toolsFromCli = false
            var toolsCli: String? = null
            val allowedProjectRoots = mutableListOf<File>()
            var allowServerWideDisconnect = false

            for (arg in args) {
                val option = arg.substringBefore('=')
                val value = arg.substringAfter('=', "")
                when (option) {
                    "-h", "--help" -> showHelp = true
                    "--transport" -> transport = parseTransport(value.requireValue(option))
                    "--host" -> host = value.requireValue(option)
                    "--port" -> port = parsePort(value.requireValue(option))
                    "--path" -> path = parsePath(value.requireValue(option))
                    "--allowed-hosts" -> allowedHosts = value.requireValue(option).toNameList(option)
                    "--allowed-origins" -> allowedOrigins = value.requireValue(option).toNameList(option)
                    "--allow-unauthenticated-remote" -> {
                        require(arg == option) { "--allow-unauthenticated-remote does not take a value" }
                        allowUnauthenticatedRemote = true
                    }
                    "--allowed-project-root" -> allowedProjectRoots += parseProjectRoot(value.requireValue(option))
                    "--allow-server-wide-disconnect" -> {
                        require(arg == option) { "--allow-server-wide-disconnect does not take a value" }
                        allowServerWideDisconnect = true
                    }
                    "--bearer-token" -> {
                        bearerTokenFromCli = true
                        bearerTokenCli = value.requireValue(option)
                    }
                    "--tools" -> {
                        toolsFromCli = true
                        toolsCli = value.requireValue(option)
                    }
                    else -> throw IllegalArgumentException("Unknown option: $arg")
                }
            }

            val servingHttp = transport == McpTransport.STREAMABLE_HTTP && !showHelp
            val bearerToken = bearerToken(
                bearerTokenFromCli,
                bearerTokenCli,
                if (servingHttp) env else emptyMap(),
            )
            require(!(allowUnauthenticatedRemote && bearerToken != null)) {
                "--allow-unauthenticated-remote cannot be combined with --bearer-token or $HTTP_BEARER_TOKEN_ENV"
            }
            val http = HttpEndpoint(
                host = host,
                port = port,
                path = path,
                allowedHosts = allowedHosts,
                allowedOrigins = allowedOrigins,
                allowUnauthenticatedRemote = allowUnauthenticatedRemote,
                bearerToken = bearerToken,
            )
            if (!showHelp && transport == McpTransport.STREAMABLE_HTTP) {
                validateStreamableHttpBind(http)
            }
            return ServerCliOptions(
                transport = transport,
                http = http,
                showHelp = showHelp,
                toolEntries = toolEntries(toolsFromCli, toolsCli, env),
                allowedProjectRoots = allowedProjectRoots
                    .distinctBy { it.absolutePath }
                    .ifEmpty { null },
                allowServerWideDisconnect = allowServerWideDisconnect,
            )
        }

        /** CLI wins over [HTTP_BEARER_TOKEN_ENV]. A blank environment variable is unset. */
        private fun bearerToken(fromCli: Boolean, cliValue: String?, env: Map<String, String>): String? {
            val token = if (fromCli) {
                cliValue
            } else {
                env[HTTP_BEARER_TOKEN_ENV]?.takeUnless { it.isBlank() }
            } ?: return null
            require(token.length >= 16) {
                "Bearer tokens must contain at least 16 characters"
            }
            require(token.all { it in '!'..'~' }) {
                "Bearer tokens must contain only printable ASCII characters without whitespace"
            }
            return token
        }

        /**
         * `--tools` wins over [TOOLS_ENV]. A blank environment variable is unset.
         * A present value that trims to no entries is an empty selection.
         */
        private fun toolEntries(fromCli: Boolean, cliValue: String?, env: Map<String, String>): List<String>? {
            val raw = if (fromCli) {
                cliValue
            } else {
                env[TOOLS_ENV]?.takeUnless { it.isBlank() }
            } ?: return null
            return raw.split(',').map { it.trim() }.filter { it.isNotEmpty() }
        }

        private fun parseTransport(value: String): McpTransport = when (value) {
            "stdio" -> McpTransport.STDIO
            "http", "streamable-http" -> McpTransport.STREAMABLE_HTTP
            else -> throw IllegalArgumentException(
                "Unknown transport: $value (expected stdio or streamable-http)",
            )
        }

        private fun parsePort(value: String): Int {
            val port = value.toIntOrNull()
                ?: throw IllegalArgumentException("Invalid port: $value")
            require(port in 1..65535) { "Port out of range: $port" }
            return port
        }

        private fun parsePath(value: String): String {
            require(value.startsWith("/")) { "--path must start with '/': $value" }
            return value
        }

        private fun parseProjectRoot(value: String): File {
            val directory = File(value).absoluteFile
            require(directory.isDirectory) { "--allowed-project-root is not a directory: $value" }
            return directory.canonicalFile
        }

        private fun String.requireValue(option: String): String =
            ifEmpty { throw IllegalArgumentException("$option requires a value: $option=<value>") }

        private fun String.toNameList(option: String): List<String> =
            split(',').map { it.trim() }.filter { it.isNotEmpty() }
                .also { require(it.isNotEmpty()) { "$option requires at least one entry" } }
    }
}
