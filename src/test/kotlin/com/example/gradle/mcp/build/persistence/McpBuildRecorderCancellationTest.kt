package com.example.gradle.mcp.build.persistence

import groovy.lang.GroovyClassLoader
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.util.Locale
import java.util.concurrent.CancellationException

/**
 * Executes [McpBuildRecorderSupport] cancellation classification from both init scripts.
 *
 * Unit tests must not start a Gradle daemon, so this harness compiles the duplicated
 * Groovy helper class instead of applying the init scripts to a live build. Both
 * scripts are loaded because configuration-cache and non-configuration-cache recorders
 * keep their own copy of the same logic.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class McpBuildRecorderCancellationTest {
    private val loaders = mutableListOf<GroovyClassLoader>()
    private val recorders = INIT_SCRIPTS.map { path -> path to loadRecorderSupport(path) }

    @AfterAll
    fun closeLoaders() {
        loaders.forEach { it.close() }
    }

    @Test
    fun `failure that only mentions cancel stays failed`() {
        forEachRecorder { recorder ->
            recorder.terminalStatusFromFailure(
                "org.gradle.api.tasks.TaskExecutionException",
                "Execution failed for task ':app:cancelUnused'.",
            ) shouldBe "failed"
            recorder.terminalStatusFromFailure(
                "java.lang.RuntimeException",
                "Please cancel the download before retrying",
            ) shouldBe "failed"
            recorder.terminalStatusFromFailure(
                "java.lang.RuntimeException",
                "operation canceled by the plugin",
            ) shouldBe "failed"
            recorder.terminalStatusFromFailure(
                "java.lang.RuntimeException",
                "cancellation of the subscription failed",
            ) shouldBe "failed"
            recorder.terminalStatusFromFailure(
                CancellationException::class.java.name,
                "Task timed out",
            ) shouldBe "failed"
        }
    }

    @Test
    fun `genuine Gradle cancellation stays cancelled`() {
        forEachRecorder { recorder ->
            recorder.terminalStatusFromFailure(
                "org.gradle.api.BuildCancelledException",
                "Build cancelled.",
            ) shouldBe "cancelled"
            recorder.terminalStatusFromFailure(
                "org.gradle.tooling.BuildCancelledException",
                null,
            ) shouldBe "cancelled"
            recorder.terminalStatusFromFailure(
                "org.gradle.api.tasks.TaskExecutionException",
                "Build cancelled while executing task ':test'",
            ) shouldBe "cancelled"
            recorder.terminalStatusFromFailure(
                "java.lang.RuntimeException",
                "BUILD CANCELLED by user",
            ) shouldBe "cancelled"
        }
    }

    @Test
    fun `terminal status uses cause-tree cancellation and ignores cancel wording`() {
        forEachRecorder { recorder ->
            val cancelWording = RuntimeException("Execution failed for task ':lib:cancelOrders'.")
            recorder.classify(cancelWording) shouldBe "failed"

            val cancelledTask = RuntimeException(
                "Execution failed for task ':test'.",
                RuntimeException("Build cancelled while executing task ':test'"),
            )
            recorder.classify(cancelledTask) shouldBe "cancelled"

            val buildCancelled = BuildCancelledFixture("Build cancelled.")
            recorder.classify(buildCancelled) shouldBe "cancelled"

            recorder.terminalStatus(hasFailure = false, failure = null) shouldBe "succeeded"
        }
    }

    @Test
    fun `cancellation prefix matching stays cancelled under a Turkish default locale`() {
        val previous = Locale.getDefault()
        try {
            Locale.setDefault(Locale.forLanguageTag("tr-TR"))
            forEachRecorder { recorder ->
                recorder.terminalStatusFromFailure(
                    "java.lang.RuntimeException",
                    "BUILD CANCELLED by user",
                ) shouldBe "cancelled"
                recorder.terminalStatusFromFailure(
                    "org.gradle.api.tasks.TaskExecutionException",
                    "Build cancelled while executing task ':test'",
                ) shouldBe "cancelled"
                recorder.terminalStatusFromFailure(
                    "java.lang.RuntimeException",
                    "Please cancel the download before retrying",
                ) shouldBe "failed"
            }
        } finally {
            Locale.setDefault(previous)
        }
    }

    private fun forEachRecorder(block: (RecorderSupport) -> Unit) {
        recorders.forEach { (path, recorder) ->
            try {
                block(recorder)
            } catch (error: AssertionError) {
                throw AssertionError("$path: ${error.message}", error)
            }
        }
    }

    private fun loadRecorderSupport(resourcePath: String): RecorderSupport {
        val script = McpBuildRecorderCancellationTest::class.java.getResource(resourcePath)?.readText()
            ?: error("$resourcePath not found on classpath")
        val classSource = extractSupportClass(script)
        val loader = GroovyClassLoader(javaClass.classLoader)
        loaders += loader
        if (classSource.contains("TestResult")) {
            loader.parseClass(TEST_RESULT_STUB)
        }
        val supportClass = loader.parseClass(classSource, "McpBuildRecorderSupport.groovy")
        return RecorderSupport(supportClass)
    }

    private class RecorderSupport(
        private val supportClass: Class<*>,
    ) {
        fun terminalStatusFromFailure(failureClassName: String?, failureMessage: String?): String =
            supportClass.getMethod(
                "terminalStatusFromFailure",
                String::class.java,
                String::class.java,
            ).invoke(null, failureClassName, failureMessage) as String

        fun cancellationMessage(failure: Throwable?): String? =
            supportClass.getMethod(
                "cancellationMessage",
                Throwable::class.java,
            ).invoke(null, failure) as String?

        fun terminalStatus(
            hasFailure: Boolean,
            failure: Throwable?,
            cancellationMessage: String? = cancellationMessage(failure),
        ): String =
            supportClass.getMethod(
                "terminalStatus",
                Boolean::class.javaPrimitiveType,
                String::class.java,
                String::class.java,
                String::class.java,
            ).invoke(
                null,
                hasFailure,
                failure?.javaClass?.name,
                failure?.message,
                cancellationMessage,
            ) as String

        fun classify(failure: Throwable): String =
            terminalStatus(hasFailure = true, failure = failure)
    }

    private class BuildCancelledFixture(message: String) : RuntimeException(message)

    companion object {
        private val INIT_SCRIPTS = listOf(
            "/mcp-build-recorder.init.gradle",
            "/mcp-build-recorder-configuration-cache.init.gradle",
        )

        private const val TEST_RESULT_STUB = """
            class TestResult {
                def getFailures() { null }
                def getException() { null }
            }
        """

        internal fun extractSupportClass(script: String): String {
            val lines = script.lines()
            val start = lines.indexOfFirst { it.startsWith("class McpBuildRecorderSupport") }
            require(start >= 0) { "McpBuildRecorderSupport class not found" }
            val end = (start + 1 until lines.size).firstOrNull { lines[it] == "}" }
                ?: error("McpBuildRecorderSupport class is not closed")
            return lines.subList(start, end + 1).joinToString("\n")
        }
    }
}
