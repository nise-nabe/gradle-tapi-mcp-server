package com.example.gradle.mcp.dependency

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.file.Files

class DependencyIndexStoreIncrementalTest {
    @TempDir
    lateinit var tempDir: File

    @Test
    fun `changing one member reuses the unchanged member shard`() {
        val first = File(tempDir, "first").apply { mkdirs() }
        val second = File(tempDir, "second").apply { mkdirs() }
        File(first, "A.kt").writeText("class Alpha\n")
        val secondFile = File(second, "B.kt")
        secondFile.writeText("class Beta\n")
        val project = File(tempDir, "project").apply { mkdirs() }
        val store = DependencyIndexStore()

        fun index() = store.index(
            IndexRequest(
                projectDirectory = project,
                tokenMode = TokenMode.IDENTS,
                sourcePaths = listOf(SourcePathRef(first), SourcePathRef(second)),
            ),
            connection = null,
        )

        fun hitCount(query: String) = store.search(
            SearchRequest(
                projectDirectory = project,
                query = query,
                tokenMode = TokenMode.IDENTS,
                limit = Int.MAX_VALUE,
            ),
        ).hitCount

        val initial = index()
        initial.reusedMemberCount shouldBe 0
        hitCount("Alpha") shouldBe 1
        hitCount("Beta") shouldBe 1

        secondFile.writeText("class BetaLongerName\nclass Gamma\n")
        val rebuilt = index()

        rebuilt.reusedMemberCount shouldBe 1
        hitCount("Alpha") shouldBe 1
        hitCount("Beta") shouldBe 0
        hitCount("BetaLongerName") shouldBe 1
        hitCount("Gamma") shouldBe 1
    }

    @Test
    fun `forceReindex bypasses member shard reuse`() {
        val first = File(tempDir, "force-first").apply { mkdirs() }
        val second = File(tempDir, "force-second").apply { mkdirs() }
        File(first, "A.kt").writeText("class Alpha\n")
        File(second, "B.kt").writeText("class Beta\n")
        val project = File(tempDir, "force-project").apply { mkdirs() }
        val store = DependencyIndexStore()
        val request = IndexRequest(
            projectDirectory = project,
            tokenMode = TokenMode.IDENTS,
            sourcePaths = listOf(SourcePathRef(first), SourcePathRef(second)),
        )
        store.index(request, connection = null)

        val forced = store.index(request.copy(forceReindex = true), connection = null)

        forced.reusedMemberCount shouldBe null
    }

    @Test
    fun `merged member shards produce the same hits as direct indexing`() {
        val first = File(tempDir, "equiv-first").apply { mkdirs() }
        val second = File(tempDir, "equiv-second").apply { mkdirs() }
        File(first, "A.kt").writeText(
            "class Alpha\nfun use() { Shared(); Alpha() }\n",
        )
        File(second, "B.kt").writeText(
            "class Beta\nfun useBeta() { Shared(); Beta() }\n",
        )
        val members = listOf(
            KeepSetMember(gav = "local:first:0", sourceRoot = first),
            KeepSetMember(gav = "local:second:0", sourceRoot = second),
        )
        val direct = NameLocateIndex.build(
            members = members,
            tokenMode = TokenMode.IDENTS,
            fingerprint = "0".repeat(64),
            keepSetMode = "explicit",
        )
        val project = File(tempDir, "equiv-project").apply { mkdirs() }
        val store = DependencyIndexStore()
        store.index(
            IndexRequest(
                projectDirectory = project,
                tokenMode = TokenMode.IDENTS,
                sourcePaths = listOf(
                    SourcePathRef(first, group = "local", name = "first", version = "0"),
                    SourcePathRef(second, group = "local", name = "second", version = "0"),
                ),
            ),
            connection = null,
        )

        for (name in listOf("Shared", "Alpha", "Beta")) {
            val expected = direct.locate(name, limit = Int.MAX_VALUE)
            val actual = store.search(
                SearchRequest(
                    projectDirectory = project,
                    query = name,
                    tokenMode = TokenMode.IDENTS,
                    limit = Int.MAX_VALUE,
                ),
            ).hits.map { it.copy(sourceRoot = null) }
            actual shouldBe expected
        }
        direct.close()
    }



    @Test
    fun `stale shard sweep deletes symlinks without deleting their targets`() {
        val first = File(tempDir, "symlink-first").apply { mkdirs() }
        val second = File(tempDir, "symlink-second").apply { mkdirs() }
        File(first, "A.kt").writeText("class Alpha\n")
        File(second, "B.kt").writeText("class Beta\n")
        val project = File(tempDir, "symlink-project").apply { mkdirs() }
        val shardRoot = File(project, ".gradle/mcp-dependency-sources/idents.members").apply { mkdirs() }
        val outside = File(tempDir, "outside-cache").apply { mkdirs() }
        val outsideFile = File(outside, "keep.txt").apply { writeText("keep") }
        val staleShardLink = File(shardRoot, "a".repeat(64))
        Files.createSymbolicLink(staleShardLink.toPath(), outside.toPath())
        val staleTime = System.currentTimeMillis() - 8L * 24 * 60 * 60 * 1000
        outside.setLastModified(staleTime)

        DependencyIndexStore().index(
            IndexRequest(
                projectDirectory = project,
                tokenMode = TokenMode.IDENTS,
                sourcePaths = listOf(SourcePathRef(first), SourcePathRef(second)),
            ),
            connection = null,
        )

        outsideFile.isFile shouldBe true
        Files.exists(staleShardLink.toPath()) shouldBe false
    }



    @Test
    fun `same size and timestamp source replacement still invalidates the member shard`() {
        val first = File(tempDir, "content-first").apply { mkdirs() }
        val second = File(tempDir, "content-second").apply { mkdirs() }
        val firstFile = File(first, "A.kt")
        firstFile.writeText("class Alpha\n")
        val fixedTime = 1_700_000_000_000L
        firstFile.setLastModified(fixedTime)
        val secondFile = File(second, "B.kt")
        secondFile.writeText("class Beta\n")
        val project = File(tempDir, "content-project").apply { mkdirs() }
        val store = DependencyIndexStore()

        fun index() = store.index(
            IndexRequest(
                projectDirectory = project,
                tokenMode = TokenMode.IDENTS,
                sourcePaths = listOf(SourcePathRef(first), SourcePathRef(second)),
            ),
            connection = null,
        )

        fun hits(query: String) = store.search(
            SearchRequest(
                projectDirectory = project,
                query = query,
                tokenMode = TokenMode.IDENTS,
                limit = Int.MAX_VALUE,
            ),
        ).hits

        index()
        firstFile.writeText("class Omega\n")
        firstFile.setLastModified(fixedTime)
        secondFile.writeText("class BetaLongerName\n")

        val rebuilt = index()
        rebuilt.reusedMemberCount shouldBe 0
        hits("Alpha").size shouldBe 0
        hits("Omega").size shouldBe 1
        hits("BetaLongerName").size shouldBe 1
    }


}
