package com.example.gradle.mcp.server

import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import org.junit.jupiter.api.Assumptions.assumeFalse
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

class RunMcpScriptConcurrencyTest {
    @TempDir
    lateinit var tempDir: File

    @Test
    fun `concurrent launchers serialize jar download and verification`() {
        assumeFalse(System.getProperty("os.name").lowercase().contains("win"))

        val payload = "fake-jar-payload"
        val payloadSha256 = sha256(payload)
        val pluginRoot = File(tempDir, "plugin").apply { mkdirs() }
        val scriptsDir = File(pluginRoot, "scripts").apply { mkdirs() }
        val sourceScript = locateRunMcpScript()
        val script = File(scriptsDir, "run-mcp.sh")
        script.writeText(sourceScript.readText())
        script.setExecutable(true) shouldBe true
        File(pluginRoot, "server-release.json").writeText(
            """{"version":"0.0.0-test","sha256":"$payloadSha256"}""" + "\n",
        )

        val curlLog = File(tempDir, "curl-invocations.log")
        val binDir = File(tempDir, "bin").apply { mkdirs() }
        writeExecutable(
            File(binDir, "curl"),
            """
            #!/usr/bin/env bash
            out=""
            while [[ $# -gt 0 ]]; do
              case "$1" in
                -o)
                  out="$2"
                  shift 2
                  ;;
                *)
                  shift
                  ;;
              esac
            done
            printf '%s' '$payload' >"${'$'}{out}"
            printf 'curl\n' >> ${shellQuote(curlLog.absolutePath)}
            sleep 0.2
            """.trimIndent() + "\n",
        )
        writeExecutable(File(binDir, "java"), "#!/usr/bin/env bash\nexit 0\n")

        val home = File(tempDir, "home").apply { mkdirs() }
        val processes = (1..4).map {
            ProcessBuilder("bash", script.absolutePath)
                .directory(tempDir)
                .apply {
                    environment()["HOME"] = home.absolutePath
                    environment()["PATH"] = binDir.absolutePath + File.pathSeparator + (environment()["PATH"] ?: "")
                }
                .start()
        }

        processes.forEach { process ->
            if (!process.waitFor(15, TimeUnit.SECONDS)) {
                process.destroyForcibly()
            }
            process.exitValue() shouldBe 0
        }

        curlLog.readLines().shouldHaveSize(1)
        val installDir = File(home, ".local/share/gradle-tapi-mcp-server")
        val versionedJar = File(installDir, "gradle-tapi-mcp-server-0.0.0-test.jar")
        versionedJar.readText() shouldBe payload
        File(installDir, "gradle-tapi-mcp-server.jar").exists() shouldBe true
    }


    @Test
    fun `stale jar lock fails with recovery guidance instead of being deleted`() {
        assumeFalse(System.getProperty("os.name").lowercase().contains("win"))

        val pluginRoot = File(tempDir, "plugin").apply { mkdirs() }
        val scriptsDir = File(pluginRoot, "scripts").apply { mkdirs() }
        val script = File(scriptsDir, "run-mcp.sh")
        script.writeText(
            locateRunMcpScript().readText().replace(
                "readonly JAR_LOCK_WAIT_TICKS=1500",
                "readonly JAR_LOCK_WAIT_TICKS=20",
            ),
        )
        script.setExecutable(true) shouldBe true
        File(pluginRoot, "server-release.json").writeText(
            """{"version":"0.0.0-test","sha256":"00"}""" + "\n",
        )

        val binDir = File(tempDir, "bin").apply { mkdirs() }
        writeExecutable(File(binDir, "java"), "#!/usr/bin/env bash\nexit 0\n")
        val home = File(tempDir, "home").apply { mkdirs() }
        val lockDir = File(home, ".local/share/gradle-tapi-mcp-server/.gradle-tapi-mcp-server-0.0.0-test.jar.lock")
        lockDir.mkdirs() shouldBe true

        val process = ProcessBuilder("bash", script.absolutePath)
            .directory(tempDir)
            .redirectErrorStream(true)
            .apply {
                environment()["HOME"] = home.absolutePath
                environment()["PATH"] = binDir.absolutePath + File.pathSeparator + (environment()["PATH"] ?: "")
            }
            .start()
        if (!process.waitFor(10, TimeUnit.SECONDS)) {
            process.destroyForcibly()
        }
        val output = process.inputStream.readBytes().toString(Charsets.UTF_8)

        process.exitValue() shouldBe 1
        output shouldContain "stale lock directory"
        lockDir.isDirectory shouldBe true
    }

    private fun locateRunMcpScript(): File {
        var directory = File(System.getProperty("user.dir")).canonicalFile
        while (true) {
            val candidate = File(directory, "plugins/gradle-tapi-mcp/scripts/run-mcp.sh")
            if (candidate.isFile) return candidate
            directory = directory.parentFile ?: error("run-mcp.sh not found above ${System.getProperty("user.dir")}")
        }
    }

    private fun writeExecutable(file: File, content: String) {
        file.writeText(content)
        file.setExecutable(true) shouldBe true
    }

    private fun sha256(value: String): String =
        MessageDigest.getInstance("SHA-256")
            .digest(value.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

    private fun shellQuote(value: String): String =
        "'" + value.replace("'", "'\\''") + "'"
}
