package com.example.gradle.mcp.build.persistence

import com.example.gradle.mcp.util.realPathResolvingSymlinks
import java.io.File
import java.nio.file.Files
import java.nio.file.Path

object McpBuildRecordPaths {
    const val RECORDS_ROOT = ".gradle/mcp-builds"
    const val LAUNCHER_DIR = "_launcher"
    const val LAUNCHER_METADATA_SUFFIX = ".json"
    private const val MAX_BUILD_ID_LENGTH = 128

    const val GRADLE_RESULT_FILE = "gradle-result.json"
    const val GRADLE_FAILURES_FILE = "gradle-failures.json"
    const val PROBLEMS_REPORT_BASELINE_FILE = "problems-report-baseline.json"
    const val PROBLEMS_REPORT_RECOVERED_FILE = "problems-report-recovered"
    const val MCP_RESULT_FILE = "mcp-result.json"
    const val EVENTS_FILE = "events.ndjson"
    const val STDOUT_LOG = "stdout.log"
    const val STDERR_LOG = "stderr.log"

    fun recordsRoot(projectDirectory: File): File =
        File(projectDirectory, RECORDS_ROOT)

    fun launcherMetadataFile(projectDirectory: File, buildId: String): File? {
        if (!isSafeBuildId(buildId)) return null
        return File(recordsRoot(projectDirectory), LAUNCHER_DIR).resolve(buildId + LAUNCHER_METADATA_SUFFIX)
    }

    fun isSafeBuildId(buildId: String): Boolean {
        if (buildId.isBlank() || buildId.length > MAX_BUILD_ID_LENGTH) {
            return false
        }
        if (buildId == "." || buildId == "..") {
            return false
        }
        if ('/' in buildId || '\\' in buildId || ".." in buildId) {
            return false
        }
        if (buildId.any { it.isISOControl() }) {
            return false
        }
        return true
    }

    fun recordDirectory(projectDirectory: File, buildId: String): File? {
        if (!isSafeBuildId(buildId)) {
            return null
        }
        val projectRoot = realPath(projectDirectory)
        val rootPath = realPath(recordsRoot(projectDirectory))
        if (!rootPath.startsWith(projectRoot)) {
            return null
        }
        val recordPath = realPath(File(rootPath.toFile(), buildId))
        if (recordPath == rootPath || !recordPath.startsWith(rootPath)) {
            return null
        }
        return recordPath.toFile()
    }

    internal fun safeRecordFile(recordDir: File, name: String): File? {
        val recordRoot = realPath(recordDir)
        val candidate = File(recordDir, name)
        val path = candidate.toPath()
        if (!Files.isRegularFile(path)) {
            return null
        }
        if (Files.isSymbolicLink(path)) {
            return null
        }
        val resolved = realPath(candidate)
        if (resolved != recordRoot && !resolved.startsWith(recordRoot)) {
            return null
        }
        return candidate
    }

    private fun realPath(file: File): Path = realPathResolvingSymlinks(file)
}
