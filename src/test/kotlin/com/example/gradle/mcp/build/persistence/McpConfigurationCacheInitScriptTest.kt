package com.example.gradle.mcp.build.persistence

import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.string.shouldContain
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.io.File

class McpConfigurationCacheInitScriptTest {
    @BeforeEach
    fun resetProviderCache() {
        McpBuildInitScriptProvider.resetCacheForTests()
    }

    @Test
    fun `configuration cache init script delegates appendEvent to McpBuildRecorderSupport`() {
        val script = readConfigurationCacheInitScript()

        script shouldContain "McpBuildRecorderSupport.appendEvent(launcherContext().recordDirPath, event)"
        script.lines()
            .filter { it.contains("appendEvent(launcherContext().recordDirPath, event)") }
            .filterNot { it.contains("McpBuildRecorderSupport.") }
            .shouldBeEmpty()
        script shouldContain "writeGradleFailures"
        script shouldContain "recordTestOutcomes"
        script shouldContain "recordProblems"
        script shouldContain "\"TASK_START\""
        script shouldContain "\"TEST_START\""
        script shouldContain "recordTaskStart"
        script shouldContain "attachTestListener"
        script shouldContain "recordXmlTestOutcome"
        script shouldContain "listenerFinishedClasses"
        script shouldContain "listenerFinishedTestKeys"
        script shouldContain "recordTestClassFinish"
        script shouldContain "xmlOutcomeCoveredByListener"
        script shouldContain "taskPathForTestResultXml"
        script shouldContain "listenerClassKey"
        script shouldContain "recordedTestKey"
        script shouldContain "taskPath    : taskPath"
        script shouldContain "taskPath       : existing.taskPath ?: taskPath"
        script shouldContain "synchronized void startHeartbeatIfNeeded()"
        script shouldContain "compositeTaskPath"
        script shouldContain "if (gradle.parent != null)"
        script shouldContain "rememberTestXmlDir"
        script shouldContain "testXmlDirs"
    }

    private fun readConfigurationCacheInitScript(): String =
        File(McpBuildInitScriptProvider.configurationCacheInitScriptPath()).readText()
}
