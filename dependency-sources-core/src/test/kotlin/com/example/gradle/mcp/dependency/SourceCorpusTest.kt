package com.example.gradle.mcp.dependency

import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Assertions.assertTimeoutPreemptively
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import java.time.Duration

class SourceCorpusTest {
    @TempDir
    lateinit var tempDir: File

    @Test
    fun `directory corpus skips symlinked directories and files`() {
        val root = File(tempDir, "root").apply { mkdirs() }
        File(root, "Inside.kt").writeText("class Inside\n")
        val outside = File(tempDir, "outside").apply { mkdirs() }
        val outsideFile = File(outside, "Outside.kt").apply { writeText("class Outside\n") }
        Files.createSymbolicLink(File(root, "linked-dir").toPath(), outside.toPath())
        Files.createSymbolicLink(File(root, "LinkedOutside.kt").toPath(), outsideFile.toPath())

        val documents = SourceTreeCorpus.load(KeepSetMember(gav = "local:root:0", sourceRoot = root))

        documents.map { it.path } shouldContainExactly listOf("Inside.kt")
        documents.single().text shouldBe "class Inside\n"
    }

    @Test
    fun `directory corpus terminates on symlink cycles`() {
        val root = File(tempDir, "cycle-root").apply { mkdirs() }
        File(root, "Inside.kt").writeText("class Inside\n")
        Files.createSymbolicLink(File(root, "loop").toPath(), root.toPath())

        val documents = assertTimeoutPreemptively<List<SourceDocument>>(Duration.ofSeconds(5)) {
            SourceTreeCorpus.load(KeepSetMember(gav = "local:root:0", sourceRoot = root))
        }

        documents.map { it.path } shouldContainExactly listOf("Inside.kt")
    }

    @Test
    fun `directory corpus enforces per-file and member byte limits`() {
        val root = File(tempDir, "limited-root").apply { mkdirs() }
        File(root, "small.kt").writeText("1234")
        File(root, "large.kt").writeText("123456")
        val member = KeepSetMember(gav = "local:root:0", sourceRoot = root)
        val documents = ArrayList<SourceDocument>()

        SourceTreeCorpus.forEachDocument(
            member = member,
            maxTotalBytes = 100,
            maxFileBytes = 5,
        ) { documents.add(it) }

        documents.map { it.path } shouldContainExactly listOf("small.kt")
    }

    @Test
    fun `directory corpus stops at the member byte limit`() {
        val root = File(tempDir, "total-limited-root").apply { mkdirs() }
        File(root, "a.kt").writeText("0123456789")
        File(root, "b.kt").writeText("0123456789")
        val member = KeepSetMember(gav = "local:root:0", sourceRoot = root)
        val documents = ArrayList<SourceDocument>()

        SourceTreeCorpus.forEachDocument(
            member = member,
            maxTotalBytes = 15,
            maxFileBytes = 100,
        ) { documents.add(it) }

        documents.size shouldBe 1
        documents.single().text.length shouldBe 10
    }



    @Test
    fun `directory corpus and fingerprint skip unreadable subdirectories`() {
        assumeTrue(tempDir.toPath().fileSystem.supportedFileAttributeViews().contains("posix"))
        val root = File(tempDir, "permission-root").apply { mkdirs() }
        File(root, "Inside.kt").writeText("class Inside\n")
        val unreadable = File(root, "unreadable").apply { mkdirs() }
        File(unreadable, "Hidden.kt").writeText("class Hidden\n")
        val permissions = PosixFilePermissions.fromString("---------")
        val readablePermissions = PosixFilePermissions.fromString("rwx------")
        Files.setPosixFilePermissions(unreadable.toPath(), permissions)
        try {
            val member = KeepSetMember(gav = "local:root:0", sourceRoot = root)

            val documents = SourceTreeCorpus.load(member)
            val fingerprint = KeepSetFingerprint.compute(TokenMode.ALL, "explicit", listOf(member))

            documents.map { it.path } shouldContainExactly listOf("Inside.kt")
            fingerprint.length shouldBe 64
        } finally {
            Files.setPosixFilePermissions(unreadable.toPath(), readablePermissions)
        }
    }

    @Test
    fun `fingerprint changes when a source file symlink is renamed`() {
        val target = File(tempDir, "Target.kt").apply { writeText("class Target\n") }
        val firstLink = File(tempDir, "First.kt").toPath()
        Files.createSymbolicLink(firstLink, target.toPath())
        val member = KeepSetMember(gav = "local:root:0", sourceRoot = firstLink.toFile())

        val before = KeepSetFingerprint.compute(TokenMode.ALL, "explicit", listOf(member))

        Files.delete(firstLink)
        val secondLink = File(tempDir, "Second.kt").toPath()
        Files.createSymbolicLink(secondLink, target.toPath())
        val renamed = member.copy(sourceRoot = secondLink.toFile(), fingerprintFile = secondLink.toFile())
        val after = KeepSetFingerprint.compute(TokenMode.ALL, "explicit", listOf(renamed))

        (after != before) shouldBe true
    }

    @Test
    fun `fingerprint ignores symlinked files outside the tree`() {
        val root = File(tempDir, "fingerprint-root").apply { mkdirs() }
        File(root, "Inside.kt").writeText("class Inside\n")
        val outside = File(tempDir, "fingerprint-outside").apply { mkdirs() }
        val outsideFile = File(outside, "Outside.kt").apply { writeText("class Before\n") }
        Files.createSymbolicLink(File(root, "linked-dir").toPath(), outside.toPath())
        val member = KeepSetMember(gav = "local:root:0", sourceRoot = root)

        val before = KeepSetFingerprint.compute(TokenMode.ALL, "explicit", listOf(member))
        outsideFile.writeText("class After\n")
        val after = KeepSetFingerprint.compute(TokenMode.ALL, "explicit", listOf(member))

        after shouldBe before
    }
}
