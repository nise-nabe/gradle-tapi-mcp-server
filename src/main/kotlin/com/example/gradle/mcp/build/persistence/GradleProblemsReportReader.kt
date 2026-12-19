package com.example.gradle.mcp.build.persistence

import com.example.gradle.mcp.build.BuildProblemSnapshot
import com.example.gradle.mcp.build.ProblemLocationSnapshot
import com.example.gradle.mcp.protocol.mcpJson
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import java.io.File
import java.time.Instant

/**
 * Reads Gradle's HTML problems report when the configuration-cache recorder
 * could not snapshot diagnostics before the build process exited.
 */
internal object GradleProblemsReportReader {
    private val diagnosticsScript =
        Regex(
            """(?s)<script type="application/json" id="diagnostics">\s*(.*?)\s*</script>""",
        )
    private val skippedDirectoryNames = setOf(".gradle", ".git", "node_modules", ".idea")
    private const val REPORT_FINISH_SKEW_MS = 5_000L

    fun problemsForFailedCompile(
        artifacts: PersistedBuildArtifacts,
        status: String,
        isRunning: Boolean,
    ): List<BuildProblemSnapshot> {
        if (!artifacts.gradleFailures?.problems.isNullOrEmpty()) {
            return emptyList()
        }
        if (isRunning && !hasFailedTask(artifacts.events)) {
            return emptyList()
        }
        if (!isRunning && status != "failed") {
            return emptyList()
        }
        val projectDirectory = projectDirectory(artifacts.recordDir) ?: return emptyList()
        val startedAtMillis = parseStartedAtMillis(artifacts.gradleResult?.startedAt) ?: return emptyList()
        val finishedAtMillis = parseStartedAtMillis(artifacts.gradleResult?.finishedAt)
        val baseline = readBaseline(artifacts.recordDir)
        return reportFiles(projectDirectory, startedAtMillis, finishedAtMillis, baseline)
            .flatMap { readProblems(it) }
            .filter { it.severity.equals("error", ignoreCase = true) }
    }

    fun compileFailureProblems(events: List<DiskBuildEvent>): List<BuildProblemSnapshot> =
        events.mapNotNull { event ->
            if (event.eventType != "TASK_FAIL" ||
                !event.displayName.contains("compile", ignoreCase = true)
            ) {
                return@mapNotNull null
            }
            BuildProblemSnapshot(
                label = "Compilation failed",
                details = event.outcome,
                severity = "error",
                contextualLabel = event.displayName,
            )
        }

    internal fun hasFailedTask(events: List<DiskBuildEvent>): Boolean =
        events.any { event -> event.eventType == "TASK_FAIL" }

    internal fun projectDirectory(recordDir: File): File? {
        val recordsRoot = recordDir.parentFile ?: return null
        val gradleDir = recordsRoot.parentFile ?: return null
        return gradleDir.parentFile
    }

    fun writeBaseline(projectDirectory: File, recordDir: File) {
        val baseline = allReportFiles(projectDirectory).associate { report ->
            report.canonicalPath to report.lastModified()
        }
        recordDir.mkdirs()
        File(recordDir, McpBuildRecordPaths.PROBLEMS_REPORT_BASELINE_FILE)
            .writeText(mcpJson.encodeToString(baseline))
    }

    internal fun allReportFiles(projectDirectory: File): List<File> {
        val found = mutableListOf<File>()
        search(
            projectDirectory,
            found,
            startedAtMillis = 0L,
            finishedAtMillis = null,
            baseline = emptyMap(),
            depth = 0,
            requireFresh = false,
        )
        return found
    }

    internal fun reportFiles(
        projectDirectory: File,
        startedAtMillis: Long,
        finishedAtMillis: Long?,
        baseline: Map<String, Long>,
    ): List<File> {
        val found = mutableListOf<File>()
        search(projectDirectory, found, startedAtMillis, finishedAtMillis, baseline, 0, requireFresh = true)
        return found
    }

    internal fun readProblems(reportFile: File): List<BuildProblemSnapshot> {
        if (!reportFile.isFile) {
            return emptyList()
        }
        return runCatching {
            val html = reportFile.readText()
            val payload = diagnosticsScript.find(html)?.groupValues?.get(1) ?: return emptyList()
            val parsed = mcpJson.parseToJsonElement(payload)
            val diagnostics = parsed as? JsonArray ?: return emptyList()
            diagnostics.mapNotNull { element ->
                (element as? JsonObject)?.let(::snapshotFromDiagnostic)
            }
        }.getOrDefault(emptyList())
    }

    private fun search(
        dir: File,
        found: MutableList<File>,
        startedAtMillis: Long,
        finishedAtMillis: Long?,
        baseline: Map<String, Long>,
        depth: Int,
        requireFresh: Boolean,
    ) {
        if (!dir.isDirectory || depth > 8 || dir.name in skippedDirectoryNames) {
            return
        }
        val report = File(dir, "build/reports/problems/problems-report.html")
        if (report.isFile &&
            (!requireFresh || isCurrentBuildReport(report, startedAtMillis, finishedAtMillis, baseline))
        ) {
            found.add(report)
        }
        dir.listFiles()?.forEach { child ->
            if (child.isDirectory && child.name != "build") {
                search(child, found, startedAtMillis, finishedAtMillis, baseline, depth + 1, requireFresh)
            }
        }
    }

    private fun isCurrentBuildReport(
        report: File,
        startedAtMillis: Long,
        finishedAtMillis: Long?,
        baseline: Map<String, Long>,
    ): Boolean {
        if (!report.isFile || report.lastModified() < startedAtMillis) {
            return false
        }
        if (finishedAtMillis != null && report.lastModified() > finishedAtMillis + REPORT_FINISH_SKEW_MS) {
            return false
        }
        val previous = baseline[report.canonicalPath] ?: return true
        return report.lastModified() > previous
    }

    private fun readBaseline(recordDir: File): Map<String, Long> {
        val file = McpBuildRecordPaths.safeRecordFile(recordDir, McpBuildRecordPaths.PROBLEMS_REPORT_BASELINE_FILE)
            ?: return emptyMap()
        return runCatching {
            val parsed = mcpJson.parseToJsonElement(file.readText()) as? JsonObject ?: return emptyMap()
            parsed.mapNotNull { (path, value) ->
                val millis = (value as? JsonPrimitive)?.longOrNull
                    ?: (value as? JsonPrimitive)?.contentOrNull?.toLongOrNull()
                if (millis == null) null else path to millis
            }.toMap()
        }.getOrDefault(emptyMap())
    }

    private fun parseStartedAtMillis(startedAt: String?): Long? =
        startedAt?.let { runCatching { Instant.parse(it).toEpochMilli() }.getOrNull() }

    private fun snapshotFromDiagnostic(diagnostic: JsonObject): BuildProblemSnapshot? {
        val ids = diagnostic["problemId"] as? JsonArray
        val names = ids.orEmpty().mapNotNull { item ->
            when (item) {
                is JsonObject -> item.string("displayName") ?: item.string("name")
                is JsonPrimitive -> item.contentOrNull
                else -> null
            }?.trim()?.takeIf { it.isNotEmpty() }
        }
        val label = names.lastOrNull()
            ?: diagnostic.string("contextualLabel")
            ?: diagnostic.string("problemDetails")
            ?: return null
        val locations = (diagnostic["locations"] as? JsonArray).orEmpty().mapNotNull { item ->
            val location = item as? JsonObject ?: return@mapNotNull null
            val path = location.string("path") ?: return@mapNotNull null
            ProblemLocationSnapshot(
                path = path,
                line = location.int("line")?.takeIf { it > 0 },
                column = location.int("column")?.takeIf { it > 0 },
            )
        }
        val solutions = (diagnostic["solutions"] as? JsonArray).orEmpty().mapNotNull { item ->
            (item as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
        }
        return BuildProblemSnapshot(
            label = label,
            groupPath = names.dropLast(1),
            details = diagnostic.string("problemDetails"),
            severity = diagnostic.string("severity")?.lowercase(),
            solutions = solutions,
            contextualLabel = diagnostic.string("contextualLabel"),
            originLocations = locations,
        )
    }

    private fun JsonObject.string(key: String): String? =
        (this[key] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }

    private fun JsonObject.int(key: String): Int? =
        (this[key] as? JsonPrimitive)?.intOrNull

}
