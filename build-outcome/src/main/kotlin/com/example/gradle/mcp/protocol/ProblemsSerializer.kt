package com.example.gradle.mcp.protocol

import com.example.gradle.mcp.build.BuildProblemSnapshot
import com.example.gradle.mcp.build.ProblemLocationSnapshot
import org.gradle.tooling.Failure
import org.gradle.tooling.events.FailureResult
import org.gradle.tooling.events.problems.FileLocation
import org.gradle.tooling.events.problems.LineInFileLocation
import org.gradle.tooling.events.problems.Location
import org.gradle.tooling.events.problems.Problem
import org.gradle.tooling.events.problems.ProblemAggregation
import org.gradle.tooling.events.problems.ProblemAggregationEvent
import org.gradle.tooling.events.problems.ProblemContext
import org.gradle.tooling.events.problems.ProblemDefinition
import org.gradle.tooling.events.problems.ProblemEvent
import org.gradle.tooling.events.problems.ProblemId
import org.gradle.tooling.events.problems.ProblemSummariesEvent
import org.gradle.tooling.events.problems.ProblemSummary
import org.gradle.tooling.events.problems.Severity
import org.gradle.tooling.events.problems.SingleProblemEvent

object ProblemsSerializer {
    private const val MAX_PROBLEM_GROUP_DEPTH = 32
    private const val MAX_CAUSE_DEPTH = 2
    private const val MAX_CAUSES_PER_FAILURE = 5

    fun fromFailureResult(result: FailureResult): List<BuildProblemSnapshot> =
        result.failures.flatMap { failure -> fromFailure(failure) }

    fun fromProblemEvent(event: ProblemEvent): List<BuildProblemSnapshot> =
        when (event) {
            is SingleProblemEvent -> listOf(fromProblem(event.problem))
            is ProblemAggregationEvent -> fromProblemAggregation(event.problemAggregation)
            is ProblemSummariesEvent -> fromProblemSummaries(event.problemSummaries)
            else -> emptyList()
        }

    fun fromFailure(failure: Failure): List<BuildProblemSnapshot> {
        val collected = mutableListOf<BuildProblemSnapshot>()
        collectProblems(failure, collected)
        return collected
    }

    fun fromProblem(problem: Problem): BuildProblemSnapshot = toSnapshot(problem)

    fun mergeDistinct(
        target: MutableList<BuildProblemSnapshot>,
        additions: List<BuildProblemSnapshot>,
    ): Boolean {
        if (additions.isEmpty()) {
            return false
        }
        var changed = false
        val indexByKey = target.withIndex()
            .associate { (index, problem) -> problem.dedupeKey() to index }
            .toMutableMap()
        additions.forEach { problem ->
            val key = problem.dedupeKey()
            val existingIndex = indexByKey[key]
            if (existingIndex == null) {
                indexByKey[key] = target.size
                target.add(problem)
                changed = true
            } else {
                val existing = target[existingIndex]
                val mergedSolutions = (existing.solutions + problem.solutions).distinct()
                if (mergedSolutions != existing.solutions) {
                    target[existingIndex] = existing.copy(solutions = mergedSolutions)
                    changed = true
                }
            }
        }
        val filtered = dropCompilerMessagesCoveredByReport(target)
        if (filtered.size != target.size) {
            target.clear()
            target.addAll(filtered)
            changed = true
        }
        return changed
    }

    fun mergedDistinct(
        initial: List<BuildProblemSnapshot>,
        additions: List<BuildProblemSnapshot>,
    ): List<BuildProblemSnapshot> =
        initial.toMutableList().also { merged ->
            mergeDistinct(merged, additions)
        }

    /**
     * The init-script recorder snapshots raw compiler output lines as
     * `Compilation error` problems, and the HTML problems report can carry the
     * same compiler error as a richer diagnostic (label, file and line). When
     * a report diagnostic already contains the compiler line's message text,
     * drop the bare compiler-message snapshot so agents see one problem per
     * compiler error.
     */
    fun dropCompilerMessagesCoveredByReport(
        problems: List<BuildProblemSnapshot>,
    ): List<BuildProblemSnapshot> {
        val reportProblems = problems.filter { it.label != COMPILER_MESSAGE_LABEL }
        if (reportProblems.isEmpty()) {
            return problems
        }
        return problems.filterNot { problem ->
            problem.label == COMPILER_MESSAGE_LABEL &&
                reportProblems.any { report -> reportCoversCompilerMessage(report, problem) }
        }
    }

    const val COMPILER_MESSAGE_LABEL = "Compilation error"
    private const val MIN_COMPILER_MESSAGE_CORE_CHARS = 8

    private val kotlinCompilerLinePrefix = Regex("""^e:\s+(\S+?):(\d+):\d+\s+(.+)$""")

    internal fun reportCoversCompilerMessage(
        report: BuildProblemSnapshot,
        compilerMessage: BuildProblemSnapshot,
    ): Boolean {
        val text = compilerMessage.details ?: compilerMessage.contextualLabel ?: return false
        val lineMatch = kotlinCompilerLinePrefix.find(text.trim())
        val core = lineMatch?.groupValues?.get(3) ?: text.trim()
        if (core.length < MIN_COMPILER_MESSAGE_CORE_CHARS) {
            return false
        }
        val textCovered = report.details?.contains(core) == true ||
            report.contextualLabel?.contains(core) == true ||
            report.label.contains(core)
        if (!textCovered) {
            return false
        }
        // Two files can produce the same error text while the report covers
        // only one of them; when both sides carry a file location, require
        // the locations to agree so the uncovered file's error survives.
        if (lineMatch == null || report.originLocations.isEmpty()) {
            return true
        }
        val compilerPath = normalizeCompilerPath(lineMatch.groupValues[1])
        val compilerLine = lineMatch.groupValues[2].toIntOrNull()
        return report.originLocations.any { location ->
            location.line == compilerLine &&
                sameFilePath(normalizeCompilerPath(location.path.orEmpty()), compilerPath)
        }
    }

    private fun normalizeCompilerPath(path: String): String =
        path.removePrefix("file://").trimEnd('/')

    // Same-named files in different directories must stay distinct, so a bare
    // file-name comparison is not enough; accept exact equality or a path
    // boundary suffix in either direction (one side may be relative).
    private fun sameFilePath(first: String, second: String): Boolean {
        if (first.isEmpty() || second.isEmpty()) {
            return false
        }
        return first == second || first.endsWith("/$second") || second.endsWith("/$first")
    }

    fun toResponseMaps(problems: List<BuildProblemSnapshot>): List<Map<String, Any?>> =
        problems.map { problem ->
            buildMap {
                put("label", problem.label)
                if (problem.groupPath.isNotEmpty()) {
                    put("groupPath", problem.groupPath)
                }
                problem.details?.let { put("details", it) }
                problem.severity?.let { put("severity", it) }
                if (problem.solutions.isNotEmpty()) {
                    put("solutions", problem.solutions)
                }
                problem.contextualLabel?.let { put("contextualLabel", it) }
                locationResponse(problem.originLocations)?.let { put("originLocations", it) }
                locationResponse(problem.contextualLocations)?.let { put("contextualLocations", it) }
            }
        }

    private fun collectProblems(
        failure: Failure,
        into: MutableList<BuildProblemSnapshot>,
        depth: Int = 0,
    ) {
        runCatching {
            failure.problems.orEmpty().forEach { problem ->
                into.add(fromProblem(problem))
            }
        }
        if (depth >= MAX_CAUSE_DEPTH) {
            return
        }
        runCatching {
            failure.causes.orEmpty()
                .take(MAX_CAUSES_PER_FAILURE)
                .forEach { cause ->
                    collectProblems(cause, into, depth + 1)
                }
        }
    }

    private fun fromProblemAggregation(aggregation: ProblemAggregation): List<BuildProblemSnapshot> {
        val contexts = aggregation.problemContext
        if (contexts.isEmpty()) {
            return listOf(toSnapshot(aggregation.definition))
        }
        return contexts.map { context ->
            toSnapshot(aggregation.definition, context)
        }
    }

    private fun fromProblemSummaries(summaries: List<ProblemSummary>): List<BuildProblemSnapshot> =
        summaries.map { summary ->
            BuildProblemSnapshot(
                label = problemLabel(summary.problemId),
                groupPath = problemGroupPath(summary.problemId),
                details = summary.count?.let { count -> "Occurred $count times" },
            )
        }

    private fun toSnapshot(problem: Problem): BuildProblemSnapshot {
        val definition = problem.definition
        return BuildProblemSnapshot(
            label = problemLabel(definition.id),
            groupPath = problemGroupPath(definition.id),
            details = problem.details?.details?.takeIf { it.isNotBlank() },
            severity = severityName(definition.severity),
            solutions = problem.solutions.mapNotNull { it.solution.takeIf(String::isNotBlank) },
            contextualLabel = problem.contextualLabel?.contextualLabel?.takeIf { it.isNotBlank() },
            originLocations = safeLocations { problem.originLocations },
            contextualLocations = safeLocations { problem.contextualLocations },
        )
    }

    private fun toSnapshot(definition: ProblemDefinition): BuildProblemSnapshot =
        BuildProblemSnapshot(
            label = problemLabel(definition.id),
            groupPath = problemGroupPath(definition.id),
            severity = severityName(definition.severity),
        )

    private fun toSnapshot(
        definition: ProblemDefinition,
        context: ProblemContext,
    ): BuildProblemSnapshot =
        BuildProblemSnapshot(
            label = problemLabel(definition.id),
            groupPath = problemGroupPath(definition.id),
            details = context.details?.details?.takeIf { it.isNotBlank() }
                ?: context.failure?.message?.takeIf { it.isNotBlank() },
            severity = severityName(definition.severity),
            solutions = context.solutions.mapNotNull { it.solution.takeIf(String::isNotBlank) },
            originLocations = safeLocations { context.originLocations },
            contextualLocations = safeLocations { context.contextualLocations },
        )

    private fun safeLocations(getter: () -> Collection<Location>?): List<ProblemLocationSnapshot> =
        try {
            locationSnapshots(getter())
        } catch (_: AbstractMethodError) {
            emptyList()
        }

    private fun locationSnapshots(locations: Collection<Location>?): List<ProblemLocationSnapshot> =
        locations.orEmpty().mapNotNull { location ->
            try {
                toLocationSnapshot(location)
            } catch (_: AbstractMethodError) {
                null
            } catch (_: Exception) {
                null
            }
        }

    private fun toLocationSnapshot(location: Location): ProblemLocationSnapshot? {
        val path = (location as? FileLocation)?.path?.takeIf { it.isNotBlank() }
        val lineInFile = location as? LineInFileLocation
        val line = lineInFile?.line?.takeIf { it > 0 }
        val column = lineInFile?.column?.takeIf { it > 0 }
        if (path == null && line == null) {
            return null
        }
        return ProblemLocationSnapshot(path = path, line = line, column = column)
    }

    private fun locationResponse(locations: List<ProblemLocationSnapshot>): List<Map<String, Any?>>? {
        if (locations.isEmpty()) {
            return null
        }
        return locations.map { location ->
            buildMap {
                location.path?.let { put("path", it) }
                location.line?.let { put("line", it) }
                location.column?.let { put("column", it) }
            }
        }
    }

    private fun problemLabel(problemId: ProblemId): String = problemId.name

    private fun problemGroupPath(problemId: ProblemId): List<String> {
        val groups = mutableListOf<String>()
        var group = problemId.group
        var depth = 0
        while (group != null && depth < MAX_PROBLEM_GROUP_DEPTH) {
            group.name.takeIf { it.isNotBlank() }?.let(groups::add)
            group = group.parent
            depth += 1
        }
        return groups.asReversed()
    }

    private fun severityName(severity: Severity): String? =
        when {
            severity === Severity.ERROR -> "error"
            severity === Severity.WARNING -> "warning"
            severity === Severity.ADVICE -> "advice"
            !severity.isKnown -> "unknown"
            else -> null
        }
}
