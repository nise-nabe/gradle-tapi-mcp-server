package com.example.gradle.mcp.dependency.mcp

import com.example.gradle.mcp.dependency.IndexFormat
import com.example.gradle.mcp.dependency.SourcesJarFetcher
import com.example.gradle.mcp.protocol.McpException
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeInstanceOf
import org.gradle.tooling.ProjectConnection
import org.gradle.tooling.model.DomainObjectSet
import org.gradle.tooling.model.GradleModuleVersion
import org.gradle.tooling.model.GradleProject
import org.gradle.tooling.model.idea.IdeaDependency
import org.gradle.tooling.model.idea.IdeaModule
import org.gradle.tooling.model.idea.IdeaProject
import org.gradle.tooling.model.idea.IdeaSingleEntryLibraryDependency
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.lang.reflect.InvocationHandler
import java.lang.reflect.Proxy
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class DependencySourcesFacadeTest {
    @TempDir
    lateinit var tempDir: File

    @Test
    fun `indexes sourcePaths and searches with matching tokenMode`() {
        val sources = File(tempDir, "src").apply { mkdirs() }
        File(sources, "Demo.kt").writeText(
            """
            // Foo helper
            class Bar { fun Foo() {} }
            """.trimIndent(),
        )
        val project = File(tempDir, "project").apply { mkdirs() }
        val access = StubAccess(project)
        val facade = DependencySourcesFacade()

        val indexed = facade.index(
            mapOf(
                "sourcePaths" to listOf(mapOf("path" to sources.absolutePath)),
                "tokenMode" to "all",
            ),
            access,
        )
        indexed["cacheHit"] shouldBe false
        indexed["tokenMode"] shouldBe "all"
        indexed["formatVersion"] shouldBe IndexFormat.VERSION

        val searchAll = facade.search(
            mapOf("query" to "Foo", "tokenMode" to "all"),
            access,
        )
        @Suppress("UNCHECKED_CAST")
        val hitsAll = searchAll["hits"] as List<Map<String, Any?>>
        hitsAll.map { it["line"] as Int }.sorted() shouldContainExactly listOf(1, 2)

        facade.index(
            mapOf(
                "sourcePaths" to listOf(mapOf("path" to sources.absolutePath)),
                "tokenMode" to "idents",
            ),
            access,
        )
        val searchIdents = facade.search(
            mapOf("query" to "Foo", "tokenMode" to "idents"),
            access,
        )
        @Suppress("UNCHECKED_CAST")
        val hitsIdents = searchIdents["hits"] as List<Map<String, Any?>>
        hitsIdents.map { it["line"] as Int } shouldContainExactly listOf(2)
    }

    @Test
    fun `index response reports reused member count`() {
        val first = File(tempDir, "reuse-first").apply { mkdirs() }
        val second = File(tempDir, "reuse-second").apply { mkdirs() }
        File(first, "A.kt").writeText("class Alpha\n")
        val changing = File(second, "B.kt")
        changing.writeText("class Beta\n")
        val project = File(tempDir, "reuse-project").apply { mkdirs() }
        val access = StubAccess(project)
        val facade = DependencySourcesFacade()
        val args = mapOf(
            "sourcePaths" to listOf(
                mapOf("path" to first.absolutePath),
                mapOf("path" to second.absolutePath),
            ),
            "tokenMode" to "idents",
        )
        facade.index(args, access)["reusedMemberCount"] shouldBe 0

        changing.writeText("class BetaLonger\n")
        facade.index(args, access)["reusedMemberCount"] shouldBe 1
    }

    @Test
    fun `search without index fails with guidance`() {
        val project = File(tempDir, "empty-project").apply { mkdirs() }
        val access = StubAccess(project)
        val error = shouldThrow<IllegalArgumentException> {
            DependencySourcesFacade().search(mapOf("query" to "Foo"), access)
        }
        error.message shouldContain "gradle_index_dependency_sources"
    }

    @Test
    fun `tokenMode mismatch does not silently reuse other mode index`() {
        val sources = File(tempDir, "src2").apply { mkdirs() }
        File(sources, "A.kt").writeText("fun Foo() {}")
        val project = File(tempDir, "proj2").apply { mkdirs() }
        val access = StubAccess(project)
        val facade = DependencySourcesFacade()
        facade.index(
            mapOf(
                "sourcePaths" to listOf(mapOf("path" to sources.absolutePath)),
                "tokenMode" to "all",
            ),
            access,
        )
        val error = shouldThrow<IllegalArgumentException> {
            facade.search(mapOf("query" to "Foo", "tokenMode" to "idents"), access)
        }
        error.message shouldContain "gradle_index_dependency_sources"
    }

    @Test
    fun `non-array artifacts is rejected instead of falling back to Idea keep-set`() {
        val project = File(tempDir, "proj3").apply { mkdirs() }
        val access = StubAccess(project)
        val error = shouldThrow<IllegalArgumentException> {
            DependencySourcesFacade().index(
                mapOf("artifacts" to "com.example:lib:1.0"),
                access,
            )
        }
        error.message shouldContain "artifacts must be an array"
    }

    @Test
    fun `search limit one returns single hit`() {
        val sources = File(tempDir, "src-limit").apply { mkdirs() }
        File(sources, "A.kt").writeText("fun Foo() {}\nfun Foo() {}\n")
        val project = File(tempDir, "proj-limit").apply { mkdirs() }
        val access = StubAccess(project)
        val facade = DependencySourcesFacade()
        facade.index(
            mapOf(
                "sourcePaths" to listOf(mapOf("path" to sources.absolutePath)),
                "tokenMode" to "idents",
            ),
            access,
        )

        val search = facade.search(
            mapOf("query" to "Foo", "tokenMode" to "idents", "limit" to 1),
            access,
        )
        search["hitCount"] shouldBe 1
        search["hitsTruncated"] shouldBe true
        @Suppress("UNCHECKED_CAST")
        val hits = search["hits"] as List<Map<String, Any?>>
        hits.single()["line"] shouldBe 1
    }

    @Test
    fun `prefix search expands names and returns expansion metadata`() {
        val sources = File(tempDir, "src-prefix-facade").apply { mkdirs() }
        File(sources, "A.kt").writeText("class FooService\nclass FooRepository\nclass BarFoo\n")
        val project = File(tempDir, "proj-prefix-facade").apply { mkdirs() }
        val access = StubAccess(project)
        val facade = DependencySourcesFacade()
        facade.index(
            mapOf(
                "sourcePaths" to listOf(mapOf("path" to sources.absolutePath)),
                "tokenMode" to "idents",
            ),
            access,
        )

        val search = facade.search(
            mapOf(
                "query" to "Foo",
                "tokenMode" to "idents",
                "matchMode" to "prefix",
            ),
            access,
        )

        search["matchMode"] shouldBe "prefix"
        search["expandedNameCount"] shouldBe 2
        search["expandedNamesTruncated"] shouldBe false
        search["hitCount"] shouldBe 2
        @Suppress("UNCHECKED_CAST")
        val hits = search["hits"] as List<Map<String, Any?>>
        hits.map { (it["matchedQueries"] as List<*>).single() }.toSet() shouldBe
            setOf("FooService", "FooRepository")
    }

    @Test
    fun `searchMulti returns matchedQueries tags`() {
        val sources = File(tempDir, "src-multi-facade").apply { mkdirs() }
        File(sources, "A.kt").writeText("class A { HttpClient a; Foo b; }\n")
        val project = File(tempDir, "proj-multi-facade").apply { mkdirs() }
        val access = StubAccess(project)
        val facade = DependencySourcesFacade()
        facade.index(
            mapOf(
                "sourcePaths" to listOf(mapOf("path" to sources.absolutePath)),
                "tokenMode" to "idents",
            ),
            access,
        )

        val search = facade.searchMulti(
            mapOf("queries" to listOf("HttpClient", "Foo"), "tokenMode" to "idents"),
            access,
        )
        search["hitCount"] shouldBe 2
        @Suppress("UNCHECKED_CAST")
        val hits = search["hits"] as List<Map<String, Any?>>
        hits.single { (it["matchedQueries"] as List<*>).contains("HttpClient") }["matchedQueries"] shouldBe
            listOf("HttpClient")
    }

    @Test
    fun `searchMulti explicit null perQueryLimit wins over per_query_limit alias`() {
        val sources = File(tempDir, "src-alias-null").apply { mkdirs() }
        File(sources, "A.kt").writeText("fun Foo() {}\nfun Foo() {}\n")
        val project = File(tempDir, "proj-alias-null").apply { mkdirs() }
        val access = StubAccess(project)
        val facade = DependencySourcesFacade()
        facade.index(
            mapOf(
                "sourcePaths" to listOf(mapOf("path" to sources.absolutePath)),
                "tokenMode" to "idents",
            ),
            access,
        )

        @Suppress("UNCHECKED_CAST")
        val search = facade.searchMulti(
            linkedMapOf<String, Any?>(
                "queries" to listOf("Foo"),
                "tokenMode" to "idents",
                "perQueryLimit" to null,
                "per_query_limit" to 1,
            ) as Map<String, Any>,
            access,
        )
        search["hitCount"] shouldBe 2
        search["hitsTruncated"] shouldBe false
    }

    @Test
    fun `searchMulti accepts per_query_limit alias`() {
        val sources = File(tempDir, "src-alias").apply { mkdirs() }
        File(sources, "A.kt").writeText("fun Foo() {}\nfun Foo() {}\n")
        val project = File(tempDir, "proj-alias").apply { mkdirs() }
        val access = StubAccess(project)
        val facade = DependencySourcesFacade()
        facade.index(
            mapOf(
                "sourcePaths" to listOf(mapOf("path" to sources.absolutePath)),
                "tokenMode" to "idents",
            ),
            access,
        )

        val search = facade.searchMulti(
            mapOf("queries" to listOf("Foo"), "tokenMode" to "idents", "per_query_limit" to 1),
            access,
        )
        search["hitCount"] shouldBe 1
        search["hitsTruncated"] shouldBe true
    }

    @Test
    fun `search limit zero returns empty`() {
        val sources = File(tempDir, "src-zero-facade").apply { mkdirs() }
        File(sources, "A.kt").writeText("fun Foo() {}\n")
        val project = File(tempDir, "proj-zero-facade").apply { mkdirs() }
        val access = StubAccess(project)
        val facade = DependencySourcesFacade()
        facade.index(
            mapOf(
                "sourcePaths" to listOf(mapOf("path" to sources.absolutePath)),
                "tokenMode" to "idents",
            ),
            access,
        )

        val search = facade.search(
            mapOf("query" to "Foo", "tokenMode" to "idents", "limit" to 0),
            access,
        )
        search["hitCount"] shouldBe 0
        search["hitsTruncated"] shouldBe true
    }

    @Test
    fun `negative limit is rejected`() {
        val sources = File(tempDir, "src-neg").apply { mkdirs() }
        File(sources, "A.kt").writeText("fun Foo() {}\n")
        val project = File(tempDir, "proj-neg").apply { mkdirs() }
        val access = StubAccess(project)
        val facade = DependencySourcesFacade()
        facade.index(
            mapOf(
                "sourcePaths" to listOf(mapOf("path" to sources.absolutePath)),
                "tokenMode" to "idents",
            ),
            access,
        )

        val error = shouldThrow<McpException> {
            facade.search(mapOf("query" to "Foo", "tokenMode" to "idents", "limit" to -1), access)
        }
        error.message shouldContain "non-negative"
    }

    @Test
    fun `fractional limit is rejected`() {
        val sources = File(tempDir, "src-frac").apply { mkdirs() }
        File(sources, "A.kt").writeText("fun Foo() {}\n")
        val project = File(tempDir, "proj-frac").apply { mkdirs() }
        val access = StubAccess(project)
        val facade = DependencySourcesFacade()
        facade.index(
            mapOf(
                "sourcePaths" to listOf(mapOf("path" to sources.absolutePath)),
                "tokenMode" to "idents",
            ),
            access,
        )

        val error = shouldThrow<McpException> {
            facade.search(mapOf("query" to "Foo", "tokenMode" to "idents", "limit" to 1.5), access)
        }
        error.message shouldContain "non-negative integer"
    }

    @Test
    fun `explicit null limit behaves as unlimited`() {
        val sources = File(tempDir, "src-null-limit").apply { mkdirs() }
        File(sources, "A.kt").writeText("fun Foo() {}\nfun Foo() {}\n")
        val project = File(tempDir, "proj-null-limit").apply { mkdirs() }
        val access = StubAccess(project)
        val facade = DependencySourcesFacade()
        facade.index(
            mapOf(
                "sourcePaths" to listOf(mapOf("path" to sources.absolutePath)),
                "tokenMode" to "idents",
            ),
            access,
        )

        @Suppress("UNCHECKED_CAST")
        val args = linkedMapOf<String, Any?>(
            "query" to "Foo",
            "tokenMode" to "idents",
            "limit" to null,
        ) as Map<String, Any>
        val search = facade.search(args, access)
        search["hitCount"] shouldBe 2
        search["hitsTruncated"] shouldBe false
    }

    @Test
    fun `non-array sourcePaths is rejected`() {
        val project = File(tempDir, "proj4").apply { mkdirs() }
        val access = StubAccess(project)
        val error = shouldThrow<IllegalArgumentException> {
            DependencySourcesFacade().index(
                mapOf("sourcePaths" to mapOf("path" to "/tmp/x")),
                access,
            )
        }
        error.message shouldContain "sourcePaths must be an array"
    }

    @Test
    fun `artifacts index accepts explicit gradleUserHome matching connected home`() {
        val gradleHome = File(tempDir, "explicit-ghome")
        val jar = placeSourcesJar(gradleHome, "com.example", "explicit-lib", "1.0.0")
        val project = File(tempDir, "proj-explicit-ghome").apply { mkdirs() }
        val access = StubAccess(project, connectedGradleUserHome = gradleHome)
        val facade = DependencySourcesFacade()

        val indexed = facade.index(
            mapOf(
                "artifacts" to listOf(
                    mapOf("group" to "com.example", "name" to "explicit-lib", "version" to "1.0.0"),
                ),
                "gradleUserHome" to gradleHome.absolutePath,
                "tokenMode" to "idents",
            ),
            access,
        )
        indexed["memberCount"] shouldBe 1
        indexed["keepSetMode"] shouldBe "explicit"

        val search = facade.search(mapOf("query" to "ExplicitLib", "tokenMode" to "idents"), access)
        @Suppress("UNCHECKED_CAST")
        val hits = search["hits"] as List<Map<String, Any?>>
        hits.shouldHaveSize(1)
        hits.single()["path"] shouldBe "ExplicitLib.kt"
        jar.isFile shouldBe true
    }

    @Test
    fun `artifacts index rejects explicit gradleUserHome different from connected home`() {
        val gradleHome = File(tempDir, "rejected-explicit-ghome")
        val project = File(tempDir, "proj-rejected-explicit-ghome").apply { mkdirs() }
        val access = StubAccess(project, connectedGradleUserHome = File(tempDir, "connected-other-home"))

        val error = shouldThrow<IllegalArgumentException> {
            DependencySourcesFacade().index(
                mapOf(
                    "artifacts" to listOf(
                        mapOf("group" to "com.example", "name" to "rejected-lib", "version" to "1.0.0"),
                    ),
                    "gradleUserHome" to gradleHome.absolutePath,
                ),
                access,
            )
        }
        error.message shouldContain "connected project's Gradle user home"
    }

    @Test
    fun `artifacts index rejects explicit gradleUserHome without connected home`() {
        val project = File(tempDir, "proj-unconnected-explicit-ghome").apply { mkdirs() }
        val access = StubAccess(project, connectedGradleUserHome = null)

        val error = shouldThrow<IllegalArgumentException> {
            DependencySourcesFacade().index(
                mapOf(
                    "artifacts" to listOf(
                        mapOf("group" to "com.example", "name" to "rejected-lib", "version" to "1.0.0"),
                    ),
                    "gradleUserHome" to File(tempDir, "some-home").absolutePath,
                ),
                access,
            )
        }
        error.message shouldContain "requires a connected project"
    }

    @Test
    fun `artifacts index rejects relative explicit gradleUserHome`() {
        val project = File(tempDir, "proj-relative-explicit-ghome").apply { mkdirs() }
        val access = StubAccess(project)

        val error = shouldThrow<IllegalArgumentException> {
            DependencySourcesFacade().index(
                mapOf(
                    "artifacts" to listOf(
                        mapOf("group" to "com.example", "name" to "rejected-lib", "version" to "1.0.0"),
                    ),
                    "gradleUserHome" to "relative-home",
                ),
                access,
            )
        }
        error.message shouldContain "must be an absolute path"
    }

    @Test
    fun `artifacts index uses connected gradleUserHome when arg omitted`() {
        val connectedHome = File(tempDir, "connected-ghome")
        placeSourcesJar(connectedHome, "com.example", "connected-lib", "2.0.0")
        val project = File(tempDir, "proj-connected-ghome").apply { mkdirs() }
        val access = StubAccess(project, connectedGradleUserHome = connectedHome)
        val facade = DependencySourcesFacade()

        val indexed = facade.index(
            mapOf(
                "artifacts" to listOf(
                    mapOf("group" to "com.example", "name" to "connected-lib", "version" to "2.0.0"),
                ),
                "tokenMode" to "idents",
            ),
            access,
        )
        indexed["memberCount"] shouldBe 1
        indexed["keepSetMode"] shouldBe "explicit"
    }

    @Test
    fun `artifacts index fails when jar only exists under unused connected home`() {
        val unusedHome = File(tempDir, "unused-connected")
        placeSourcesJar(unusedHome, "com.example", "wrong-home", "3.0.0")
        val project = File(tempDir, "proj-wrong-home").apply { mkdirs() }
        val access = StubAccess(project, connectedGradleUserHome = File(tempDir, "empty-home").apply { mkdirs() })

        val error = shouldThrow<IllegalArgumentException> {
            DependencySourcesFacade().index(
                mapOf(
                    "artifacts" to listOf(
                        mapOf("group" to "com.example", "name" to "wrong-home", "version" to "3.0.0"),
                    ),
                ),
                access,
            )
        }
        error.message shouldContain "com.example:wrong-home:3.0.0"
        error.message shouldContain "downloadSources=true"
        error.message shouldContain "Searched:"
    }

    @Test
    fun `downloadSources indexes jar fetched into MCP cache`() {
        val project = File(tempDir, "proj-download").apply { mkdirs() }
        val access = StubAccess(project, connectedGradleUserHome = File(tempDir, "empty-dl-home").apply { mkdirs() })
        val fetcher = SourcesJarFetcher { artifact, destination ->
            destination.parentFile.mkdirs()
            java.util.zip.ZipOutputStream(destination.outputStream()).use { zip ->
                zip.putNextEntry(java.util.zip.ZipEntry("DownloadedLib.kt"))
                zip.write("class DownloadedLib\n".toByteArray())
                zip.closeEntry()
            }
            destination
        }
        val facade = DependencySourcesFacade(sourcesJarFetcher = fetcher)

        val indexed = facade.index(
            mapOf(
                "artifacts" to listOf(
                    mapOf("group" to "com.example", "name" to "downloaded-lib", "version" to "4.0.0"),
                ),
                "downloadSources" to true,
                "tokenMode" to "idents",
            ),
            access,
        )
        indexed["memberCount"] shouldBe 1
        @Suppress("UNCHECKED_CAST")
        (indexed["downloadedSources"] as List<String>) shouldContain "com.example:downloaded-lib:4.0.0"

        val search = facade.search(mapOf("query" to "DownloadedLib", "tokenMode" to "idents"), access)
        @Suppress("UNCHECKED_CAST")
        val hits = search["hits"] as List<Map<String, Any?>>
        hits.shouldHaveSize(1)

        val cacheJar = File(
            project,
            ".gradle/mcp-dependency-sources/jars/com/example/downloaded-lib/4.0.0/downloaded-lib-4.0.0-sources.jar",
        )
        cacheJar.isFile shouldBe true
    }

    @Test
    fun `sourcesRepositories rejects empty array`() {
        val project = File(tempDir, "proj-repos").apply { mkdirs() }
        val access = StubAccess(project)
        val error = shouldThrow<IllegalArgumentException> {
            DependencySourcesFacade().index(
                mapOf(
                    "artifacts" to listOf(
                        mapOf("group" to "com.example", "name" to "x", "version" to "1"),
                    ),
                    "downloadSources" to true,
                    "sourcesRepositories" to emptyList<String>(),
                ),
                access,
            )
        }
        error.message shouldContain "sourcesRepositories"
    }

    @Test
    fun `downloadSources string true is accepted`() {
        val project = File(tempDir, "proj-bool-string").apply { mkdirs() }
        val access = StubAccess(project, connectedGradleUserHome = File(tempDir, "bool-home").apply { mkdirs() })
        val fetcher = SourcesJarFetcher { _, destination ->
            destination.parentFile.mkdirs()
            java.util.zip.ZipOutputStream(destination.outputStream()).use { zip ->
                zip.putNextEntry(java.util.zip.ZipEntry("BoolLib.kt"))
                zip.write("class BoolLib\n".toByteArray())
                zip.closeEntry()
            }
            destination
        }
        val indexed = DependencySourcesFacade(sourcesJarFetcher = fetcher).index(
            mapOf(
                "artifacts" to listOf(
                    mapOf("group" to "com.example", "name" to "bool-lib", "version" to "1.0.0"),
                ),
                "downloadSources" to "true",
                "tokenMode" to "idents",
            ),
            access,
        )
        indexed["memberCount"] shouldBe 1
    }

    @Test
    fun `downloadSources non-boolean is rejected`() {
        val project = File(tempDir, "proj-bool-bad").apply { mkdirs() }
        val access = StubAccess(project)
        shouldThrow<McpException> {
            DependencySourcesFacade().index(
                mapOf(
                    "artifacts" to listOf(
                        mapOf("group" to "com.example", "name" to "x", "version" to "1"),
                    ),
                    "downloadSources" to 1,
                ),
                access,
            )
        }.message shouldContain "boolean"
    }

    @Test
    fun `sourcesRepositories with corporate base is accepted in index args`() {
        val project = File(tempDir, "proj-corp").apply { mkdirs() }
        val access = StubAccess(project, connectedGradleUserHome = File(tempDir, "corp-home").apply { mkdirs() })
        // Pre-seed MCP jars cache so indexing succeeds without a network fetch.
        val artifactPath = File(
            project,
            ".gradle/mcp-dependency-sources/jars/com/acme/core/1.0.0/core-1.0.0-sources.jar",
        )
        artifactPath.parentFile.mkdirs()
        java.util.zip.ZipOutputStream(artifactPath.outputStream()).use { zip ->
            zip.putNextEntry(java.util.zip.ZipEntry("Core.kt"))
            zip.write("class Core\n".toByteArray())
            zip.closeEntry()
        }
        val indexed = DependencySourcesFacade().index(
            mapOf(
                "artifacts" to listOf(
                    mapOf("group" to "com.acme", "name" to "core", "version" to "1.0.0"),
                ),
                "downloadSources" to true,
                "sourcesRepositories" to listOf("https://nexus.example.com/repository/maven-public/"),
                "tokenMode" to "idents",
            ),
            access,
        )
        indexed["memberCount"] shouldBe 1
        @Suppress("UNCHECKED_CAST")
        (indexed["downloadedSources"] as List<String>).shouldHaveSize(0)
    }

    @Test
    fun `read returns snippet from sources jar using gav and connected gradle home`() {
        val home = File(tempDir, "read-home")
        placeSourcesJar(home, "com.example", "readable", "1.2.3", sourceBody = multilineDemoSource())
        val project = File(tempDir, "proj-read").apply { mkdirs() }
        val access = StubAccess(project, connectedGradleUserHome = home)
        val facade = DependencySourcesFacade()

        val result = facade.read(
            mapOf(
                "gav" to "com.example:readable:1.2.3",
                "path" to "Readable.kt",
                "line" to 3,
                "contextLines" to 1,
            ),
            access,
        )

        result["gav"] shouldBe "com.example:readable:1.2.3"
        result["path"] shouldBe "Readable.kt"
        result["startLine"] shouldBe 2
        result["endLine"] shouldBe 4
        result["truncated"] shouldBe true
        (result["snippet"] as String) shouldContain "class Readable"
        (result["snippet"] as String) shouldContain "fun hit()"
    }

    @Test
    fun `read accepts group name version and explicit sourceRoot`() {
        val tree = File(tempDir, "read-tree").apply { mkdirs() }
        File(tree, "Demo.java").writeText("class Demo {}")
        val project = File(tempDir, "proj-read-root").apply { mkdirs() }
        val access = StubAccess(project)
        val facade = DependencySourcesFacade()

        val result = facade.read(
            mapOf(
                "group" to "local",
                "name" to "demo",
                "version" to "0",
                "path" to "Demo.java",
                "sourceRoot" to tree.absolutePath,
            ),
            access,
        )

        result["snippet"] shouldBe "class Demo {}"
        result["truncated"] shouldBe false
        result["startLine"] shouldBe 1
        result["endLine"] shouldBe 1
    }

    @Test
    fun `read rejects gav mixed with group fields`() {
        val project = File(tempDir, "proj-read-mixed").apply { mkdirs() }
        val error = shouldThrow<IllegalArgumentException> {
            DependencySourcesFacade().read(
                mapOf(
                    "gav" to "g:n:1",
                    "group" to "g",
                    "path" to "A.kt",
                ),
                StubAccess(project),
            )
        }
        error.message shouldContain "either gav or group/name/version"
    }


    @Test
    fun `read requires gav or group name version`() {
        val project = File(tempDir, "proj-read-coords").apply { mkdirs() }
        val error = shouldThrow<IllegalArgumentException> {
            DependencySourcesFacade().read(
                mapOf("path" to "A.kt"),
                StubAccess(project),
            )
        }
        error.message shouldContain "gav or group+name+version"
    }

    @Test
    fun `read with sourcePaths-style tree requires sourceRoot when jar missing`() {
        val tree = File(tempDir, "local-src").apply { mkdirs() }
        File(tree, "Lib.kt").writeText("class Lib")
        val project = File(tempDir, "proj-read-missing-jar").apply { mkdirs() }
        val access = StubAccess(project, connectedGradleUserHome = File(tempDir, "no-cache").apply { mkdirs() })
        val error = shouldThrow<IllegalArgumentException> {
            DependencySourcesFacade().read(
                mapOf(
                    "gav" to "local:tree:0",
                    "path" to "Lib.kt",
                ),
                access,
            )
        }
        error.message shouldContain "sourceRoot"
    }


    @Test
    fun `read resolves sourceRoot from indexed sourcePaths`() {
        val sources = File(tempDir, "src-paths-read").apply { mkdirs() }
        File(sources, "Lib.kt").writeText(
            """
            class Lib {
                fun target() {}
            }
            """.trimIndent(),
        )
        val project = File(tempDir, "proj-src-read").apply { mkdirs() }
        val access = StubAccess(project)
        val facade = DependencySourcesFacade()
        facade.index(
            mapOf(
                "sourcePaths" to listOf(
                    mapOf(
                        "path" to sources.absolutePath,
                        "group" to "local",
                        "name" to "lib",
                        "version" to "1",
                    ),
                ),
                "tokenMode" to "idents",
            ),
            access,
        )
        val search = facade.search(mapOf("query" to "target", "tokenMode" to "idents"), access)
        @Suppress("UNCHECKED_CAST")
        val hits = search["hits"] as List<Map<String, Any?>>
        hits.shouldNotBeEmpty()
        hits[0]["sourceRoot"] shouldBe sources.absolutePath

        val read = facade.read(
            mapOf(
                "gav" to "local:lib:1",
                "path" to "Lib.kt",
                "line" to 2,
                "contextLines" to 1,
            ),
            access,
        )
        (read["snippet"] as String) shouldContain "fun target"
        read["sourceRoot"] shouldBe sources.absolutePath
    }

    @Test
    fun `idea keep-set walks the model after the project lock is released`() {
        val sources = File(tempDir, "idea-src").apply { mkdirs() }
        File(sources, "Lib.kt").writeText("class Lib\n")
        val project = File(tempDir, "proj-idea").apply { mkdirs() }
        val lockHeld = AtomicBoolean(false)
        val modulesReadUnderLock = AtomicBoolean(true)

        val moduleVersion = toolingProxy(GradleModuleVersion::class.java) { name ->
            mapOf("getGroup" to "g", "getName" to "n", "getVersion" to "1")[name]
        }
        val dependency = toolingProxy(IdeaSingleEntryLibraryDependency::class.java) { name ->
            when (name) {
                "getSource" -> sources
                "getGradleModuleVersion" -> moduleVersion
                else -> null
            }
        }
        val dependencies = toolingProxy(DomainObjectSet::class.java) { name ->
            if (name == "iterator") listOf<IdeaDependency>(dependency).iterator() else null
        }
        val gradleProject = toolingProxy(GradleProject::class.java) { name ->
            if (name == "getPath") ":app" else null
        }
        val module = toolingProxy(IdeaModule::class.java) { name ->
            when (name) {
                "getGradleProject" -> gradleProject
                "getDependencies" -> dependencies
                else -> null
            }
        }
        val modules = toolingProxy(DomainObjectSet::class.java) { name ->
            if (name == "iterator") listOf(module).iterator() else null
        }
        val ideaProject = toolingProxy(IdeaProject::class.java) { name ->
            if (name == "getModules") {
                modulesReadUnderLock.set(lockHeld.get())
                modules
            } else {
                null
            }
        }
        val connection = toolingProxy(ProjectConnection::class.java) { name ->
            if (name == "getModel") ideaProject else null
        }
        val access = object : DependencySourcesGradleAccess {
            override fun resolveProjectDirectory(args: Map<String, Any>): File = project

            override fun <T> withConnection(projectDirectory: File, block: (ProjectConnection) -> T): T =
                block(connection)

            override fun <T> withNoActiveBuild(projectDirectory: File, block: () -> T): T {
                lockHeld.set(true)
                try {
                    return block()
                } finally {
                    lockHeld.set(false)
                }
            }
        }

        val indexed = DependencySourcesFacade().index(
            mapOf("projectPath" to ":app"),
            access,
        )

        modulesReadUnderLock.get() shouldBe false
        indexed["keepSetMode"] shouldBe "idea::app"
        indexed["memberCount"] shouldBe 1
    }

    @Suppress("UNCHECKED_CAST")
    private fun <T> toolingProxy(iface: Class<T>, handler: (methodName: String) -> Any?): T =
        Proxy.newProxyInstance(
            iface.classLoader,
            arrayOf(iface),
            InvocationHandler { _, method, _ -> handler(method.name) },
        ) as T

    private fun multilineDemoSource(): String =
        """
        package demo
        class Readable {
            fun hit() {}
            fun other() {}
        }
        """.trimIndent()

    @Test
    fun `read with explicit sourceRoot inside the project boundary succeeds`() {
        val project = File(tempDir, "proj-read-root-ok").apply { mkdirs() }
        val tree = File(project, "read-tree").apply { mkdirs() }
        File(tree, "Demo.java").writeText("class Demo {}")
        val access = StubAccess(project, connectedGradleUserHome = null)
        val facade = DependencySourcesFacade()

        val result = facade.read(
            mapOf(
                "gav" to "local:demo:0",
                "path" to "Demo.java",
                "sourceRoot" to tree.absolutePath,
            ),
            access,
        )

        result["snippet"] shouldBe "class Demo {}"
        result["truncated"] shouldBe false
    }

    @Test
    fun `read rejects explicit sourceRoot outside the project boundary`() {
        val outside = File(tempDir, "outside-read-root").apply { mkdirs() }
        File(outside, "Secret.kt").writeText("class Secret\n")
        val project = File(tempDir, "proj-read-root-denied").apply { mkdirs() }
        val access = StubAccess(project, connectedGradleUserHome = null)

        val error = shouldThrow<IllegalArgumentException> {
            DependencySourcesFacade().read(
                mapOf(
                    "gav" to "local:secret:0",
                    "path" to "Secret.kt",
                    "sourceRoot" to outside.absolutePath,
                ),
                access,
            )
        }
        error.message shouldContain "outside the allowed source boundary"
    }

    @Test
    fun `index rejects sourcePaths outside the project boundary`() {
        val outside = File(tempDir, "outside-src").apply { mkdirs() }
        File(outside, "A.kt").writeText("class A\n")
        val project = File(tempDir, "proj-src-denied").apply { mkdirs() }
        val access = StubAccess(project, connectedGradleUserHome = null)

        val error = shouldThrow<IllegalArgumentException> {
            DependencySourcesFacade().index(
                mapOf("sourcePaths" to listOf(mapOf("path" to outside.absolutePath))),
                access,
            )
        }
        error.message shouldContain "outside the allowed source boundary"
    }

    @Test
    fun `indexDir override is rejected on index search and read`() {
        val project = File(tempDir, "proj-indexdir").apply { mkdirs() }
        val access = StubAccess(project)
        val facade = DependencySourcesFacade()

        shouldThrow<IllegalArgumentException> {
            facade.index(mapOf("indexDir" to tempDir.absolutePath), access)
        }.message shouldContain "indexDir is not supported"
        shouldThrow<IllegalArgumentException> {
            facade.search(mapOf("query" to "Foo", "indexDir" to tempDir.absolutePath), access)
        }.message shouldContain "indexDir is not supported"
        shouldThrow<IllegalArgumentException> {
            facade.read(
                mapOf(
                    "gav" to "g:n:1",
                    "path" to "A.kt",
                    "indexDir" to tempDir.absolutePath,
                ),
                access,
            )
        }.message shouldContain "indexDir is not supported"
    }

    @Test
    fun `read fails closed when indexed roots are ambiguous for path`() {
        val a = File(tempDir, "ambig-a").apply { mkdirs() }
        val b = File(tempDir, "ambig-b").apply { mkdirs() }
        File(a, "Shared.kt").writeText("class SharedA\n")
        File(b, "Shared.kt").writeText("class SharedB\n")
        val project = File(tempDir, "proj-ambig").apply { mkdirs() }
        val access = StubAccess(project)
        val facade = DependencySourcesFacade()
        facade.index(
            mapOf(
                "sourcePaths" to listOf(
                    mapOf("path" to a.absolutePath, "group" to "g", "name" to "n", "version" to "1"),
                    mapOf("path" to b.absolutePath, "group" to "g", "name" to "n", "version" to "1"),
                ),
            ),
            access,
        )
        shouldThrow<IllegalArgumentException> {
            facade.read(
                mapOf(
                    "gav" to "g:n:1",
                    "path" to "Shared.kt",
                ),
                access,
            )
        }.message shouldContain "sourceRoot"
    }

    @Test
    fun `background index returns indexId and status poll reaches succeeded`() {
        val sources = File(tempDir, "src-bg").apply { mkdirs() }
        File(sources, "Bg.kt").writeText("class BgToken\n")
        val project = File(tempDir, "proj-bg").apply { mkdirs() }
        val access = StubAccess(project)
        val facade = DependencySourcesFacade()

        val started =
            facade.index(
                mapOf(
                    "sourcePaths" to listOf(mapOf("path" to sources.absolutePath)),
                    "tokenMode" to "idents",
                    "background" to true,
                ),
                access,
            )
        started["background"] shouldBe true
        listOf("queued", "running").shouldContain(started["status"])
        val indexId = started["indexId"] as String

        var status: Map<String, Any?> = emptyMap()
        val deadline = System.currentTimeMillis() + 10_000
        while (System.currentTimeMillis() < deadline) {
            status = facade.indexStatus(mapOf("indexId" to indexId), access)
            if (status["status"] == "succeeded" || status["status"] == "failed") {
                break
            }
            Thread.sleep(20)
        }
        status["status"] shouldBe "succeeded"
        status["docCount"] shouldBe 1
        status["tokenMode"] shouldBe "idents"
    }

    @Test
    fun `foreground index detaches when detach timeout elapses`() {
        val project = File(tempDir, "proj-detach").apply { mkdirs() }
        val jobs = DependencySourcesIndexJobs(foregroundDetachTimeoutMs = 30)
        val job =
            jobs.start(
                projectDirectory = project,
                tokenMode = "idents",
                projectPath = null,
            ) {
                Thread.sleep(150)
                mapOf("docCount" to 1, "memberCount" to 1)
            }
        val detached = jobs.awaitOrDetach(job)
        detached["detached"] shouldBe true
        val indexId = detached["indexId"] as String

        var status: Map<String, Any?> = emptyMap()
        val deadline = System.currentTimeMillis() + 10_000
        while (System.currentTimeMillis() < deadline) {
            status = jobs.statusResponse(indexId)
            if (status["status"] == "succeeded" || status["status"] == "failed") {
                break
            }
            Thread.sleep(20)
        }
        status["status"] shouldBe "succeeded"
        status["docCount"] shouldBe 1
    }

    @Test
    fun `terminalResponse wraps non-Exception failures so tool error mapping applies`() {
        val project = File(tempDir, "proj-error").apply { mkdirs() }
        val jobs = DependencySourcesIndexJobs()
        val job =
            jobs.start(
                projectDirectory = project,
                tokenMode = "idents",
                projectPath = null,
            ) {
                throw AssertionError("simulated error")
            }
        job.await(10_000) shouldBe true

        val error = shouldThrow<IllegalStateException> { job.terminalResponse() }
        error.message shouldContain "simulated error"
        error.cause.shouldBeInstanceOf<AssertionError>()
    }

    @Test
    fun `foreground index detaches immediately when detach timeout is non-positive`() {
        val project = File(tempDir, "proj-zero-detach").apply { mkdirs() }
        val jobs = DependencySourcesIndexJobs(foregroundDetachTimeoutMs = 0)
        val job =
            jobs.start(
                projectDirectory = project,
                tokenMode = "idents",
                projectPath = null,
            ) {
                Thread.sleep(200)
                mapOf("docCount" to 1, "memberCount" to 1)
            }
        val detached = jobs.awaitOrDetach(job)
        detached["detached"] shouldBe true
    }

    @Test
    fun `projectPath with sourcePaths is rejected`() {
        val sources = File(tempDir, "src-path").apply { mkdirs() }
        File(sources, "A.kt").writeText("class A\n")
        val project = File(tempDir, "proj-path").apply { mkdirs() }
        val access = StubAccess(project)
        val error =
            shouldThrow<IllegalArgumentException> {
                DependencySourcesFacade().index(
                    mapOf(
                        "projectPath" to ":worker",
                        "sourcePaths" to listOf(mapOf("path" to sources.absolutePath)),
                    ),
                    access,
                )
            }
        error.message shouldContain "projectPath applies only to the Idea keep-set"
    }

    @Test
    fun `malformed projectPath fails synchronously on background index`() {
        val project = File(tempDir, "proj-bad-path").apply { mkdirs() }
        val access = StubAccess(project)
        val error =
            shouldThrow<IllegalArgumentException> {
                DependencySourcesFacade().index(
                    mapOf(
                        "projectPath" to "::app",
                        "background" to true,
                    ),
                    access,
                )
            }
        error.message shouldContain "Invalid project path"
    }

    @Test
    fun `terminal job does not block a new index before worker cleanup`() {
        val project = File(tempDir, "proj-terminal-cleanup").apply { mkdirs() }
        val jobs = DependencySourcesIndexJobs(foregroundDetachTimeoutMs = 5_000)
        val terminalVisible = CountDownLatch(1)
        val releaseWorker = CountDownLatch(1)
        jobs.start(
            projectDirectory = project,
            tokenMode = "idents",
            projectPath = null,
        ) { job ->
            job.markSucceeded(mapOf("docCount" to 1))
            terminalVisible.countDown()
            releaseWorker.await()
            mapOf("docCount" to 1)
        }
        terminalVisible.await(10, TimeUnit.SECONDS) shouldBe true

        val second =
            try {
                jobs.start(
                    projectDirectory = project,
                    tokenMode = "idents",
                    projectPath = null,
                ) {
                    mapOf("docCount" to 2)
                }
            } finally {
                releaseWorker.countDown()
            }
        second.await(10_000) shouldBe true
        jobs.shutdown()
    }

    @Test
    fun `second index start for same project is rejected while first is running`() {
        val project = File(tempDir, "proj-busy").apply { mkdirs() }
        val jobs = DependencySourcesIndexJobs(foregroundDetachTimeoutMs = 5_000)
        val first =
            jobs.start(
                projectDirectory = project,
                tokenMode = "idents",
                projectPath = null,
            ) {
                Thread.sleep(300)
                mapOf("docCount" to 1)
            }
        val error =
            shouldThrow<DependencySourcesIndexingConflictException> {
                jobs.start(
                    projectDirectory = project,
                    tokenMode = "idents",
                    projectPath = null,
                ) {
                    mapOf("docCount" to 2)
                }
            }
        error.message shouldContain "already running"
        error.message shouldContain first.indexId

        val deadline = System.currentTimeMillis() + 10_000
        while (System.currentTimeMillis() < deadline) {
            val status = jobs.statusResponse(first.indexId)
            if (status["status"] == "succeeded" || status["status"] == "failed") {
                break
            }
            Thread.sleep(20)
        }
        jobs.statusResponse(first.indexId)["status"] shouldBe "succeeded"
    }

    @Test
    fun `conflict reports the active job status rather than unknown`() {
        val project = File(tempDir, "proj-conflict-status").apply { mkdirs() }
        val jobs = DependencySourcesIndexJobs(foregroundDetachTimeoutMs = 5_000)
        val release = CountDownLatch(1)
        val first =
            jobs.start(
                projectDirectory = project,
                tokenMode = "idents",
                projectPath = null,
            ) {
                release.await()
                mapOf("docCount" to 1)
            }
        try {
            val deadline = System.currentTimeMillis() + 10_000
            while (first.status() != "running" && System.currentTimeMillis() < deadline) {
                Thread.sleep(10)
            }
            first.status() shouldBe "running"

            val error =
                shouldThrow<DependencySourcesIndexingConflictException> {
                    jobs.start(
                        projectDirectory = project,
                        tokenMode = "idents",
                        projectPath = null,
                    ) {
                        mapOf("docCount" to 2)
                    }
                }
            error.message shouldContain first.indexId
            error.message shouldContain "status=running"
        } finally {
            release.countDown()
        }
        first.await(10_000) shouldBe true
    }

    @Test
    fun `terminal status is never observed without finishedAtMs`() {
        val project = File(tempDir, "proj-order").apply { mkdirs() }
        repeat(500) { iteration ->
            val job = IndexJob("idx-order-$iteration", project, "idents", null)
            val sawTerminalWithoutFinishedAt = AtomicBoolean(false)
            val reader =
                Thread {
                    while (!job.isTerminal() && !Thread.currentThread().isInterrupted) {
                        // spin until the job reaches a terminal state
                    }
                    if (job.isTerminal()) {
                        sawTerminalWithoutFinishedAt.set(job.finishedAtMs.get() == null)
                    }
                }
            reader.start()
            job.markSucceeded(mapOf("docCount" to 1))
            reader.join(5_000)
            sawTerminalWithoutFinishedAt.get() shouldBe false
        }
    }

    @Test
    fun `prune retains the most recently finished job when retention overflows`() {
        val jobs = DependencySourcesIndexJobs(maxQueuedJobs = 128)
        val started =
            (1..65).map { i ->
                jobs.start(
                    projectDirectory = File(tempDir, "proj-prune-$i").apply { mkdirs() },
                    tokenMode = "idents",
                    projectPath = null,
                ) {
                    mapOf("docCount" to 1)
                }
            }
        started.forEach { it.await(10_000) shouldBe true }

        // pruneFinished runs in each worker's finally after completion.countDown(),
        // so wait until the overflow has actually been evicted.
        val deadline = System.currentTimeMillis() + 10_000
        var retained = started.count { jobs.get(it.indexId) != null }
        while (retained > 64 && System.currentTimeMillis() < deadline) {
            Thread.sleep(20)
            retained = started.count { jobs.get(it.indexId) != null }
        }

        val newest = started.maxBy { it.finishedAtMs.get() ?: Long.MIN_VALUE }
        jobs.statusResponse(newest.indexId)["status"] shouldBe "succeeded"
        (retained <= 64) shouldBe true
    }

    @Test
    fun `index jobs reject new work after shutdown`() {
        val jobs = DependencySourcesIndexJobs()
        jobs.shutdown()

        val error =
            shouldThrow<IllegalStateException> {
                jobs.start(
                    projectDirectory = File(tempDir, "proj-closed").apply { mkdirs() },
                    tokenMode = "idents",
                    projectPath = null,
                ) {
                    mapOf("docCount" to 1)
                }
            }
        error.message shouldContain "Unable to schedule dependency-sources indexing"
    }

    @Test
    fun `close stops accepting new index jobs and is idempotent`() {
        val sources = File(tempDir, "src-close").apply { mkdirs() }
        File(sources, "Demo.kt").writeText("class Bar\n")
        val project = File(tempDir, "project-close").apply { mkdirs() }
        val facade = DependencySourcesFacade()

        facade.close()
        facade.close()

        val error =
            shouldThrow<IllegalStateException> {
                facade.index(
                    mapOf(
                        "sourcePaths" to listOf(mapOf("path" to sources.absolutePath)),
                        "tokenMode" to "all",
                        "background" to true,
                    ),
                    StubAccess(project),
                )
            }
        error.message shouldContain "Unable to schedule dependency-sources indexing"
    }

    @Test
    fun `indexStatus hides jobs whose project is not visible to the caller`() {
        val project = File(tempDir, "proj-scoped").apply { mkdirs() }
        val jobs = DependencySourcesIndexJobs()
        val job = jobs.start(
            projectDirectory = project,
            tokenMode = "idents",
            projectPath = null,
        ) {
            mapOf("docCount" to 1, "memberCount" to 1)
        }
        val facade = DependencySourcesFacade(indexJobs = jobs)
        val denyingAccess = object : DependencySourcesGradleAccess {
            override fun resolveProjectDirectory(args: Map<String, Any>): File = project
            override fun <T> withConnection(projectDirectory: File, block: (ProjectConnection) -> T): T =
                error("unused")
            override fun <T> withNoActiveBuild(projectDirectory: File, block: () -> T): T = block()
            override fun requireIndexVisible(projectDirectory: File) {
                throw IllegalStateException("not visible")
            }
        }

        val error = shouldThrow<IllegalArgumentException> {
            facade.indexStatus(mapOf("indexId" to job.indexId), denyingAccess)
        }
        error.message shouldBe "Index job not found: ${job.indexId}"
    }

    @Test
    fun `indexStatus keeps own jobs visible even when the project leaves the caller scope`() {
        val project = File(tempDir, "proj-owned").apply { mkdirs() }
        val jobs = DependencySourcesIndexJobs()
        val facade = DependencySourcesFacade(indexJobs = jobs)
        val owner = Object()
        val ownerAccess = object : DependencySourcesGradleAccess {
            override fun resolveProjectDirectory(args: Map<String, Any>): File = project
            override fun <T> withConnection(projectDirectory: File, block: (ProjectConnection) -> T): T =
                error("unused")
            override fun <T> withNoActiveBuild(projectDirectory: File, block: () -> T): T = block()
            override fun indexJobOwner(): Any = owner
            override fun requireIndexVisible(projectDirectory: File) {
                throw IllegalStateException("not visible")
            }
        }
        val job = jobs.start(
            projectDirectory = project,
            tokenMode = "idents",
            projectPath = null,
            ownerKey = owner,
        ) {
            mapOf("docCount" to 1, "memberCount" to 1)
        }

        val status = facade.indexStatus(mapOf("indexId" to job.indexId), ownerAccess)
        status["indexId"] shouldBe job.indexId
    }

    private fun placeSourcesJar(
        gradleUserHome: File,
        group: String,
        name: String,
        version: String,
        sourceBody: String? = null,
    ): File {
        val moduleDir = File(
            gradleUserHome,
            "caches/modules-2/files-2.1/$group/$name/$version/hash",
        )
        moduleDir.mkdirs()
        val jar = File(moduleDir, "$name-$version-sources.jar")
        val simpleName = name.split('-').joinToString("") { part ->
            part.replaceFirstChar { it.uppercase() }
        }
        val body = sourceBody ?: "class $simpleName\n"
        java.util.zip.ZipOutputStream(jar.outputStream()).use { zip ->
            zip.putNextEntry(java.util.zip.ZipEntry("$simpleName.kt"))
            zip.write(body.toByteArray())
            zip.closeEntry()
        }
        return jar
    }
}

private class StubAccess(
    private val projectDirectory: File,
    // Defaults to the project parent so sibling fixture dirs (sources trees,
    // fake Gradle homes) stay inside the source boundary in tests.
    private val connectedGradleUserHome: File? = projectDirectory.parentFile,
) : DependencySourcesGradleAccess {
    override fun resolveProjectDirectory(args: Map<String, Any>): File = projectDirectory

    override fun gradleUserHome(projectDirectory: File): File? = connectedGradleUserHome

    override fun <T> withConnection(projectDirectory: File, block: (ProjectConnection) -> T): T =
        error("connection should not be required for explicit sourcePaths")

    override fun <T> withNoActiveBuild(projectDirectory: File, block: () -> T): T = block()
}
