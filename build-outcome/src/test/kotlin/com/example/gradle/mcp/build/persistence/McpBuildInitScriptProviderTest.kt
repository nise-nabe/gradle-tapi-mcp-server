package com.example.gradle.mcp.build.persistence

import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import org.junit.jupiter.api.Test

class McpBuildInitScriptProviderTest {
    @Test
    fun `non-configuration-cache init script derives record dir boundary from metadata path`() {
        val script = readResource("/mcp-build-recorder.init.gradle")

        script shouldContain "projectDirectoryFromMetadataPath(gradle.ext.mcpLauncherMetadataPath)"
        script shouldContain "mcpProjectProperty(\"mcp.launcherMetadata\")"
        script shouldContain "mcpProjectProperty(\"mcp.ccInitScript\")"
        script shouldContain "taskPath    : recordedPath"
        script shouldNotContain "gradle.rootProject.projectDir"
    }

    @Test
    fun `init scripts write gradle result through uniquely named temp files`() {
        listOf(
            "/mcp-build-recorder.init.gradle",
            "/mcp-build-recorder-configuration-cache.init.gradle",
        ).forEach { path ->
            val script = readResource(path)

            script shouldContain "Files.createTempFile"
            script shouldNotContain "gradle-result.json.tmp"
            script shouldNotContain "target.withWriter('UTF-8')"
        }
    }

    @Test
    fun `configuration cache init script delegates appendEvent to McpBuildRecorderSupport`() {
        val script = readResource("/mcp-build-recorder-configuration-cache.init.gradle")

        script shouldContain "McpBuildRecorderSupport.appendEvent(launcherContext().recordDirPath, event)"
        script.lines()
            .filter { it.contains("appendEvent(launcherContext().recordDirPath, event)") }
            .single() shouldContain "McpBuildRecorderSupport."
    }

    @Test
    fun `init script records failureType on TEST_FAIL events`() {
        val script = readResource("/mcp-build-recorder.init.gradle")

        script shouldContain "event.failureType = failureType"
        script shouldContain "details.isAssertionFailure()"
        script shouldContain "return details.isAssertionFailure() ? \"assertion\" : \"framework\""
    }

    @Test
    fun `configuration cache init script records test failures and problems without mcp-result`() {
        val script = readResource("/mcp-build-recorder-configuration-cache.init.gradle")

        script shouldContain "gradle-failures.json"
        script shouldContain "\"TEST_FAIL\""
        script shouldContain "\"PROBLEM\""
        script shouldContain "readTestOutcomes"
        script shouldContain "collectProblems"
        script shouldContain "readProblemsFromReport"
        script shouldContain "readProblemsReportBaseline"
        script shouldContain "currentProblemsReportFiles"
        script shouldContain "problems-report-recovered"
        script shouldContain "\"TASK_START\""
        script shouldContain "\"TEST_START\""
        script shouldContain "recordTaskStart"
        script shouldContain "addTestListener"
        script shouldContain "ownsTaskPath"
    }

    @Test
    fun `init scripts record cancellation-caused task failures as cancelled`() {
        listOf(
            "/mcp-build-recorder.init.gradle",
            "/mcp-build-recorder-configuration-cache.init.gradle",
        ).forEach { path ->
            val script = readResource(path)

            script shouldContain "\"TASK_CANCEL\""
            script shouldContain "return \"cancelled\""
            script shouldContain "McpBuildRecorderSupport.cancellationMessage("
        }
    }

    private fun readResource(path: String): String =
        McpBuildInitScriptProviderTest::class.java.getResource(path)?.readText()
            ?: error("$path not found on classpath")
}
