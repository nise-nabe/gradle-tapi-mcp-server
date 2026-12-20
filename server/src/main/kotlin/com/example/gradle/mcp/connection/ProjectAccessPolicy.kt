package com.example.gradle.mcp.connection

import com.example.gradle.mcp.protocol.McpErrorCode
import com.example.gradle.mcp.protocol.McpException
import com.example.gradle.mcp.util.realPathResolvingSymlinks
import java.io.File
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
        if (!isAllowed(directory)) {
            throw McpException(
                McpErrorCode.INVALID_ARGUMENT,
                "projectDirectory is outside the server's allowed project roots: ${directory.path}",
            )
        }
        return directory
    }

    companion object {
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
