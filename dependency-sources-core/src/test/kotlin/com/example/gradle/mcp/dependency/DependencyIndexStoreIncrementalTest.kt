package com.example.gradle.mcp.dependency

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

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
}
