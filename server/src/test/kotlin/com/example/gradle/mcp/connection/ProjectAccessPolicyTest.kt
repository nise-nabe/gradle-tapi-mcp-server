package com.example.gradle.mcp.connection

import com.example.gradle.mcp.protocol.McpErrorCode
import com.example.gradle.mcp.protocol.McpException
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.file.Files

class ProjectAccessPolicyTest {
    @Test
    fun `allows configured roots and their children but rejects siblings`(@TempDir tempDir: File) {
        val allowed = File(tempDir, "allowed").also { it.mkdirs() }
        val child = File(allowed, "child/project").also { it.mkdirs() }
        val sibling = File(tempDir, "sibling").also { it.mkdirs() }
        val policy = ProjectAccessPolicy.fromDirectories(listOf(allowed))

        policy.isAllowed(allowed).shouldBeTrue()
        policy.isAllowed(child).shouldBeTrue()
        policy.isAllowed(sibling).shouldBeFalse()

        val error = shouldThrow<McpException> {
            policy.requireAllowed(sibling)
        }
        error.code shouldBe McpErrorCode.INVALID_ARGUMENT
        error.message shouldContain "outside the server's allowed project roots"
    }

    @Test
    fun `rejects symlink escapes from an allowed root`(@TempDir tempDir: File) {
        val allowed = File(tempDir, "allowed").also { it.mkdirs() }
        val outside = File(tempDir, "outside").also { it.mkdirs() }
        val link = File(allowed, "linked-project")
        assumeSymbolicLink(link, outside)

        val policy = ProjectAccessPolicy.fromDirectories(listOf(allowed))

        policy.isAllowed(link).shouldBeFalse()
    }


    @Test
    fun `rejects a child whose effective Gradle build root is outside the allowlist`(@TempDir tempDir: File) {
        val parentBuild = File(tempDir, "parent-build").also { it.mkdirs() }
        File(parentBuild, "settings.gradle.kts").writeText("rootProject.name = \"parent\"\n")
        val allowed = File(parentBuild, "allowed").also { it.mkdirs() }
        val child = File(allowed, "child").also { it.mkdirs() }
        val policy = ProjectAccessPolicy.fromDirectories(listOf(allowed))

        val error = shouldThrow<McpException> {
            policy.requireAllowed(child)
        }

        error.code shouldBe McpErrorCode.INVALID_ARGUMENT
        error.message shouldContain "Gradle build outside the server's allowed project roots"
    }

    @Test
    fun `allows a child when its effective Gradle build root is inside the allowlist`(@TempDir tempDir: File) {
        val allowed = File(tempDir, "allowed").also { it.mkdirs() }
        File(allowed, "settings.gradle.kts").writeText("rootProject.name = \"allowed\"\n")
        val child = File(allowed, "child").also { it.mkdirs() }
        val policy = ProjectAccessPolicy.fromDirectories(listOf(allowed))

        policy.requireAllowed(child) shouldBe child
    }


    @Test
    fun `allows buildSrc as its own effective Gradle build root`(@TempDir tempDir: File) {
        val parentBuild = File(tempDir, "parent-build").also { it.mkdirs() }
        File(parentBuild, "settings.gradle.kts").writeText("rootProject.name = \"parent\"\n")
        val buildSrc = File(parentBuild, "buildSrc").also { it.mkdirs() }
        val policy = ProjectAccessPolicy.fromDirectories(listOf(buildSrc))

        policy.requireAllowed(buildSrc) shouldBe buildSrc
    }

    @Test
    fun `rejects a child below buildSrc when the parent build root is outside the allowlist`(@TempDir tempDir: File) {
        val parentBuild = File(tempDir, "parent-build").also { it.mkdirs() }
        File(parentBuild, "settings.gradle.kts").writeText("rootProject.name = \"parent\"\n")
        val buildSrc = File(parentBuild, "buildSrc").also { it.mkdirs() }
        val child = File(buildSrc, "src").also { it.mkdirs() }
        val policy = ProjectAccessPolicy.fromDirectories(listOf(buildSrc))

        val error = shouldThrow<McpException> {
            policy.requireAllowed(child)
        }

        error.message shouldContain "Gradle build outside the server's allowed project roots"
    }

    @Test
    fun `unrestricted policy accepts any project`(@TempDir project: File) {
        ProjectAccessPolicy.UNRESTRICTED.isAllowed(project).shouldBeTrue()
    }

    private fun assumeSymbolicLink(link: File, target: File) {
        try {
            Files.createSymbolicLink(link.toPath(), target.toPath())
        } catch (_: Exception) {
            assumeTrue(false, "symlinks not supported on this platform")
        }
    }
}
