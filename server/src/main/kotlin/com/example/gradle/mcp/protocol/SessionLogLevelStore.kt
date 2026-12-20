package com.example.gradle.mcp.protocol

import io.modelcontextprotocol.kotlin.sdk.server.Server
import io.modelcontextprotocol.kotlin.sdk.types.LoggingLevel
import java.util.concurrent.ConcurrentHashMap

/**
 * Per-server minimum log level set by `logging/setLevel`.
 *
 * The Kotlin MCP SDK 0.16.0 does not implement `logging/setLevel`, so the
 * server registers its own handler and stores the requested threshold here.
 * One [Server] instance serves one stdio session or one streamable-HTTP
 * session, so keying by server keeps thresholds session-scoped. Entries are
 * removed when the session close hook runs, so HTTP sessions do not leak.
 */
internal object SessionLogLevelStore {
    private val minLevels = ConcurrentHashMap<Server, LoggingLevel>()

    fun setMinLevel(server: Server, level: LoggingLevel) {
        minLevels[server] = level
    }

    /**
     * MCP `logging/setLevel` semantics: once a level is set, the server sends
     * messages at that level and higher. [LoggingLevel] enum order is
     * ascending severity (Debug lowest, Emergency highest). Before any
     * `setLevel` request every message is sent.
     */
    fun accepts(server: Server, level: LoggingLevel): Boolean {
        val min = minLevels[server] ?: return true
        return level.ordinal >= min.ordinal
    }

    fun clear(server: Server) {
        minLevels.remove(server)
    }
}
