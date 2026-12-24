package com.example.gradle.mcp.server

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

class ServerCliOptionsTest {
    @Test
    fun `defaults to stdio`() {
        val options = ServerCliOptions.parse(emptyArray(), env = emptyMap())

        options.transport shouldBe McpTransport.STDIO
        options.showHelp shouldBe false
        options.http shouldBe HttpEndpoint()
        options.toolEntries.shouldBeNull()
    }

    @Test
    fun `parses streamable http transport and http alias`() {
        ServerCliOptions.parse(arrayOf("--transport=streamable-http")).transport shouldBe
            McpTransport.STREAMABLE_HTTP
        ServerCliOptions.parse(arrayOf("--transport=http")).transport shouldBe
            McpTransport.STREAMABLE_HTTP
        ServerCliOptions.parse(arrayOf("--transport=stdio")).transport shouldBe McpTransport.STDIO
    }

    @Test
    fun `parses http endpoint options`() {
        val options = ServerCliOptions.parse(
            arrayOf(
                "--transport=streamable-http",
                "--host=0.0.0.0",
                "--port=9000",
                "--path=/mcp/v1",
                "--allow-unauthenticated-remote",
            ),
        )

        options.http shouldBe HttpEndpoint(
            host = "0.0.0.0",
            port = 9000,
            path = "/mcp/v1",
            allowUnauthenticatedRemote = true,
        )
    }

    @Test
    fun `streamable http rejects non-loopback host without explicit opt-in`() {
        val error = shouldThrow<IllegalArgumentException> {
            ServerCliOptions.parse(
                arrayOf("--transport=streamable-http", "--host=0.0.0.0"),
            )
        }

        error.message shouldContain "--allow-unauthenticated-remote"
    }

    @Test
    fun `help bypasses remote bind validation`() {
        val options = ServerCliOptions.parse(
            arrayOf("--transport=streamable-http", "--host=0.0.0.0", "--help"),
        )

        options.showHelp shouldBe true
    }

    @Test
    fun `streamable http accepts loopback host without explicit opt-in`() {
        val options = ServerCliOptions.parse(
            arrayOf("--transport=streamable-http", "--host=127.0.0.1"),
        )

        options.http.allowUnauthenticatedRemote shouldBe false
    }

    @Test
    fun `non-loopback http endpoint is allowed when transport is stdio`() {
        val options = ServerCliOptions.parse(
            arrayOf("--transport=stdio", "--host=0.0.0.0"),
        )

        options.http.host shouldBe "0.0.0.0"
    }

    @Test
    fun `unauthenticated remote flag does not take a value`() {
        shouldThrow<IllegalArgumentException> {
            ServerCliOptions.parse(arrayOf("--allow-unauthenticated-remote=true"))
        }
    }


    @Test
    fun `streamable http accepts bearer token on non-loopback host`() {
        val token = "0123456789abcdef"
        val options = ServerCliOptions.parse(
            arrayOf(
                "--transport=streamable-http",
                "--host=0.0.0.0",
                "--bearer-token=$token",
            ),
        )

        options.http.bearerToken shouldBe token
        options.http.allowUnauthenticatedRemote shouldBe false
    }

    @Test
    fun `bearer token environment variable is used when the flag is absent`() {
        val token = "environment-token-123"
        val options = ServerCliOptions.parse(
            arrayOf("--transport=streamable-http"),
            env = mapOf(ServerCliOptions.HTTP_BEARER_TOKEN_ENV to token),
        )

        options.http.bearerToken shouldBe token
    }

    @Test
    fun `bearer token flag overrides the environment variable`() {
        val cliToken = "cli-token-123456789"
        val options = ServerCliOptions.parse(
            arrayOf("--transport=streamable-http", "--bearer-token=$cliToken"),
            env = mapOf(ServerCliOptions.HTTP_BEARER_TOKEN_ENV to "environment-token-123"),
        )

        options.http.bearerToken shouldBe cliToken
    }

    @Test
    fun `rejects bearer token conflicts and weak shapes`() {
        shouldThrow<IllegalArgumentException> {
            ServerCliOptions.parse(
                arrayOf("--allow-unauthenticated-remote", "--bearer-token=0123456789abcdef"),
            )
        }
        shouldThrow<IllegalArgumentException> {
            ServerCliOptions.parse(arrayOf("--bearer-token=short"))
        }
        shouldThrow<IllegalArgumentException> {
            ServerCliOptions.parse(arrayOf("--bearer-token=token with spaces"))
        }
    }


    @Test
    fun `malformed bearer token environment is ignored outside streamable http serving`() {
        val malformed = mapOf(ServerCliOptions.HTTP_BEARER_TOKEN_ENV to "short")

        ServerCliOptions.parse(emptyArray(), env = malformed).http.bearerToken.shouldBeNull()
        ServerCliOptions.parse(arrayOf("--help"), env = malformed).showHelp shouldBe true
        ServerCliOptions.parse(
            arrayOf("--transport=streamable-http", "--help"),
            env = malformed,
        ).showHelp shouldBe true
    }

    @Test
    fun `malformed bearer token environment still fails streamable http serving`() {
        shouldThrow<IllegalArgumentException> {
            ServerCliOptions.parse(
                arrayOf("--transport=streamable-http"),
                env = mapOf(ServerCliOptions.HTTP_BEARER_TOKEN_ENV to "short"),
            )
        }
    }

    @Test
    fun `parses allowed hosts and origins as comma separated lists`() {
        val options = ServerCliOptions.parse(
            arrayOf(
                "--transport=streamable-http",
                "--allowed-hosts=example.com, mcp.example.com",
                "--allowed-origins=example.com",
            ),
        )

        options.http.allowedHosts shouldBe listOf("example.com", "mcp.example.com")
        options.http.allowedOrigins shouldBe listOf("example.com")
    }

    @Test
    fun `help flag sets showHelp`() {
        ServerCliOptions.parse(arrayOf("--help")).showHelp shouldBe true
        ServerCliOptions.parse(arrayOf("-h")).showHelp shouldBe true
    }

    @Test
    fun `rejects unknown options`() {
        shouldThrow<IllegalArgumentException> {
            ServerCliOptions.parse(arrayOf("--bogus"))
        }
        shouldThrow<IllegalArgumentException> {
            ServerCliOptions.parse(arrayOf("positional"))
        }
    }

    @Test
    fun `rejects unknown transport`() {
        shouldThrow<IllegalArgumentException> {
            ServerCliOptions.parse(arrayOf("--transport=sse"))
        }
    }

    @Test
    fun `rejects option without value`() {
        shouldThrow<IllegalArgumentException> {
            ServerCliOptions.parse(arrayOf("--transport"))
        }
        shouldThrow<IllegalArgumentException> {
            ServerCliOptions.parse(arrayOf("--host="))
        }
        shouldThrow<IllegalArgumentException> {
            ServerCliOptions.parse(arrayOf("--tools"))
        }
        shouldThrow<IllegalArgumentException> {
            ServerCliOptions.parse(arrayOf("--tools="))
        }
    }

    @Test
    fun `tools flag overrides the environment variable and trims entries`() {
        val options = ServerCliOptions.parse(
            arrayOf("--tools= minimal , gradle_connect , ,"),
            env = mapOf(ServerCliOptions.TOOLS_ENV to "gradle_run_tasks"),
        )

        options.toolEntries shouldBe listOf("minimal", "gradle_connect")
    }

    @Test
    fun `blank tools environment variable is unset`() {
        val options = ServerCliOptions.parse(
            emptyArray(),
            env = mapOf(ServerCliOptions.TOOLS_ENV to "   "),
        )

        options.toolEntries.shouldBeNull()
    }

    @Test
    fun `tools environment variable is used when the flag is absent`() {
        val options = ServerCliOptions.parse(
            emptyArray(),
            env = mapOf(ServerCliOptions.TOOLS_ENV to "minimal"),
        )

        options.toolEntries shouldBe listOf("minimal")
    }


    @Test
    fun `parses repeated allowed project roots and server-wide disconnect opt-in`(@TempDir tempDir: File) {
        val rootA = File(tempDir, "root-a").also { it.mkdirs() }
        val rootB = File(tempDir, "root-b").also { it.mkdirs() }

        val options = ServerCliOptions.parse(
            arrayOf(
                "--allowed-project-root=${rootA.path}",
                "--allowed-project-root=${rootB.path}",
                "--allow-server-wide-disconnect",
            ),
        )

        options.allowedProjectRoots shouldBe listOf(rootA.canonicalFile, rootB.canonicalFile)
        options.allowServerWideDisconnect shouldBe true
    }

    @Test
    fun `rejects missing allowed project root and values on server-wide disconnect flag`(@TempDir tempDir: File) {
        shouldThrow<IllegalArgumentException> {
            ServerCliOptions.parse(arrayOf("--allowed-project-root=${File(tempDir, "missing").path}"))
        }
        shouldThrow<IllegalArgumentException> {
            ServerCliOptions.parse(arrayOf("--allow-server-wide-disconnect=true"))
        }
    }

    @Test
    fun `usage documents the tools and streamable http security flags`() {
        ServerCliOptions.USAGE shouldContain "--tools=<list>"
        ServerCliOptions.USAGE shouldContain ServerCliOptions.TOOLS_ENV
        ServerCliOptions.USAGE shouldContain "--allow-unauthenticated-remote"
        ServerCliOptions.USAGE shouldContain "--bearer-token=<token>"
        ServerCliOptions.USAGE shouldContain ServerCliOptions.HTTP_BEARER_TOKEN_ENV
        ServerCliOptions.USAGE shouldContain "--allowed-project-root=<path>"
        ServerCliOptions.USAGE shouldContain "--allow-server-wide-disconnect"
    }

    @Test
    fun `rejects invalid ports`() {
        shouldThrow<IllegalArgumentException> {
            ServerCliOptions.parse(arrayOf("--port=abc"))
        }
        shouldThrow<IllegalArgumentException> {
            ServerCliOptions.parse(arrayOf("--port=0"))
        }
        shouldThrow<IllegalArgumentException> {
            ServerCliOptions.parse(arrayOf("--port=70000"))
        }
    }

    @Test
    fun `rejects path without leading slash`() {
        shouldThrow<IllegalArgumentException> {
            ServerCliOptions.parse(arrayOf("--path=mcp"))
        }
    }
}
