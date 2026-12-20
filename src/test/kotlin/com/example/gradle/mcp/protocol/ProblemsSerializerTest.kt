package com.example.gradle.mcp.protocol

import com.example.gradle.mcp.build.BuildProblemSnapshot
import com.example.gradle.mcp.support.lineInFileLocationProxy
import com.example.gradle.mcp.support.problemAggregationEventProxy
import com.example.gradle.mcp.support.problemAggregationProxy
import com.example.gradle.mcp.support.problemContextProxy
import com.example.gradle.mcp.support.problemProxy
import com.example.gradle.mcp.support.problemSummariesEventProxy
import com.example.gradle.mcp.support.problemSummaryProxy
import com.example.gradle.mcp.support.singleProblemEventProxy
import com.example.gradle.mcp.support.throwingFileLocationProxy
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import org.gradle.tooling.Failure
import org.gradle.tooling.events.FailureResult
import org.gradle.tooling.events.problems.Problem
import org.gradle.tooling.events.problems.Severity
import org.junit.jupiter.api.Test
import java.lang.reflect.InvocationHandler
import java.lang.reflect.Proxy

class ProblemsSerializerTest {
    @Test
    fun `dropCompilerMessagesCoveredByReport removes a compiler line the report diagnostic covers`() {
        val compilerMessage = BuildProblemSnapshot(
            label = "Compilation error",
            details = "e: file:///repo/src/Foo.kt:12:5 Unresolved reference: missingName",
            contextualLabel = "e: file:///repo/src/Foo.kt:12:5 Unresolved reference: missingName",
            severity = "error",
        )
        val reportDiagnostic = BuildProblemSnapshot(
            label = "Kotlin compiler: UNRESOLVED_REFERENCE",
            details = "Unresolved reference: missingName",
            severity = "error",
        )

        val result = ProblemsSerializer.dropCompilerMessagesCoveredByReport(
            listOf(compilerMessage, reportDiagnostic),
        )

        result shouldBe listOf(reportDiagnostic)
    }

    @Test
    fun `dropCompilerMessagesCoveredByReport keeps compiler messages no report diagnostic covers`() {
        val compilerMessage = BuildProblemSnapshot(
            label = "Compilation error",
            details = "e: file:///repo/src/Foo.kt:12:5 Unresolved reference: other",
            severity = "error",
        )
        val reportDiagnostic = BuildProblemSnapshot(
            label = "Kotlin compiler: UNRESOLVED_REFERENCE",
            details = "Unresolved reference: missingName",
            severity = "error",
        )

        val result = ProblemsSerializer.dropCompilerMessagesCoveredByReport(
            listOf(reportDiagnostic, compilerMessage),
        )

        result shouldBe listOf(reportDiagnostic, compilerMessage)
    }

    @Test
    fun `dropCompilerMessagesCoveredByReport keeps the same error text from a file the report does not cover`() {
        val coveredMessage = BuildProblemSnapshot(
            label = "Compilation error",
            details = "e: file:///repo/src/Foo.kt:12:5 Unresolved reference: missingName",
            severity = "error",
        )
        val uncoveredMessage = BuildProblemSnapshot(
            label = "Compilation error",
            details = "e: file:///repo/src/Bar.kt:30:7 Unresolved reference: missingName",
            severity = "error",
        )
        val reportDiagnostic = BuildProblemSnapshot(
            label = "Kotlin compiler: UNRESOLVED_REFERENCE",
            details = "Unresolved reference: missingName",
            severity = "error",
            originLocations = listOf(
                com.example.gradle.mcp.build.ProblemLocationSnapshot(path = "/repo/src/Foo.kt", line = 12),
            ),
        )

        val result = ProblemsSerializer.dropCompilerMessagesCoveredByReport(
            listOf(coveredMessage, uncoveredMessage, reportDiagnostic),
        )

        result shouldBe listOf(uncoveredMessage, reportDiagnostic)
    }

    @Test
    fun `dropCompilerMessagesCoveredByReport keeps errors from same-named files in other directories`() {
        val coveredMessage = BuildProblemSnapshot(
            label = "Compilation error",
            details = "e: file:///repo/app/src/Foo.kt:12:5 Unresolved reference: missingName",
            severity = "error",
        )
        val sameNamedMessage = BuildProblemSnapshot(
            label = "Compilation error",
            details = "e: file:///repo/lib/src/Foo.kt:12:5 Unresolved reference: missingName",
            severity = "error",
        )
        val reportDiagnostic = BuildProblemSnapshot(
            label = "Kotlin compiler: UNRESOLVED_REFERENCE",
            details = "Unresolved reference: missingName",
            severity = "error",
            originLocations = listOf(
                com.example.gradle.mcp.build.ProblemLocationSnapshot(path = "/repo/app/src/Foo.kt", line = 12),
            ),
        )

        val result = ProblemsSerializer.dropCompilerMessagesCoveredByReport(
            listOf(coveredMessage, sameNamedMessage, reportDiagnostic),
        )

        result shouldBe listOf(sameNamedMessage, reportDiagnostic)
    }

    @Test
    fun `mergedDistinct filters compiler messages covered by report diagnostics`() {
        val compilerMessage = BuildProblemSnapshot(
            label = "Compilation error",
            details = "e: file:///repo/src/Foo.kt:12:5 Unresolved reference: missingName",
            severity = "error",
        )
        val reportDiagnostic = BuildProblemSnapshot(
            label = "Kotlin compiler: UNRESOLVED_REFERENCE",
            details = "Unresolved reference: missingName",
            severity = "error",
        )

        ProblemsSerializer.mergedDistinct(listOf(compilerMessage), listOf(reportDiagnostic)) shouldBe
            listOf(reportDiagnostic)
        ProblemsSerializer.mergedDistinct(listOf(reportDiagnostic), listOf(compilerMessage)) shouldBe
            listOf(reportDiagnostic)
    }

    @Test
    fun `dropCompilerMessagesCoveredByReport is a no-op without report diagnostics`() {
        val compilerMessage = BuildProblemSnapshot(
            label = "Compilation error",
            details = "e: file:///repo/src/Foo.kt:12:5 Unresolved reference: missingName",
            severity = "error",
        )

        ProblemsSerializer.dropCompilerMessagesCoveredByReport(listOf(compilerMessage)) shouldBe
            listOf(compilerMessage)
    }

    @Test
    fun `toResponseMaps serializes problem fields`() {
        val problems = listOf(
            BuildProblemSnapshot(
                label = "Compilation failed",
                details = "cannot find symbol",
                severity = "error",
                solutions = listOf("Check dependencies"),
                contextualLabel = "Task :compileJava",
            ),
        )

        val response = ProblemsSerializer.toResponseMaps(problems).single()

        response["label"] shouldBe "Compilation failed"
        response["details"] shouldBe "cannot find symbol"
        response["severity"] shouldBe "error"
        response["solutions"] shouldBe listOf("Check dependencies")
        response["contextualLabel"] shouldBe "Task :compileJava"
        response.containsKey("originLocations") shouldBe false
        response.containsKey("contextualLocations") shouldBe false
    }

    @Test
    fun `fromFailureResult extracts problems from failures and nested causes`() {
        val problem = problemProxy(
            displayName = "Missing dependency",
            details = "Could not resolve com.example:lib:1.0",
            severity = Severity.ERROR,
            solutions = listOf("Add the dependency to your build file"),
            contextualLabel = "configuration ':app'",
        )
        val cause = failureProxy(message = "cause", problems = emptyList())
        val failure = failureProxy(
            message = "Build failed",
            problems = listOf(problem),
            causes = listOf(cause),
        )
        val result = failureResultProxy(listOf(failure))

        val extracted = ProblemsSerializer.fromFailureResult(result)

        extracted shouldHaveSize 1
        extracted.single().label shouldBe "Missing dependency"
        extracted.single().severity shouldBe "error"
    }

    @Test
    fun `fromFailure caps cause traversal at MAX_CAUSE_DEPTH`() {
        fun chain(remaining: Int): Failure {
            val problem = problemProxy(
                displayName = "problem-depth-$remaining",
                details = null,
                severity = Severity.ERROR,
            )
            return failureProxy(
                message = "failure-$remaining",
                problems = listOf(problem),
                causes = if (remaining > 0) listOf(chain(remaining - 1)) else emptyList(),
            )
        }

        val extracted = ProblemsSerializer.fromFailure(chain(5))

        extracted.map { it.label } shouldBe listOf(
            "problem-depth-5",
            "problem-depth-4",
            "problem-depth-3",
        )
    }

    @Test
    fun `fromFailure caps causes per failure at MAX_CAUSES_PER_FAILURE`() {
        val causes = (1..10).map { index ->
            failureProxy(
                message = "cause-$index",
                problems = listOf(
                    problemProxy(
                        displayName = "problem-cause-$index",
                        details = null,
                        severity = Severity.ERROR,
                    ),
                ),
            )
        }
        val failure = failureProxy(message = "root", problems = emptyList(), causes = causes)

        val extracted = ProblemsSerializer.fromFailure(failure)

        extracted.map { it.label } shouldBe (1..5).map { "problem-cause-$it" }
    }

    @Test
    fun `fromFailure terminates on cyclic causes`() {
        val problem = problemProxy(
            displayName = "cyclic-problem",
            details = null,
            severity = Severity.ERROR,
        )
        val causes = mutableListOf<Failure>()
        val cyclic = Proxy.newProxyInstance(
            Failure::class.java.classLoader,
            arrayOf(Failure::class.java),
            InvocationHandler { _, method, _ ->
                when (method.name) {
                    "getProblems" -> listOf(problem)
                    "getCauses" -> causes
                    else -> null
                }
            },
        ) as Failure
        causes.add(cyclic)

        val extracted = ProblemsSerializer.fromFailure(cyclic)

        extracted.map { it.label } shouldBe List(3) { "cyclic-problem" }
    }

    @Test
    fun `fromProblemEvent extracts single problems`() {
        val problem = problemProxy(
            displayName = "Deprecated API usage",
            details = "Task uses a deprecated input property",
            severity = Severity.WARNING,
            solutions = listOf("Use the new property"),
            contextualLabel = "Task :compileJava",
        )

        val extracted = ProblemsSerializer.fromProblemEvent(singleProblemEventProxy(problem))

        extracted shouldHaveSize 1
        extracted.single().label shouldBe "Deprecated API usage"
        extracted.single().severity shouldBe "warning"
        extracted.single().contextualLabel shouldBe "Task :compileJava"
        extracted.single().originLocations.shouldBeEmpty()
        extracted.single().contextualLocations.shouldBeEmpty()
    }

    @Test
    fun `fromProblemEvent serializes LineInFileLocation path and line`() {
        val problem = problemProxy(
            displayName = "Compilation failed",
            details = "cannot find symbol",
            severity = Severity.ERROR,
            originLocations = listOf(lineInFileLocationProxy("src/main/java/App.java", 24, column = 8)),
            contextualLocations = listOf(lineInFileLocationProxy("build.gradle.kts", 12)),
        )

        val extracted = ProblemsSerializer.fromProblemEvent(singleProblemEventProxy(problem)).single()

        extracted.originLocations.single().path shouldBe "src/main/java/App.java"
        extracted.originLocations.single().line shouldBe 24
        extracted.originLocations.single().column shouldBe 8
        extracted.contextualLocations.single().path shouldBe "build.gradle.kts"
        extracted.contextualLocations.single().line shouldBe 12

        val response = ProblemsSerializer.toResponseMaps(listOf(extracted)).single()
        (response["originLocations"] as List<*>).single() shouldBe mapOf(
            "path" to "src/main/java/App.java",
            "line" to 24,
            "column" to 8,
        )
        (response["contextualLocations"] as List<*>).single() shouldBe mapOf(
            "path" to "build.gradle.kts",
            "line" to 12,
        )
    }

    @Test
    fun `fromProblemEvent treats missing location APIs as empty lists`() {
        val problem = problemProxy(
            displayName = "Legacy problem",
            details = "no locations",
            severity = Severity.WARNING,
            locationsError = AbstractMethodError("getOriginLocations"),
        )

        val extracted = ProblemsSerializer.fromProblemEvent(singleProblemEventProxy(problem)).single()

        extracted.originLocations.shouldBeEmpty()
        extracted.contextualLocations.shouldBeEmpty()
        ProblemsSerializer.toResponseMaps(listOf(extracted)).single()
            .containsKey("originLocations") shouldBe false
    }

    @Test
    fun `fromProblemEvent copies aggregation context locations`() {
        val problem = problemProxy(
            displayName = "Compilation failed",
            details = null,
            severity = Severity.ERROR,
        )
        val aggregation = problemAggregationProxy(
            problem = problem,
            contexts = listOf(
                problemContextProxy(
                    details = "cannot find symbol",
                    solutions = emptyList(),
                    originLocations = listOf(lineInFileLocationProxy("src/Foo.kt", 10)),
                ),
            ),
        )

        val extracted = ProblemsSerializer.fromProblemEvent(problemAggregationEventProxy(aggregation)).single()

        extracted.originLocations.single().path shouldBe "src/Foo.kt"
        extracted.originLocations.single().line shouldBe 10
    }

    @Test
    fun `fromProblemEvent keeps valid locations when one location throws`() {
        val problem = problemProxy(
            displayName = "Compilation failed",
            details = "cannot find symbol",
            severity = Severity.ERROR,
            originLocations = listOf(
                throwingFileLocationProxy(),
                lineInFileLocationProxy("src/main/java/App.java", 24),
            ),
        )

        val extracted = ProblemsSerializer.fromProblemEvent(singleProblemEventProxy(problem)).single()

        extracted.originLocations.single().path shouldBe "src/main/java/App.java"
        extracted.originLocations.single().line shouldBe 24
    }

    @Test
    fun `fromProblemEvent propagates unexpected location list failures`() {
        val problem = problemProxy(
            displayName = "Broken locations",
            details = "getter throws",
            severity = Severity.ERROR,
            locationsError = RuntimeException("unexpected location failure"),
        )

        shouldThrow<RuntimeException> {
            ProblemsSerializer.fromProblemEvent(singleProblemEventProxy(problem))
        }
    }

    @Test
    fun `fromProblemEvent expands problem aggregations into snapshots`() {
        val problem = problemProxy(
            displayName = "Compilation failed",
            details = null,
            severity = Severity.ERROR,
            solutions = emptyList(),
            contextualLabel = null,
        )
        val aggregation = problemAggregationProxy(
            problem = problem,
            contexts = listOf(
                problemContextProxy(
                    details = "cannot find symbol",
                    solutions = listOf("Add the missing dependency"),
                ),
            ),
        )

        val extracted = ProblemsSerializer.fromProblemEvent(problemAggregationEventProxy(aggregation))

        extracted shouldHaveSize 1
        extracted.single().label shouldBe "Compilation failed"
        extracted.single().details shouldBe "cannot find symbol"
        extracted.single().solutions shouldBe listOf("Add the missing dependency")
    }

    @Test
    fun `fromProblemEvent converts summaries into compact snapshots`() {
        val problem = problemProxy(
            displayName = "Deprecated API usage",
            details = null,
            severity = Severity.WARNING,
            solutions = emptyList(),
            contextualLabel = null,
        )

        val extracted = ProblemsSerializer.fromProblemEvent(
            problemSummariesEventProxy(listOf(problemSummaryProxy(problem, 3))),
        )

        extracted shouldHaveSize 1
        extracted.single().label shouldBe "Deprecated API usage"
        extracted.single().details shouldBe "Occurred 3 times"
    }

    @Test
    fun `mergeDistinct keeps first occurrence of duplicate problems`() {
        val target = mutableListOf(
            BuildProblemSnapshot(label = "A", details = "same"),
            BuildProblemSnapshot(label = "B"),
        )
        val additions = listOf(
            BuildProblemSnapshot(label = "A", details = "same"),
            BuildProblemSnapshot(label = "C"),
        )

        ProblemsSerializer.mergeDistinct(target, additions)

        target shouldHaveSize 3
        target.map { it.label } shouldBe listOf("A", "B", "C")
    }

    @Test
    fun `mergeDistinct unions solutions when duplicate problems are merged`() {
        val target = mutableListOf(
            BuildProblemSnapshot(label = "A", details = "same", solutions = listOf("Fix A")),
        )
        val additions = listOf(
            BuildProblemSnapshot(label = "A", details = "same", solutions = listOf("Fix B", "Fix A")),
        )

        ProblemsSerializer.mergeDistinct(target, additions)

        target shouldHaveSize 1
        target.single().solutions shouldBe listOf("Fix A", "Fix B")
    }

    @Test
    fun `mergeDistinct treats details and contextualLabel as distinct positions`() {
        val target = mutableListOf<BuildProblemSnapshot>()
        val additions = listOf(
            BuildProblemSnapshot(label = "L", details = null, contextualLabel = "X"),
            BuildProblemSnapshot(label = "L", details = "X", contextualLabel = null),
        )

        ProblemsSerializer.mergeDistinct(target, additions)

        target shouldHaveSize 2
    }

    @Test
    fun `mergeDistinct keeps same-named problems from different groups distinct`() {
        val javaProblem = problemProxy(
            displayName = "Java compilation problem",
            name = "compilation-problem",
            groupPath = listOf("compilation", "java"),
            details = "same details",
            severity = Severity.WARNING,
        )
        val kotlinProblem = problemProxy(
            displayName = "Kotlin compilation problem",
            name = "compilation-problem",
            groupPath = listOf("compilation", "kotlin"),
            details = "same details",
            severity = Severity.WARNING,
        )
        val target = mutableListOf<BuildProblemSnapshot>()

        ProblemsSerializer.mergeDistinct(
            target,
            ProblemsSerializer.fromProblemEvent(singleProblemEventProxy(javaProblem)),
        )
        ProblemsSerializer.mergeDistinct(
            target,
            ProblemsSerializer.fromProblemEvent(singleProblemEventProxy(kotlinProblem)),
        )

        target shouldHaveSize 2
        target.map { it.label } shouldBe listOf("compilation-problem", "compilation-problem")
        target.map { it.groupPath } shouldBe listOf(
            listOf("compilation", "java"),
            listOf("compilation", "kotlin"),
        )
    }

    @Test
    fun `toResponseMaps includes non-empty problem group path`() {
        val response = ProblemsSerializer.toResponseMaps(
            listOf(
                BuildProblemSnapshot(
                    label = "compilation-problem",
                    groupPath = listOf("compilation", "java"),
                ),
            ),
        ).single()

        response["groupPath"] shouldBe listOf("compilation", "java")
    }

    @Test
    fun `fromFailure maps unknown severity to unknown`() {
        val problem = problemProxy(
            displayName = "Future problem",
            details = "details",
            severity = unknownSeverityProxy(),
            solutions = emptyList(),
            contextualLabel = null,
        )
        val failure = failureProxy(message = "Build failed", problems = listOf(problem))

        val extracted = ProblemsSerializer.fromFailure(failure)

        extracted shouldHaveSize 1
        extracted.single().severity shouldBe "unknown"
    }

    private fun unknownSeverityProxy(): Severity =
        Proxy.newProxyInstance(
            Severity::class.java.classLoader,
            arrayOf(Severity::class.java),
            InvocationHandler { _, method, _ ->
                when (method.name) {
                    "isKnown" -> false
                    "toString" -> "UNKNOWN_FUTURE_SEVERITY"
                    else -> null
                }
            },
        ) as Severity

    private fun failureResultProxy(failures: List<Failure>): FailureResult =
        Proxy.newProxyInstance(
            FailureResult::class.java.classLoader,
            arrayOf(FailureResult::class.java),
            InvocationHandler { _, method, _ ->
                when (method.name) {
                    "getFailures" -> failures
                    "getStartTime", "getEndTime" -> 0L
                    else -> null
                }
            },
        ) as FailureResult

    private fun failureProxy(
        message: String,
        problems: List<Problem>,
        causes: List<Failure> = emptyList(),
    ): Failure =
        Proxy.newProxyInstance(
            Failure::class.java.classLoader,
            arrayOf(Failure::class.java),
            InvocationHandler { _, method, _ ->
                when (method.name) {
                    "getMessage" -> message
                    "getDescription" -> null
                    "getProblems" -> problems
                    "getCauses" -> causes
                    else -> null
                }
            },
        ) as Failure
}
