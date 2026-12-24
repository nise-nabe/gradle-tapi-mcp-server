package com.example.gradle.mcp.model.resolution

import com.example.gradle.mcp.protocol.McpErrorCode
import com.example.gradle.mcp.protocol.McpException
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.shouldBe
import org.gradle.tooling.GradleConnector
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit

/**
 * Real Gradle Tooling API run for configuration resolution under parallel, isolated project,
 * and configuration-cache execution. Not a unit test: [tasks.test] excludes this class;
 * `dependencyResolutionIntegrationTest` runs it.
 */
@Timeout(value = 4, unit = TimeUnit.MINUTES)
class DependencyResolutionGradleIntegrationTest {
    @TempDir
    lateinit var projectDir: Path

    @Test
    fun `resolves a subproject configuration when parallel and isolated projects are enabled`() {
        writeFixture(projectDir)
        GradleConnector.newConnector()
            .forProjectDirectory(projectDir.toFile())
            .useGradleVersion("9.9.4")
            .connect()
            .use { connection ->
                val model = fetchDependencyResolution(
                    connection,
                    DependencyResolutionQuery(
                        projectPath = "sub-a",
                        configuration = "runtimeClasspath",
                        dependency = null,
                        maxDependencies = 0,
                        maxComponents = 0,
                        includeAttributes = false,
                        includeOutgoingVariants = false,
                        maxConfigurations = 0,
                        prepareTasks = emptyList(),
                    ),
                )

                model.projectPath shouldBe ":sub-a"
                model.totalDependencyCount shouldBe 1
                model.dependencies.single().isResolved.shouldBeTrue()
            }
    }

    @Test
    fun `lists a subproject configuration catalog when parallel and isolated projects are enabled`() {
        writeFixture(projectDir)
        GradleConnector.newConnector()
            .forProjectDirectory(projectDir.toFile())
            .useGradleVersion("9.9.4")
            .connect()
            .use { connection ->
                val model = fetchDependencyResolution(
                    connection,
                    DependencyResolutionQuery(
                        projectPath = ":sub-a",
                        configuration = null,
                        dependency = null,
                        maxDependencies = 0,
                        maxComponents = 0,
                        includeAttributes = true,
                        includeOutgoingVariants = true,
                        maxConfigurations = 0,
                        prepareTasks = emptyList(),
                    ),
                )

                model.projectPath shouldBe ":sub-a"
                val runtimeClasspath = model.configurations.single { it.name == "runtimeClasspath" }
                runtimeClasspath.isCanBeResolved.shouldBeTrue()
                runtimeClasspath.outgoingVariants.isEmpty().shouldBeTrue()

                val rootModel = fetchDependencyResolution(
                    connection,
                    DependencyResolutionQuery(
                        projectPath = null,
                        configuration = null,
                        dependency = null,
                        maxDependencies = 0,
                        maxComponents = 0,
                        includeAttributes = false,
                        includeOutgoingVariants = false,
                        maxConfigurations = 0,
                        prepareTasks = emptyList(),
                    ),
                )
                rootModel.projectPath shouldBe ":"
            }
    }

    @Test
    fun `distinguishes same project paths from different included builds`() {
        writeCompositeFixture(projectDir)
        GradleConnector.newConnector()
            .forProjectDirectory(projectDir.toFile())
            .useGradleVersion("9.9.4")
            .connect()
            .use { connection ->
                val model = fetchDependencyResolution(
                    connection,
                    DependencyResolutionQuery(
                        projectPath = null,
                        configuration = "runtimeClasspath",
                        dependency = null,
                        maxDependencies = 0,
                        maxComponents = 0,
                        includeAttributes = false,
                        includeOutgoingVariants = false,
                        maxConfigurations = 0,
                        prepareTasks = emptyList(),
                    ),
                )

                val selectedProjects = model.dependencies
                    .mapNotNull { it.selected }
                    .filter { it.module == ":app" }
                selectedProjects.size shouldBe 2
                selectedProjects.map { it.buildTreePath }.toSet().size shouldBe 2
                model.components.map { it.id }
                    .filter { it.module == ":app" }
                    .map { it.buildTreePath }
                    .toSet()
                    .size shouldBe 2
            }
    }

    @Test
    fun `rejects an unknown subproject path`() {
        writeFixture(projectDir)
        GradleConnector.newConnector()
            .forProjectDirectory(projectDir.toFile())
            .useGradleVersion("9.9.4")
            .connect()
            .use { connection ->
                val exception = assertThrows<McpException> {
                    fetchDependencyResolution(
                        connection,
                        DependencyResolutionQuery(
                            projectPath = ":missing",
                            configuration = null,
                            dependency = null,
                            maxDependencies = 0,
                            maxComponents = 0,
                            includeAttributes = false,
                            includeOutgoingVariants = false,
                            maxConfigurations = 0,
                            prepareTasks = emptyList(),
                        ),
                    )
                }

                exception.code shouldBe McpErrorCode.INVALID_ARGUMENT
                exception.message shouldBe "Unknown projectPath: :missing"
            }
    }
}

private fun writeFixture(projectDir: Path) {
    Files.writeString(
        projectDir.resolve("settings.gradle.kts"),
        """
        rootProject.name = "parallel-isolated-resolution-fixture"
        include("sub-a", "sub-b")
        """.trimIndent(),
    )
    Files.writeString(
        projectDir.resolve("gradle.properties"),
        "org.gradle.parallel=true\norg.gradle.isolated-projects=true\norg.gradle.configuration-cache=true\n",
    )
    Files.createDirectories(projectDir.resolve("sub-a"))
    Files.createDirectories(projectDir.resolve("sub-b"))
    Files.writeString(
        projectDir.resolve("sub-a/build.gradle.kts"),
        """
        plugins {
            `java-library`
        }

        dependencies {
            implementation(project(":sub-b"))
        }
        """.trimIndent(),
    )
    Files.writeString(
        projectDir.resolve("sub-b/build.gradle.kts"),
        """
        plugins {
            `java-library`
        }
        """.trimIndent(),
    )
}

private fun writeCompositeFixture(projectDir: Path) {
    Files.writeString(
        projectDir.resolve("settings.gradle.kts"),
        """
        rootProject.name = "composite-resolution-fixture"
        includeBuild("included-one")
        includeBuild("included-two")
        """.trimIndent(),
    )
    Files.writeString(
        projectDir.resolve("gradle.properties"),
        "org.gradle.parallel=true\norg.gradle.isolated-projects=true\norg.gradle.configuration-cache=true\n",
    )
    Files.writeString(
        projectDir.resolve("build.gradle.kts"),
        """
        plugins {
            java
        }

        dependencies {
            implementation("com.example.one:app:1.0")
            implementation("com.example.two:app:1.0")
        }
        """.trimIndent(),
    )
    writeIncludedBuild(projectDir, "included-one", "com.example.one")
    writeIncludedBuild(projectDir, "included-two", "com.example.two")
}

private fun writeIncludedBuild(projectDir: Path, directoryName: String, group: String) {
    val buildDir = projectDir.resolve(directoryName)
    Files.createDirectories(buildDir.resolve("app"))
    Files.writeString(
        buildDir.resolve("settings.gradle.kts"),
        """
        rootProject.name = "$directoryName"
        include("app")
        """.trimIndent(),
    )
    Files.writeString(
        buildDir.resolve("app/build.gradle.kts"),
        """
        plugins {
            `java-library`
        }

        group = "$group"
        version = "1.0"
        """.trimIndent(),
    )
}
