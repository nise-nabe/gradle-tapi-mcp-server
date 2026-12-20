package com.example.gradle.mcp.protocol

import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.modelcontextprotocol.kotlin.sdk.server.Server
import io.modelcontextprotocol.kotlin.sdk.server.ServerOptions
import io.modelcontextprotocol.kotlin.sdk.types.Implementation
import io.modelcontextprotocol.kotlin.sdk.types.LoggingLevel
import io.modelcontextprotocol.kotlin.sdk.types.ServerCapabilities
import org.junit.jupiter.api.Test

class SessionLogLevelStoreTest {
    private fun newServer(name: String): Server = Server(
        serverInfo = Implementation(name = name, version = "test"),
        options = ServerOptions(capabilities = ServerCapabilities()),
    )

    @Test
    fun `accepts everything before setLevel`() {
        val server = newServer("unset")
        try {
            LoggingLevel.entries.forEach { level ->
                SessionLogLevelStore.accepts(server, level).shouldBeTrue()
            }
        } finally {
            SessionLogLevelStore.clear(server)
        }
    }

    @Test
    fun `accepts only the threshold level and higher after setLevel`() {
        val server = newServer("warning")
        try {
            SessionLogLevelStore.setMinLevel(server, LoggingLevel.Warning)
            SessionLogLevelStore.accepts(server, LoggingLevel.Debug).shouldBeFalse()
            SessionLogLevelStore.accepts(server, LoggingLevel.Info).shouldBeFalse()
            SessionLogLevelStore.accepts(server, LoggingLevel.Notice).shouldBeFalse()
            SessionLogLevelStore.accepts(server, LoggingLevel.Warning).shouldBeTrue()
            SessionLogLevelStore.accepts(server, LoggingLevel.Error).shouldBeTrue()
            SessionLogLevelStore.accepts(server, LoggingLevel.Emergency).shouldBeTrue()
        } finally {
            SessionLogLevelStore.clear(server)
        }
    }

    @Test
    fun `thresholds are independent per server and cleared on close`() {
        val serverA = newServer("a")
        val serverB = newServer("b")
        try {
            SessionLogLevelStore.setMinLevel(serverA, LoggingLevel.Error)
            SessionLogLevelStore.accepts(serverA, LoggingLevel.Warning).shouldBeFalse()
            SessionLogLevelStore.accepts(serverB, LoggingLevel.Warning).shouldBeTrue()

            SessionLogLevelStore.clear(serverA)
            SessionLogLevelStore.accepts(serverA, LoggingLevel.Debug).shouldBeTrue()
        } finally {
            SessionLogLevelStore.clear(serverA)
            SessionLogLevelStore.clear(serverB)
        }
    }
}
