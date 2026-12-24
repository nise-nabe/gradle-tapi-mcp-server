package com.example.gradle.mcp.connection

import com.example.gradle.mcp.protocol.McpErrorCode
import com.example.gradle.mcp.protocol.McpException
import com.example.gradle.mcp.util.realPathResolvingSymlinks
import java.io.File
import java.nio.file.Files
import java.nio.file.Path

/**
 * Server-wide filesystem boundary for Gradle projects. `UNRESTRICTED` preserves
 * the single-workspace default; once roots are configured, clients cannot make
 * a session escape them even by passing an explicit projectDirectory.
 */
class ProjectAccessPolicy private constructor(
    private val allowedRoots: List<Path>?,
) {
    fun isAllowed(directory: File): Boolean {
        val roots = allowedRoots ?: return true
        val candidate = realPathResolvingSymlinks(directory).normalize()
        return roots.any { root -> candidate == root || candidate.startsWith(root) }
    }

    fun requireAllowed(directory: File): File {
        val roots = allowedRoots ?: return directory
        val candidate = realPathResolvingSymlinks(directory).normalize()
        if (!isAllowedPath(candidate)) {
            throw McpException(
                McpErrorCode.INVALID_ARGUMENT,
                "projectDirectory is outside the server's allowed project roots: ${directory.path}",
            )
        }
        val buildRoot = nearestGradleSettingsRoot(candidate)
        if (buildRoot != null && !isAllowedPath(buildRoot)) {
            throw McpException(
                McpErrorCode.INVALID_ARGUMENT,
                "projectDirectory belongs to a Gradle build outside the server's allowed project roots: ${buildRoot.toFile().path}",
            )
        }
        return directory
    }

    private fun isAllowedPath(candidate: Path): Boolean {
        val roots = allowedRoots ?: return true
        return roots.any { root -> candidate == root || candidate.startsWith(root) }
    }

    /**
     * Gradle connects to the nearest ancestor settings build, not merely to the
     * directory passed by the client. Checking only that directory would let a
     * child inside an allowed root silently configure and execute its parent
     * build outside the boundary.
     */
    private fun nearestGradleSettingsRoot(directory: Path): Path? {
        // Gradle treats a directory named buildSrc as its own build root and
        // deliberately does not continue settings discovery into the parent.
        if (directory.fileName?.toString() == "buildSrc") {
            return directory
        }
        var current = directory
        while (true) {
            if (SETTINGS_FILE_NAMES.any { Files.isRegularFile(current.resolve(it)) }) {
                return current
            }
            current = current.parent ?: return null
        }
    }

    companion object {
        private val SETTINGS_FILE_NAMES = listOf("settings.gradle", "settings.gradle.kts", "settings.gradle.dcl")

        val UNRESTRICTED = ProjectAccessPolicy(null)

        fun fromDirectories(directories: List<File>?): ProjectAccessPolicy {
            if (directories == null) return UNRESTRICTED
            return ProjectAccessPolicy(
                directories.map { realPathResolvingSymlinks(it).normalize() }
                    .distinct(),
            )
        }
    }
}
