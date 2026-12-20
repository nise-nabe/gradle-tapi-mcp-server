package com.example.gradle.mcp.build

import com.example.gradle.mcp.cache.CompletedBuildSnapshot
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.time.Instant

class BuildRegistryTest {
    @TempDir
    lateinit var tempDir: File

    @Test
    fun `last completed snapshots evict the least recently used project`() {
        val registry = BuildRegistry()
        val projects = (0..10).map { index ->
            File(tempDir, "project-$index").apply { mkdirs() }
        }
        projects.forEachIndexed { index, project ->
            registry.putLastCompletedSnapshot(snapshot(project, "build-$index"))
        }

        registry.lastCompletedBuildSnapshot(projects.first()).shouldBeNull()
        registry.lastCompletedBuildSnapshot(projects.last()).shouldNotBeNull().buildId shouldBe "build-10"
    }

    @Test
    fun `reading a last completed snapshot protects it from eviction`() {
        val registry = BuildRegistry()
        val projects = (0..10).map { index ->
            File(tempDir, "protected-project-$index").apply { mkdirs() }
        }
        projects.take(10).forEachIndexed { index, project ->
            registry.putLastCompletedSnapshot(snapshot(project, "build-$index"))
        }
        registry.lastCompletedBuildSnapshot(projects[0]).shouldNotBeNull()

        registry.putLastCompletedSnapshot(snapshot(projects[10], "build-10"))

        registry.lastCompletedBuildSnapshot(projects[0]).shouldNotBeNull().buildId shouldBe "build-0"
        registry.lastCompletedBuildSnapshot(projects[1]).shouldBeNull()
    }

    private fun snapshot(project: File, buildId: String): CompletedBuildSnapshot =
        CompletedBuildSnapshot(
            buildId = buildId,
            kind = BuildKind.TASKS,
            tasks = listOf("build"),
            testClasses = emptyList(),
            finishedAt = Instant.parse("2026-01-01T00:00:00Z"),
            outcome = "success",
            stdout = "",
            projectDirectory = project.absolutePath,
        )
}
