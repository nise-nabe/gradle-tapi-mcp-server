package com.example.gradle.mcp

import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.string.shouldStartWith
import org.junit.jupiter.api.Assertions.fail
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.io.IOException
import java.net.ServerSocket
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.charset.StandardCharsets
import java.time.Duration
import java.util.concurrent.TimeUnit
import java.util.concurrent.Executors

class GradleTapiMcpServerLauncherSmokeTest {
    @Test
    fun `launcher keeps stdout json only on initialize`() {
        val jar = projectJar()
        val process = ProcessBuilder("java", "-jar", jar.absolutePath)
            .directory(projectRoot())
            .redirectError(ProcessBuilder.Redirect.DISCARD)
            .start()

        val writer = process.outputStream.bufferedWriter(StandardCharsets.UTF_8)
        writer.write(
            """{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2024-11-05","capabilities":{},"clientInfo":{"name":"smoke","version":"1.0.0"}}}""",
        )
        writer.write("\n")
        writer.write("""{"jsonrpc":"2.0","method":"notifications/initialized"}""")
        writer.write("\n")
        writer.flush()

        val executor = Executors.newSingleThreadExecutor()
        val firstLine = try {
            executor.submit<String?> {
                process.inputStream.bufferedReader(StandardCharsets.UTF_8).readLine()
            }.get(30, TimeUnit.SECONDS)
        } finally {
            executor.shutdownNow()
        }
        process.destroyForcibly()
        process.waitFor(5, TimeUnit.SECONDS)

        firstLine.shouldNotBeNull()
        firstLine shouldStartWith "{"
        firstLine shouldContain "\"jsonrpc\""
        firstLine shouldContain "\"resources\""
        firstLine shouldContain "\"instructions\""
        firstLine shouldContain "gradle_get_project_overview"
        firstLine shouldNotContain "kotlin-logging"
    }

    @Test
    fun `unknown tools option exits on stderr and writes nothing to stdout`() {
        val jar = projectJar()
        val process = ProcessBuilder("java", "-jar", jar.absolutePath, "--tools=not-a-tool")
            .directory(projectRoot())
            .start()
        try {
            val finished = process.waitFor(30, TimeUnit.SECONDS)
            if (!finished) {
                fail<Nothing>("server did not exit after an unknown --tools name")
            }
            process.exitValue() shouldBe 2
            val stdout = process.inputStream.bufferedReader(StandardCharsets.UTF_8).readText()
            val stderr = process.errorStream.bufferedReader(StandardCharsets.UTF_8).readText()
            stdout shouldBe ""
            stderr shouldContain "Unknown tool or profile name(s): not-a-tool"
            stderr shouldContain "Valid profiles: all, minimal"
            stderr shouldContain "gradle_run_tasks"
            stderr shouldContain "gradle_get_project_overview"
            stderr shouldNotContain "\"jsonrpc\""
        } finally {
            process.destroyForcibly()
            process.waitFor(5, TimeUnit.SECONDS)
        }
    }

    @Test
    fun `streamable http non-loopback bind requires explicit opt-in`() {
        val jar = projectJar()
        val process = ProcessBuilder(
            "java", "-jar", jar.absolutePath,
            "--transport=streamable-http",
            "--host=0.0.0.0",
            "--port=${freePort()}",
        )
            .directory(projectRoot())
            .start()
        try {
            val finished = process.waitFor(30, TimeUnit.SECONDS)
            if (!finished) {
                fail<Nothing>("server did not exit after a non-loopback bind without opt-in")
            }
            process.exitValue() shouldBe 2
            val stdout = process.inputStream.bufferedReader(StandardCharsets.UTF_8).readText()
            val stderr = process.errorStream.bufferedReader(StandardCharsets.UTF_8).readText()
            stdout shouldBe ""
            stderr shouldContain "Refusing to bind unauthenticated streamable-http to non-loopback host '0.0.0.0'"
            stderr shouldContain "--allow-unauthenticated-remote"
        } finally {
            process.destroyForcibly()
            process.waitFor(5, TimeUnit.SECONDS)
        }
    }


    @Test
    fun `streamable http help succeeds without remote bind opt-in`() {
        val jar = projectJar()
        val process = ProcessBuilder(
            "java", "-jar", jar.absolutePath,
            "--transport=streamable-http",
            "--host=0.0.0.0",
            "--help",
        )
            .directory(projectRoot())
            .start()
        try {
            val finished = process.waitFor(30, TimeUnit.SECONDS)
            if (!finished) {
                fail<Nothing>("server did not exit after --help")
            }
            process.exitValue() shouldBe 0
            val stdout = process.inputStream.bufferedReader(StandardCharsets.UTF_8).readText()
            stdout shouldContain "Usage: java -jar gradle-tapi-mcp-server-<version>.jar"
            stdout shouldContain "--allow-unauthenticated-remote"
            stdout shouldNotContain "Refusing to bind unauthenticated streamable-http"
        } finally {
            process.destroyForcibly()
            process.waitFor(5, TimeUnit.SECONDS)
        }
    }

    @Test
    fun `launcher serves initialize over streamable http`() {
        val jar = projectJar()
        val port = freePort()
        val process = ProcessBuilder(
            "java", "-jar", jar.absolutePath,
            "--transport=streamable-http",
            "--host=127.0.0.1",
            "--port=$port",
        )
            .directory(projectRoot())
            .redirectError(ProcessBuilder.Redirect.DISCARD)
            .start()

        try {
            val response = postInitializeWithRetry(process, port)
            response.statusCode() shouldBe 200
            response.headers().firstValue("mcp-session-id").isPresent shouldBe true
            response.body() shouldContain "\"jsonrpc\""
            response.body() shouldContain "gradle-tapi-mcp-server"
        } finally {
            process.destroyForcibly()
            process.waitFor(5, TimeUnit.SECONDS)
        }
    }


    @Test
    fun `streamable http bearer token guards initialize`() {
        val jar = projectJar()
        val port = freePort()
        val token = "0123456789abcdef"
        val process = ProcessBuilder(
            "java", "-jar", jar.absolutePath,
            "--transport=streamable-http",
            "--host=127.0.0.1",
            "--port=$port",
            "--bearer-token=$token",
        )
            .directory(projectRoot())
            .redirectError(ProcessBuilder.Redirect.DISCARD)
            .start()

        try {
            val unauthorized = postInitializeWithRetry(process, port)
            unauthorized.statusCode() shouldBe 401
            unauthorized.headers().firstValue("WWW-Authenticate").orElse("") shouldBe "Bearer"
            unauthorized.body() shouldContain "unauthorized"

            val client = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(2))
                .build()
            val wrongToken = client.send(
                initializeRequest(port, bearerToken = "wrong-token-123456"),
                HttpResponse.BodyHandlers.ofString(),
            )
            wrongToken.statusCode() shouldBe 401

            val authorized = client.send(
                initializeRequest(port, bearerToken = token),
                HttpResponse.BodyHandlers.ofString(),
            )
            authorized.statusCode() shouldBe 200
            authorized.headers().firstValue("mcp-session-id").isPresent shouldBe true
        } finally {
            process.destroyForcibly()
            process.waitFor(5, TimeUnit.SECONDS)
        }
    }


    @Test
    fun `launcher rejects workspace outside allowed project roots`(@TempDir tempDir: File) {
        val jar = projectJar()
        val allowedRoot = File(tempDir, "allowed").also { it.mkdirs() }
        val workspace = File(tempDir, "workspace").also { it.mkdirs() }
        val process = ProcessBuilder(
            "java", "-jar", jar.absolutePath,
            "--allowed-project-root=${allowedRoot.path}",
        )
            .directory(projectRoot())
            .apply {
                environment()["GRADLE_PROJECT_DIR"] = workspace.path
            }
            .start()
        try {
            val finished = process.waitFor(30, TimeUnit.SECONDS)
            if (!finished) {
                fail<Nothing>("server did not exit after an out-of-bound GRADLE_PROJECT_DIR")
            }
            process.exitValue() shouldBe 2
            val stdout = process.inputStream.bufferedReader(StandardCharsets.UTF_8).readText()
            val stderr = process.errorStream.bufferedReader(StandardCharsets.UTF_8).readText()
            stdout shouldBe ""
            stderr shouldContain "outside the server's allowed project roots"
        } finally {
            process.destroyForcibly()
            process.waitFor(5, TimeUnit.SECONDS)
        }
    }


    @Test
    fun `streamable http rejects an out-of-root session project header with forbidden`(@TempDir tempDir: File) {
        val jar = projectJar()
        val port = freePort()
        val allowedRoot = File(tempDir, "allowed").also { it.mkdirs() }
        val outsideProject = File(tempDir, "outside").also { it.mkdirs() }
        val process = ProcessBuilder(
            "java", "-jar", jar.absolutePath,
            "--transport=streamable-http",
            "--host=127.0.0.1",
            "--port=$port",
            "--allowed-project-root=${allowedRoot.path}",
        )
            .directory(projectRoot())
            .redirectError(ProcessBuilder.Redirect.DISCARD)
            .start()

        try {
            val response = postInitializeWithRetry(process, port, projectDirectory = outsideProject.path)
            response.statusCode() shouldBe 403
            response.body() shouldContain "outside the server's allowed project roots"
            response.headers().firstValue("mcp-session-id").isPresent shouldBe false
        } finally {
            process.destroyForcibly()
            process.waitFor(5, TimeUnit.SECONDS)
        }
    }

    @Test
    fun `streamable http serves tools list within an initialized session`() {
        val jar = projectJar()
        val port = freePort()
        val process = ProcessBuilder(
            "java", "-jar", jar.absolutePath,
            "--transport=streamable-http",
            "--host=127.0.0.1",
            "--port=$port",
        )
            .directory(projectRoot())
            .redirectError(ProcessBuilder.Redirect.DISCARD)
            .start()

        try {
            val client = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(2))
                .build()
            val initialize = postInitializeWithRetry(process, port)
            initialize.statusCode() shouldBe 200
            val sessionId = initialize.headers().firstValue("mcp-session-id").orElseThrow()

            val initialized = postJson(client, port, sessionId,
                """{"jsonrpc":"2.0","method":"notifications/initialized"}""")
            initialized.statusCode() shouldBe 202

            val toolsList = postJson(client, port, sessionId,
                """{"jsonrpc":"2.0","id":2,"method":"tools/list","params":{}}""")
            toolsList.statusCode() shouldBe 200
            toolsList.body() shouldContain "gradle_connection_status"
            toolsList.body() shouldContain "gradle_run_tasks"
        } finally {
            process.destroyForcibly()
            process.waitFor(5, TimeUnit.SECONDS)
        }
    }

    @Test
    fun `streamable http serves a real tool call within an initialized session`() {
        // Exercises the tool-invocation path (argument parsing, kotlinx
        // serialization of the result) rather than only the initialize and
        // tools/list handshake. The fat jar excludes kotlin-reflect and
        // typesafe config; if a class the server actually needs at runtime
        // were missing, this call would fail with NoClassDefFoundError.
        val jar = projectJar()
        val port = freePort()
        val process = ProcessBuilder(
            "java", "-jar", jar.absolutePath,
            "--transport=streamable-http",
            "--host=127.0.0.1",
            "--port=$port",
        )
            .directory(projectRoot())
            .redirectError(ProcessBuilder.Redirect.DISCARD)
            .start()

        try {
            val client = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(2))
                .build()
            val initialize = postInitializeWithRetry(process, port)
            initialize.statusCode() shouldBe 200
            val sessionId = initialize.headers().firstValue("mcp-session-id").orElseThrow()

            val initialized = postJson(client, port, sessionId,
                """{"jsonrpc":"2.0","method":"notifications/initialized"}""")
            initialized.statusCode() shouldBe 202

            val toolCall = postJson(client, port, sessionId,
                """{"jsonrpc":"2.0","id":2,"method":"tools/call","params":{"name":"gradle_connection_status","arguments":{}}}""")
            toolCall.statusCode() shouldBe 200
            toolCall.body() shouldContain "\\\"connections\\\""
        } finally {
            process.destroyForcibly()
            process.waitFor(5, TimeUnit.SECONDS)
        }
    }

    @Test
    fun `streamable http rejects session-less non-initialize posts with 400`() {
        val jar = projectJar()
        val port = freePort()
        val process = ProcessBuilder(
            "java", "-jar", jar.absolutePath,
            "--transport=streamable-http",
            "--host=127.0.0.1",
            "--port=$port",
        )
            .directory(projectRoot())
            .redirectError(ProcessBuilder.Redirect.DISCARD)
            .start()

        try {
            val initialize = postInitializeWithRetry(process, port)
            initialize.statusCode() shouldBe 200

            val client = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(2))
                .build()
            val noSession = postJson(client, port, null,
                """{"jsonrpc":"2.0","id":9,"method":"tools/list","params":{}}""")
            noSession.statusCode() shouldBe 400

            val wrongSession = postJson(client, port, "no-such-session",
                """{"jsonrpc":"2.0","id":10,"method":"tools/list","params":{}}""")
            wrongSession.statusCode() shouldBe 404
        } finally {
            process.destroyForcibly()
            process.waitFor(5, TimeUnit.SECONDS)
        }
    }

    private fun postJson(
        client: HttpClient,
        port: Int,
        sessionId: String?,
        body: String,
    ): HttpResponse<String> {
        val builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port/mcp"))
            .header("Content-Type", "application/json")
            .header("Accept", "application/json, text/event-stream")
            .POST(HttpRequest.BodyPublishers.ofString(body))
        if (sessionId != null) {
            builder.header("mcp-session-id", sessionId)
        }
        return client.send(builder.build(), HttpResponse.BodyHandlers.ofString())
    }

    private fun initializeRequest(
        port: Int,
        bearerToken: String? = null,
        projectDirectory: String? = null,
    ): HttpRequest {
        val builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port/mcp"))
            .header("Content-Type", "application/json")
            .header("Accept", "application/json, text/event-stream")
            .POST(
                HttpRequest.BodyPublishers.ofString(
                    """{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2024-11-05","capabilities":{},"clientInfo":{"name":"smoke","version":"1.0.0"}}}""",
                ),
            )
        bearerToken?.let { builder.header("Authorization", "Bearer $it") }
        projectDirectory?.let { builder.header("X-Gradle-Project-Dir", it) }
        return builder.build()
    }

    private fun postInitializeWithRetry(
        process: Process,
        port: Int,
        projectDirectory: String? = null,
    ): HttpResponse<String> {
        val client = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(2))
            .build()
        val request = initializeRequest(port, projectDirectory = projectDirectory)

        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30)
        while (true) {
            if (!process.isAlive) {
                fail<Nothing>("MCP server exited with code ${process.exitValue()} before accepting HTTP")
            }
            try {
                return client.send(request, HttpResponse.BodyHandlers.ofString())
            } catch (e: IOException) {
                if (System.nanoTime() > deadline) {
                    throw e
                }
                Thread.sleep(200)
            }
        }
    }

    private fun freePort(): Int = ServerSocket(0).use { it.localPort }

    private fun projectJar(): File {
        System.getProperty("gradle.tapi.mcp.launcherJar")?.let { return File(it) }
        val libsDir = projectRoot().resolve("build/libs")
        val jars = libsDir.listFiles { _, name ->
            name.startsWith("gradle-tapi-mcp-server-") &&
                name.endsWith(".jar") &&
                !name.endsWith("-plain.jar")
        }?.toList().orEmpty()
        require(jars.size == 1) {
            "Expected exactly one fat jar in ${libsDir.absolutePath}; run ./gradlew jar first"
        }
        return jars.single()
    }

    private fun projectRoot(): File =
        System.getProperty("gradle.tapi.mcp.projectDir")?.let(::File)
            ?: File(System.getProperty("user.dir"))
}
