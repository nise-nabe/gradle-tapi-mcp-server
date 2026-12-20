package com.example.gradle.mcp.build.persistence

import groovy.lang.GroovyClassLoader
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.io.TempDir
import java.io.File

/**
 * Compiles configuration-cache recorder helpers without starting a Gradle daemon.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class McpConfigurationCacheRecorderFailuresTest {
    private val loader = GroovyClassLoader(javaClass.classLoader)
    private val supportClass = loader.parseClass(
        McpBuildRecorderCancellationTest.extractSupportClass(
            McpConfigurationCacheRecorderFailuresTest::class.java
                .getResource("/mcp-build-recorder-configuration-cache.init.gradle")
                ?.readText()
                ?: error("configuration-cache init script not found"),
        ),
        "McpBuildRecorderSupport.groovy",
    )

    @AfterAll
    fun closeLoader() {
        loader.close()
    }

    @Test
    fun `reads a failed testcase from JUnit XML`(@TempDir tempDir: File) {
        val xml = File(tempDir, "TEST-com.example.FooTest.xml")
        xml.writeText(
            """
            <?xml version="1.0" encoding="UTF-8"?>
            <testsuite name="com.example.FooTest" tests="1" failures="1">
              <testcase name="bar()" classname="com.example.FooTest">
                <failure message="expected:&lt;1&gt; but was:&lt;0&gt;" type="org.opentest4j.AssertionFailedError">stack</failure>
              </testcase>
            </testsuite>
            """.trimIndent(),
        )

        @Suppress("UNCHECKED_CAST")
        val outcomes = supportClass.getMethod("readTestOutcomes", File::class.java)
            .invoke(null, xml) as List<Map<String, Any?>>

        outcomes shouldHaveSize 1
        outcomes.single()["result"] shouldBe "failed"
        outcomes.single()["className"] shouldBe "com.example.FooTest"
        outcomes.single()["methodName"] shouldBe "bar"
        outcomes.single()["failureType"] shouldBe "assertion"
        outcomes.single()["exceptionType"] shouldBe "org.opentest4j.AssertionFailedError"
    }

    @Test
    fun `keeps parameterized test names with non-empty parens unchanged`(@TempDir tempDir: File) {
        val xml = File(tempDir, "TEST-com.example.FooTest.xml")
        xml.writeText(
            """
            <?xml version="1.0" encoding="UTF-8"?>
            <testsuite name="com.example.FooTest" tests="1" failures="1">
              <testcase name="bar(int)" classname="com.example.FooTest">
                <failure message="boom" type="org.opentest4j.AssertionFailedError">stack</failure>
              </testcase>
            </testsuite>
            """.trimIndent(),
        )

        @Suppress("UNCHECKED_CAST")
        val outcomes = supportClass.getMethod("readTestOutcomes", File::class.java)
            .invoke(null, xml) as List<Map<String, Any?>>

        outcomes.single()["methodName"] shouldBe "bar(int)"
    }

    @Test
    fun `normalizes display name using the stripped method name`(@TempDir tempDir: File) {
        val xml = File(tempDir, "TEST-com.example.FooTest.xml")
        xml.writeText(
            """
            <?xml version="1.0" encoding="UTF-8"?>
            <testsuite name="com.example.FooTest" tests="1" failures="1">
              <testcase name="bar()" classname="com.example.FooTest">
                <failure message="boom" type="org.opentest4j.AssertionFailedError">stack</failure>
              </testcase>
            </testsuite>
            """.trimIndent(),
        )

        @Suppress("UNCHECKED_CAST")
        val outcomes = supportClass.getMethod("readTestOutcomes", File::class.java)
            .invoke(null, xml) as List<Map<String, Any?>>

        outcomes.single()["displayName"] shouldBe "com.example.FooTest.bar"
    }

    @Test
    fun `reads a flaky testcase from JUnit XML`(@TempDir tempDir: File) {
        val xml = File(tempDir, "TEST-com.example.FooTest.xml")
        xml.writeText(
            """
            <?xml version="1.0" encoding="UTF-8"?>
            <testsuite name="com.example.FooTest" tests="1" failures="0">
              <testcase name="bar()" classname="com.example.FooTest">
                <flakyFailure message="expected:&lt;1&gt; but was:&lt;0&gt;" type="org.opentest4j.AssertionFailedError">stack</flakyFailure>
              </testcase>
            </testsuite>
            """.trimIndent(),
        )

        @Suppress("UNCHECKED_CAST")
        val outcomes = supportClass.getMethod("readTestOutcomes", File::class.java)
            .invoke(null, xml) as List<Map<String, Any?>>

        outcomes shouldHaveSize 1
        outcomes.single()["result"] shouldBe "flaky"
        outcomes.single()["methodName"] shouldBe "bar"
        outcomes.single()["exceptionType"] shouldBe "org.opentest4j.AssertionFailedError"
    }

    @Test
    fun `mergeFailuresSnapshot merges flaky tests into gradle failures`(@TempDir tempDir: File) {
        val flaky = listOf(
            mapOf(
                "taskPath" to ":app:test",
                "className" to "com.example.FooTest",
                "methodName" to "bar",
                "displayName" to "com.example.FooTest.bar",
                "failureMessage" to "boom",
                "exceptionType" to "org.opentest4j.AssertionFailedError",
                "failureType" to "assertion",
            ),
        )

        supportClass.getMethod(
            "mergeFailuresSnapshot",
            String::class.java,
            List::class.java,
            List::class.java,
            List::class.java,
        ).invoke(null, tempDir.absolutePath, emptyList<Any>(), emptyList<Any>(), flaky)
        // A second merge must not duplicate the same flaky outcome.
        supportClass.getMethod(
            "mergeFailuresSnapshot",
            String::class.java,
            List::class.java,
            List::class.java,
            List::class.java,
        ).invoke(null, tempDir.absolutePath, emptyList<Any>(), emptyList<Any>(), flaky)

        @Suppress("UNCHECKED_CAST")
        val written = supportClass.getMethod("readGradleFailures", String::class.java)
            .invoke(null, tempDir.absolutePath) as Map<String, Any?>
        val flakyTests = written["flakyTests"] as List<*>

        flakyTests.size shouldBe 1
        (flakyTests.single() as Map<*, *>)["methodName"] shouldBe "bar"
    }

    @Test
    fun `finds default test-results XML for a task path`(@TempDir projectDir: File) {
        val xmlDir = File(projectDir, "app/build/test-results/test").apply { mkdirs() }
        File(xmlDir, "TEST-com.example.FooTest.xml").writeText("<testsuite/>")

        @Suppress("UNCHECKED_CAST")
        val files = supportClass.getMethod(
            "testResultXmlFiles",
            File::class.java,
            String::class.java,
            Long::class.javaObjectType,
        ).invoke(null, projectDir, ":app:test", 0L) as List<File>

        files.map { it.name } shouldBe listOf("TEST-com.example.FooTest.xml")
    }

    @Test
    fun `ignores stale test XML and problems reports from a previous build`(@TempDir projectDir: File) {
        val xmlDir = File(projectDir, "app/build/test-results/test").apply { mkdirs() }
        val xml = File(xmlDir, "TEST-com.example.FooTest.xml").apply { writeText("<testsuite/>") }
        val reportDir = File(projectDir, "build/reports/problems").apply { mkdirs() }
        val report = File(reportDir, "problems-report.html").apply { writeText("<html></html>") }
        xml.setLastModified(1_000L)
        report.setLastModified(1_000L)

        @Suppress("UNCHECKED_CAST")
        val xmlFiles = supportClass.getMethod(
            "testResultXmlFiles",
            File::class.java,
            String::class.java,
            Long::class.javaObjectType,
        ).invoke(null, projectDir, ":app:test", 2_000L) as List<File>
        @Suppress("UNCHECKED_CAST")
        val reports = supportClass.getMethod(
            "problemsReportFiles",
            File::class.java,
            Long::class.javaObjectType,
        ).invoke(null, projectDir, 2_000L) as List<File>
        @Suppress("UNCHECKED_CAST")
        val missingStartXml = supportClass.getMethod(
            "allTestResultXmlFiles",
            File::class.java,
            Long::class.javaObjectType,
        ).invoke(null, projectDir, null) as List<File>

        xmlFiles.shouldHaveSize(0)
        reports.shouldHaveSize(0)
        missingStartXml.shouldHaveSize(0)
    }

    @Test
    fun `ignores a problems report that was not rewritten after the build baseline`(@TempDir projectDir: File) {
        val reportDir = File(projectDir, "build/reports/problems").apply { mkdirs() }
        val report = File(reportDir, "problems-report.html").apply { writeText("<html></html>") }
        report.setLastModified(5_000L)
        val recordDir = File(projectDir, "record").apply { mkdirs() }
        File(recordDir, "problems-report-baseline.json").writeText(
            """{"${report.canonicalPath.replace("\\", "\\\\")}":5000}""",
        )

        @Suppress("UNCHECKED_CAST")
        val baseline = supportClass.getMethod("readProblemsReportBaseline", String::class.java)
            .invoke(null, recordDir.absolutePath) as Map<String, Any?>
        @Suppress("UNCHECKED_CAST")
        val reports = supportClass.getMethod(
            "problemsReportFiles",
            File::class.java,
            Long::class.javaObjectType,
            Map::class.java,
        ).invoke(null, projectDir, 1_000L, baseline) as List<File>

        reports.shouldHaveSize(0)
    }

    @Test
    fun `reads compiler problems from the Gradle problems report`(@TempDir tempDir: File) {
        val report = File(tempDir, "problems-report.html")
        report.writeText(
            """
            <html><body>
            <script type="application/json" id="diagnostics">
            [{"problemId":[{"name":"Compilation","displayName":"Compilation"},{"name":"Java","displayName":"Java"},{"name":"Cannot find symbol","displayName":"Cannot find symbol"}],"severity":"ERROR","problemDetails":"cannot find symbol","contextualLabel":"cannot find symbol","solutions":["Fix the missing symbol"],"locations":[{"path":"src/main/java/com/example/Broken.java","line":2,"column":27}]}]
            </script>
            </body></html>
            """.trimIndent(),
        )

        @Suppress("UNCHECKED_CAST")
        val problems = supportClass.getMethod("readProblemsFromReport", File::class.java)
            .invoke(null, report) as List<Map<String, Any?>>

        problems shouldHaveSize 1
        problems.single()["label"] shouldBe "Cannot find symbol"
        problems.single()["details"] shouldBe "cannot find symbol"
        problems.single()["severity"] shouldBe "error"
        problems.single()["groupPath"] shouldBe listOf("Compilation", "Java")
    }

    @Test
    fun `reads Kotlin compiler errors from the Gradle problems report`(@TempDir tempDir: File) {
        val report = File(tempDir, "problems-report.html")
        report.writeText(
            """
            <html><body>
            <script type="application/json" id="diagnostics">
            [{"problemId":[{"name":"kotlin","displayName":"Kotlin"},{"name":"compiler:error","displayName":"Kotlin Compiler Error"},{"name":"UNRESOLVED_REFERENCE","displayName":"Kotlin compiler: UNRESOLVED_REFERENCE"}],"severity":"ERROR","problemDetails":"Unresolved reference 'missingSymbol'.","contextualLabel":"Kotlin compiler error","locations":[{"path":"src/main/kotlin/com/example/Broken.kt","line":2,"column":16},{"taskPath":":compileKotlin"}]}]
            </script>
            </body></html>
            """.trimIndent(),
        )

        @Suppress("UNCHECKED_CAST")
        val problems = supportClass.getMethod("readProblemsFromReport", File::class.java)
            .invoke(null, report) as List<Map<String, Any?>>

        problems shouldHaveSize 1
        problems.single()["label"] shouldBe "Kotlin compiler: UNRESOLVED_REFERENCE"
        problems.single()["details"] shouldBe "Unresolved reference 'missingSymbol'."
        problems.single()["severity"] shouldBe "error"
        problems.single()["groupPath"] shouldBe listOf("Kotlin", "Kotlin Compiler Error")
        @Suppress("UNCHECKED_CAST")
        val locations = problems.single()["originLocations"] as List<Map<String, Any?>>
        locations shouldHaveSize 1
        locations.single()["path"] shouldBe "src/main/kotlin/com/example/Broken.kt"
        locations.single()["line"] shouldBe 2
        locations.single()["column"] shouldBe 16
    }

    @Test
    fun `skips problems report scan after the record is marked recovered`(@TempDir projectDir: File) {
        val recordDir = File(projectDir, "record").apply { mkdirs() }
        File(recordDir, "problems-report-recovered").writeText("1\n")
        val reportDir = File(projectDir, "build/reports/problems").apply { mkdirs() }
        File(reportDir, "problems-report.html").writeText("<html></html>")

        @Suppress("UNCHECKED_CAST")
        val reports = supportClass.getMethod(
            "currentProblemsReportFiles",
            File::class.java,
            Long::class.javaObjectType,
            Map::class.java,
            String::class.java,
        ).invoke(null, projectDir, 1L, emptyMap<String, Long>(), recordDir.absolutePath) as List<File>

        reports.shouldHaveSize(0)
    }

    @Test
    fun `classifies MultipleFailuresError as an assertion failure`() {
        val failureType = supportClass.getMethod("testFailureTypeFromException", String::class.java)
            .invoke(null, "org.opentest4j.MultipleFailuresError")
        failureType shouldBe "assertion"
    }

    @Test
    fun `treats JUnit XML method names with parentheses as the same test`() {
        val listenerKey = supportClass.getMethod(
            "testOutcomeKey",
            String::class.java,
            String::class.java,
            String::class.java,
        ).invoke(null, "com.example.FooTest", "bar", "com.example.FooTest.bar")
        val xmlKey = supportClass.getMethod(
            "testOutcomeKey",
            String::class.java,
            String::class.java,
            String::class.java,
        ).invoke(null, "com.example.FooTest", "bar()", "com.example.FooTest.bar()")

        listenerKey shouldBe xmlKey
        listenerKey shouldBe "com.example.FooTest|bar|com.example.FooTest.bar"
    }

    @Test
    fun `reads the assertion class name from Gradle test failure details`() {
        val result = TestResultStub(
            exception = RuntimeException("fallback"),
            failures = listOf(
                mapOf(
                    "details" to mapOf(
                        "className" to "org.opentest4j.AssertionFailedError",
                        "assertionFailure" to true,
                    ),
                ),
            ),
        )

        val exceptionType = supportClass.methods
            .single { it.name == "exceptionTypeFromTestResult" }
            .invoke(null, result)
        val failureType = supportClass.methods
            .single { it.name == "failureTypeFromTestResult" }
            .invoke(null, result)

        exceptionType shouldBe "org.opentest4j.AssertionFailedError"
        failureType shouldBe "assertion"
    }

    @Test
    fun `keeps XML fallback for a later test when only an earlier test finished`() {
        val finishedTestKeys = linkedSetOf<String>()
        supportClass.getMethod(
            "rememberListenerTest",
            Set::class.java,
            String::class.java,
            String::class.java,
            String::class.java,
            String::class.java,
        ).invoke(null, finishedTestKeys, ":test", "com.example.FooTest", "first()", "first()")

        val firstCovered = xmlOutcomeCovered(
            mapOf("className" to "com.example.FooTest", "methodName" to "first()"),
            finishedTestKeys,
            ":test",
        )
        val laterCovered = xmlOutcomeCovered(
            mapOf("className" to "com.example.FooTest", "methodName" to "later()"),
            finishedTestKeys,
            ":test",
        )

        firstCovered shouldBe true
        laterCovered shouldBe false
    }

    @Test
    fun `keeps XML fallback for an unfinished test after another test in the class finishes`() {
        val finishedTestKeys = linkedSetOf<String>()
        supportClass.getMethod(
            "rememberListenerTest",
            Set::class.java,
            String::class.java,
            String::class.java,
            String::class.java,
            String::class.java,
        ).invoke(null, finishedTestKeys, ":test", "com.example.FooTest", "first()", "first()")

        xmlOutcomeCovered(
            mapOf("className" to "com.example.FooTest", "methodName" to "later()"),
            finishedTestKeys,
            ":test",
        ) shouldBe false
    }

    @Test
    fun `does not treat another task's finished test as XML coverage`() {
        val finishedTestKeys = linkedSetOf<String>()
        supportClass.getMethod(
            "rememberListenerTest",
            Set::class.java,
            String::class.java,
            String::class.java,
            String::class.java,
            String::class.java,
        ).invoke(null, finishedTestKeys, ":app:test", "com.example.FooTest", "first()", "first()")

        xmlOutcomeCovered(
            mapOf("className" to "com.example.FooTest", "methodName" to "first()"),
            finishedTestKeys,
            ":lib:test",
        ) shouldBe false
    }

    @Test
    fun `matches listener display names to JUnit XML method names`() {
        val finishedTestKeys = linkedSetOf<String>()
        supportClass.getMethod(
            "rememberListenerTest",
            Set::class.java,
            String::class.java,
            String::class.java,
            String::class.java,
            String::class.java,
        ).invoke(null, finishedTestKeys, ":test", "com.example.FooTest", "named()", "custom display")

        xmlOutcomeCovered(
            mapOf("className" to "com.example.FooTest", "methodName" to "custom display"),
            finishedTestKeys,
            ":test",
        ) shouldBe true
    }

    @Test
    fun `derives a nested test task path from a JUnit XML file`(@TempDir projectDir: File) {
        val xml = File(projectDir, "app/build/test-results/test/TEST-com.example.FooTest.xml")
        xml.parentFile.mkdirs()
        xml.writeText("<testsuite/>")

        val taskPath = supportClass.getMethod(
            "taskPathForTestResultXml",
            File::class.java,
            File::class.java,
        ).invoke(null, projectDir, xml)

        taskPath shouldBe ":app:test"
    }

    @Test
    fun `derives a test task path when the build directory is not named build`(@TempDir projectDir: File) {
        val xml = File(projectDir, "app/out/test-results/test/TEST-com.example.FooTest.xml")
        xml.parentFile.mkdirs()
        xml.writeText("<testsuite/>")

        val taskPath = supportClass.getMethod(
            "taskPathForTestResultXml",
            File::class.java,
            File::class.java,
        ).invoke(null, projectDir, xml)

        taskPath shouldBe ":app:test"
    }

    @Test
    fun `owns included-build task paths only for the recording build`() {
        val owns = supportClass.getMethod(
            "ownsTaskPath",
            String::class.java,
            Collection::class.java,
            String::class.java,
        )

        owns.invoke(null, ":", listOf("included"), ":lib:test") shouldBe true
        owns.invoke(null, ":", listOf("included"), ":included:lib:test") shouldBe false
        owns.invoke(null, ":", listOf("included"), ":buildSrc:jar") shouldBe false
        owns.invoke(null, ":", emptyList<String>(), ":buildSrc:compileJava") shouldBe false
        owns.invoke(null, ":included", emptyList<String>(), ":included:lib:test") shouldBe true
        owns.invoke(null, ":included", emptyList<String>(), ":app:test") shouldBe false
        owns.invoke(null, ":buildSrc", emptyList<String>(), ":buildSrc:jar") shouldBe true
        owns.invoke(null, ":buildSrc", emptyList<String>(), ":app:classes") shouldBe false
    }

    @Test
    fun `keeps the same test outcome from two Gradle tasks`() {
        val appKey = supportClass.getMethod(
            "recordedTestKey",
            String::class.java,
            String::class.java,
            String::class.java,
            String::class.java,
        ).invoke(null, ":app:test", "com.example.SharedTest", "sameCase()", "com.example.SharedTest.sameCase()")
        val libKey = supportClass.getMethod(
            "recordedTestKey",
            String::class.java,
            String::class.java,
            String::class.java,
            String::class.java,
        ).invoke(null, ":lib:test", "com.example.SharedTest", "sameCase()", "com.example.SharedTest.sameCase()")

        appKey shouldBe ":app:test|com.example.SharedTest|sameCase|com.example.SharedTest.sameCase"
        libKey shouldBe ":lib:test|com.example.SharedTest|sameCase|com.example.SharedTest.sameCase"

        @Suppress("UNCHECKED_CAST")
        val merged = supportClass.getMethod("mergeTestFailureLists", List::class.java, List::class.java)
            .invoke(
                null,
                listOf(
                    mapOf(
                        "taskPath" to ":app:test",
                        "className" to "com.example.SharedTest",
                        "methodName" to "sameCase()",
                        "displayName" to "com.example.SharedTest.sameCase()",
                        "failureMessage" to "app-fail",
                    ),
                ),
                listOf(
                    mapOf(
                        "taskPath" to ":lib:test",
                        "className" to "com.example.SharedTest",
                        "methodName" to "sameCase()",
                        "displayName" to "com.example.SharedTest.sameCase()",
                        "failureMessage" to "lib-fail",
                    ),
                ),
            ) as List<Map<String, Any?>>

        merged shouldHaveSize 2
        merged.map { it["failureMessage"] } shouldBe listOf("app-fail", "lib-fail")
    }

    @Test
    fun `treats Gradle placeholder exception types as upgradeable`() {
        val placeholder = supportClass.getMethod("isPlaceholderExceptionType", String::class.java)
            .invoke(null, "org.gradle.internal.serialize.PlaceholderAssertionError")
        val real = supportClass.getMethod("isPlaceholderExceptionType", String::class.java)
            .invoke(null, "org.opentest4j.AssertionFailedError")

        placeholder shouldBe true
        real shouldBe false
    }

    private fun xmlOutcomeCovered(
        outcome: Map<String, String>,
        finishedTestKeys: Set<String>,
        taskPath: String,
    ): Boolean =
        supportClass.getMethod(
            "xmlOutcomeCoveredByListener",
            Map::class.java,
            Set::class.java,
            String::class.java,
        ).invoke(null, outcome, finishedTestKeys, taskPath) as Boolean
}

private class TestResultStub(
    private val exception: RuntimeException,
    private val failures: List<Map<String, Any?>>,
) {
    fun getException(): RuntimeException = exception
    fun getFailures(): List<Map<String, Any?>> = failures
}
