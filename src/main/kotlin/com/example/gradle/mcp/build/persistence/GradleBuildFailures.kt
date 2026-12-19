package com.example.gradle.mcp.build.persistence

import com.example.gradle.mcp.build.BuildProblemSnapshot
import com.example.gradle.mcp.build.FailedTestSnapshot
import kotlinx.serialization.Serializable

/**
 * Durable test and problem snapshot written by the configuration-cache init script.
 * Disk reads use this when `mcp-result.json` was never written.
 */
@Serializable
data class GradleBuildFailures(
    val schemaVersion: Int = 1,
    val testFailures: List<FailedTestSnapshot> = emptyList(),
    val flakyTests: List<FailedTestSnapshot> = emptyList(),
    val problems: List<BuildProblemSnapshot> = emptyList(),
)
