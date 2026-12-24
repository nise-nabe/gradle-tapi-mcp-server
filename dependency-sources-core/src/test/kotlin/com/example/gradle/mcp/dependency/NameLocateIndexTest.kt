package com.example.gradle.mcp.dependency

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.LinkOption
import kotlin.random.Random

class GapEliasDeltaCodecTest {
    @Test
    fun `round-trips strictly increasing positions`() {
        val positions = intArrayOf(0, 1, 5, 20, 21, 100)
        val encoded = GapEliasDeltaCodec.encode(positions)
        GapEliasDeltaCodec.decode(encoded, positions.size).toList() shouldContainExactly positions.toList()
    }

    @Test
    fun `empty posting encodes to empty bytes`() {
        val encoded = GapEliasDeltaCodec.encode(intArrayOf())
        encoded shouldHaveSize 0
        GapEliasDeltaCodec.decode(encoded, 0) shouldHaveSize 0
    }

    @Test
    fun `decodeOccurrences respects limit`() {
        val occs =
            (0 until 200).map { i ->
                OccPos(docId = 0, line = i + 1, column = 0)
            }
        val encoded = GapEliasDeltaCodec.encodeOccurrences(occs)
        val limited = GapEliasDeltaCodec.decodeOccurrences(encoded, occs.size, limit = 5)
        val fullPrefix = GapEliasDeltaCodec.decodeOccurrences(encoded, occs.size, limit = null).take(5)
        limited shouldContainExactly fullPrefix
    }

    @Test
    fun `decodeOccurrences limit zero validates first docId range`() {
        val occs = listOf(OccPos(docId = 5, line = 1, column = 0))
        val encoded = GapEliasDeltaCodec.encodeOccurrences(occs)
        val error = shouldThrow<IllegalArgumentException> {
            GapEliasDeltaCodec.forEachOccurrence(
                bytes = encoded,
                count = occs.size,
                docCount = 1,
                limit = 0,
            ) { _, _, _ -> true }
        }
        error.message shouldContain "out of range"
    }

    @Test
    fun `decodeOccurrences limit zero returns empty for valid first entry`() {
        val occs = listOf(OccPos(docId = 0, line = 1, column = 0))
        val encoded = GapEliasDeltaCodec.encodeOccurrences(occs)
        GapEliasDeltaCodec.decodeOccurrences(encoded, occs.size, limit = 0) shouldContainExactly emptyList()
    }

    @Test
    fun `forEachOccurrence rejects negative limit`() {
        val occs = listOf(OccPos(docId = 0, line = 1, column = 0))
        val encoded = GapEliasDeltaCodec.encodeOccurrences(occs)
        val error = shouldThrow<IllegalArgumentException> {
            GapEliasDeltaCodec.forEachOccurrence(
                bytes = encoded,
                count = occs.size,
                docCount = 1,
                limit = -1,
            ) { _, _, _ -> true }
        }
        error.message shouldContain "non-negative"
    }

    @Test
    fun `round-trips occurrence payloads with same-doc and doc-change`() {
        val occs =
            listOf(
                OccPos(docId = 0, line = 1, column = 0),
                OccPos(docId = 0, line = 3, column = 5),
                OccPos(docId = 2, line = 0, column = 1),
                OccPos(docId = 2, line = 10, column = 0),
                OccPos(docId = 5, line = 7, column = 12),
            )
        val encoded = GapEliasDeltaCodec.encodeOccurrences(occs)
        GapEliasDeltaCodec.decodeOccurrences(encoded, occs.size) shouldContainExactly occs
    }

    @Test
    fun `round-trips same-line column gaps and duplicate columns`() {
        val occs =
            listOf(
                OccPos(docId = 0, line = 1, column = 0),
                OccPos(docId = 0, line = 1, column = 0),
                OccPos(docId = 0, line = 1, column = 7),
                OccPos(docId = 0, line = 2, column = 0),
                OccPos(docId = 1, line = 0, column = 3),
            )
        val encoded = GapEliasDeltaCodec.encodeOccurrences(occs)
        GapEliasDeltaCodec.decodeOccurrences(encoded, occs.size) shouldContainExactly occs
    }

    @Test
    fun `round-trips deterministic dense occurrence postings`() {
        val random = Random(42)
        val occs = ArrayList<OccPos>()
        var docId = 0
        var line = 0
        var column = 0
        repeat(2_000) { index ->
            if (index > 0 && random.nextInt(20) == 0) {
                docId += random.nextInt(1, 4)
                line = 0
                column = 0
            } else if (index > 0 && random.nextInt(3) == 0) {
                line += random.nextInt(1, 8)
                column = random.nextInt(0, 4)
            } else if (index > 0) {
                column += random.nextInt(0, 12)
            }
            occs.add(OccPos(docId = docId, line = line, column = column))
        }
        val encoded = GapEliasDeltaCodec.encodeOccurrences(occs)
        GapEliasDeltaCodec.decodeOccurrences(encoded, occs.size) shouldContainExactly occs
    }

    @Test
    fun `empty occurrence posting encodes to empty bytes`() {
        val encoded = GapEliasDeltaCodec.encodeOccurrences(emptyList())
        encoded shouldHaveSize 0
        GapEliasDeltaCodec.decodeOccurrences(encoded, 0) shouldHaveSize 0
    }

    @Test
    fun `rejects negative occurrence count`() {
        shouldThrow<IllegalArgumentException> {
            GapEliasDeltaCodec.decodeOccurrences(ByteArray(0), -1)
        }
    }

    @Test
    fun `rejects unsorted same-doc occurrences on encode`() {
        shouldThrow<IllegalArgumentException> {
            GapEliasDeltaCodec.encodeOccurrences(
                listOf(
                    OccPos(docId = 0, line = 5, column = 0),
                    OccPos(docId = 0, line = 3, column = 0),
                ),
            )
        }
    }

    @Test
    fun `round-trips first docId at Int MAX_VALUE`() {
        val occs = listOf(OccPos(docId = Int.MAX_VALUE, line = 0, column = 0))
        val encoded = GapEliasDeltaCodec.encodeOccurrences(occs)
        GapEliasDeltaCodec.decodeOccurrences(encoded, occs.size) shouldContainExactly occs
    }

    @Test
    fun `decode rejects malformed delta with unary length 63`() {
        // 63 zero bits then a 1 (bit 63): lenL = 63 makes (1L shl 63) overflow to Long.MIN_VALUE
        val bytes = ByteArray(16).also { it[7] = 0x01 }
        shouldThrow<IllegalArgumentException> {
            GapEliasDeltaCodec.decode(bytes, 1)
        }
    }

    @Test
    fun `decode rejects malformed delta with length field 64`() {
        // lenL = 6 with rest = 0 gives len = 64, whose l = 63 would overflow (1L shl 63)
        val bytes = ByteArray(10).also { it[0] = 0x02 }
        shouldThrow<IllegalArgumentException> {
            GapEliasDeltaCodec.decode(bytes, 1)
        }
    }

    @Test
    fun `decode rejects gap exceeding Int range`() {
        val bytes = eliasDeltaStream(Int.MAX_VALUE.toLong() + 1L)
        shouldThrow<IllegalArgumentException> {
            GapEliasDeltaCodec.decode(bytes, 1)
        }
    }

    @Test
    fun `decode rejects cumulative position overflow`() {
        // First gap lands at position Int.MAX_VALUE - 1; the next gap pushes past Int range.
        val bytes = eliasDeltaStream(Int.MAX_VALUE.toLong(), 2L)
        shouldThrow<IllegalArgumentException> {
            GapEliasDeltaCodec.decode(bytes, 2)
        }
    }

    private fun eliasDeltaStream(vararg gaps: Long): ByteArray {
        val bits = StringBuilder()
        fun append(value: Long, nbits: Int) {
            for (i in nbits - 1 downTo 0) {
                bits.append(if ((value ushr i) and 1L == 1L) '1' else '0')
            }
        }
        for (gap in gaps) {
            val l = 63 - java.lang.Long.numberOfLeadingZeros(gap)
            val len = l + 1L
            val lenL = 63 - java.lang.Long.numberOfLeadingZeros(len)
            repeat(lenL) { bits.append('0') }
            append(len, lenL + 1)
            if (l > 0) {
                append(gap and ((1L shl l) - 1), l)
            }
        }
        while (bits.length % 8 != 0) bits.append('0')
        return bits.chunked(8).map { Integer.parseInt(it, 2).toByte() }.toByteArray()
    }
}

class IdentifierLexerTest {
    @Test
    fun `idents skips comments and strings but all keeps them`() {
        val source =
            """
            // Foo in comment
            class Bar {
              val x = "Baz"
              fun Foo() {}
            }
            """.trimIndent()

        val idents = IdentifierLexer.tokenize(source, TokenMode.IDENTS).map { it.name }
        val all = IdentifierLexer.tokenize(source, TokenMode.ALL).map { it.name }

        idents.count { it == "Foo" } shouldBe 1
        all.count { it == "Foo" } shouldBe 2
        all.filter { it == "Baz" } shouldHaveSize 1
        idents.filter { it == "Baz" } shouldHaveSize 0
        idents.filter { it == "Bar" } shouldHaveSize 1
        all shouldContainExactly listOf("Foo", "in", "comment", "class", "Bar", "val", "x", "Baz", "fun", "Foo")
        idents shouldContainExactly listOf("class", "Bar", "val", "x", "fun", "Foo")
    }

    @Test
    fun `idents skips triple-quoted raw strings including inner quotes`() {
        val triple = "\"\"\""
        val source =
            "class Bar {\n" +
                "  val msg = ${triple}He said \"hi\" loudly${triple}\n" +
                "  fun Foo() {}\n" +
                "}\n"

        val idents = IdentifierLexer.tokenize(source, TokenMode.IDENTS).map { it.name }

        idents.filter { it == "hi" } shouldHaveSize 0
        idents.filter { it == "said" } shouldHaveSize 0
        idents shouldContainExactly listOf("class", "Bar", "val", "msg", "fun", "Foo")
    }

    @Test
    fun `idents keeps line numbers across multiline raw strings`() {
        val triple = "\"\"\""
        val source =
            "val a = ${triple}line one\n" +
                "line two\n" +
                "line three${triple}\n" +
                "val After = 1\n"

        val occurrences = IdentifierLexer.tokenize(source, TokenMode.IDENTS)

        occurrences.map { it.name } shouldContainExactly listOf("val", "a", "val", "After")
        occurrences.first { it.name == "After" }.line shouldBe 4
    }

    @Test
    fun `idents treats unterminated triple quote as consuming the rest`() {
        val triple = "\"\"\""
        val source =
            "val a = ${triple}never closed\n" +
                "val Missing = 1\n"

        val idents = IdentifierLexer.tokenize(source, TokenMode.IDENTS).map { it.name }

        idents shouldContainExactly listOf("val", "a")
    }

    @Test
    fun `idents does not treat triple quotes inside comments as strings`() {
        val triple = "\"\"\""
        val source =
            "// $triple not a string opener\n" +
                "val After = 1\n"

        val idents = IdentifierLexer.tokenize(source, TokenMode.IDENTS).map { it.name }

        idents shouldContainExactly listOf("val", "After")
    }

    @Test
    fun `idents treats quadruple quote as raw string containing one quote`() {
        // """"x""" lexes as a raw string whose content is `"x` — no identifiers inside
        val source =
            "val a = " + "\"".repeat(4) + "x" + "\"".repeat(3) + "\n" +
                "val After = 1\n"

        val idents = IdentifierLexer.tokenize(source, TokenMode.IDENTS).map { it.name }

        idents shouldContainExactly listOf("val", "a", "val", "After")
    }

    @Test
    fun `idents tracks nested block comment depth`() {
        val source =
            "/* outer /* inner */ Hidden */ val Visible = 1\n" +
                "val After = 2\n"

        val idents = IdentifierLexer.tokenize(source, TokenMode.IDENTS).map { it.name }

        idents shouldContainExactly listOf("val", "Visible", "val", "After")
    }

    @Test
    fun `idents treats unterminated nested block comment as consuming the rest`() {
        val source =
            "val Before = 1\n" +
                "/* outer /* inner */ still open\n" +
                "val Hidden = 2\n"

        val idents = IdentifierLexer.tokenize(source, TokenMode.IDENTS).map { it.name }

        idents shouldContainExactly listOf("val", "Before")
    }

    @Test
    fun `idents emits backtick identifier contents as a single name`() {
        val source = "fun `strange name`() {}\nval After = 1\n"

        val occurrences = IdentifierLexer.tokenize(source, TokenMode.IDENTS)

        occurrences.map { it.name } shouldContainExactly listOf("fun", "strange name", "val", "After")
        occurrences.first { it.name == "strange name" }.column shouldBe 6
    }

    @Test
    fun `idents skips a leading shebang line`() {
        val source = "#!/usr/bin/env kotlin\nval After = 1\n"

        val occurrences = IdentifierLexer.tokenize(source, TokenMode.IDENTS)

        occurrences.map { it.name } shouldContainExactly listOf("val", "After")
        occurrences.first { it.name == "After" }.line shouldBe 2
    }

    @Test
    fun `carriage return counts as a line break`() {
        val source = "val a = 1\rval b = 2\r\nval c = 3"

        IdentifierLexer.tokenize(source, TokenMode.IDENTS).let { occurrences ->
            occurrences.first { it.name == "b" }.line shouldBe 2
            occurrences.first { it.name == "c" }.line shouldBe 3
        }
        IdentifierLexer.tokenize(source, TokenMode.ALL).let { occurrences ->
            occurrences.first { it.name == "b" }.line shouldBe 2
            occurrences.first { it.name == "c" }.line shouldBe 3
        }
    }

    @Test
    fun `idents indexes simple and long string template expressions`() {
        val source = "val s = \"prefix \$foo suffix \${bar.baz()}\"\n"

        val idents = IdentifierLexer.tokenize(source, TokenMode.IDENTS).map { it.name }

        idents shouldContainExactly listOf("val", "s", "foo", "bar", "baz")
    }

    @Test
    fun `idents excludes escaped dollar templates in quoted strings`() {
        val source = "val s = \"\\\$foo\"\n"

        val idents = IdentifierLexer.tokenize(source, TokenMode.IDENTS).map { it.name }

        idents shouldContainExactly listOf("val", "s")
    }

    @Test
    fun `idents indexes nested template expressions but not nested string literal content`() {
        val source = "val s = \"\${foo(\"notCode\") + bar}\"\n"

        val idents = IdentifierLexer.tokenize(source, TokenMode.IDENTS).map { it.name }

        idents shouldContainExactly listOf("val", "s", "foo", "bar")
    }

    @Test
    fun `idents keeps scanning template expressions across nested braces`() {
        val source = "val s = \"\${listOf(1).map { it + foo }.sum()}\"\n"

        val idents = IdentifierLexer.tokenize(source, TokenMode.IDENTS).map { it.name }

        idents shouldContainExactly listOf("val", "s", "listOf", "map", "it", "foo", "sum")
    }

    @Test
    fun `idents indexes raw string templates with source positions`() {
        val triple = "\"\"\""
        val source =
            "val s = ${triple}line one\n" +
                "raw \$foo\n" +
                "long \${bar.baz()}\n" +
                "end${triple}\n" +
                "val After = 1\n"

        val occurrences = IdentifierLexer.tokenize(source, TokenMode.IDENTS)

        occurrences.map { it.name } shouldContainExactly listOf("val", "s", "foo", "bar", "baz", "val", "After")
        occurrences.first { it.name == "foo" }.line shouldBe 2
        occurrences.first { it.name == "bar" }.line shouldBe 3
        occurrences.first { it.name == "After" }.line shouldBe 5
    }



    @Test
    fun `idents indexes short templates using backtick escaped names`() {
        val source = "val `strange name` = 1\n" +
            "val s = \"" + '$' + "`strange name`\"\n"

        val idents = IdentifierLexer.tokenize(source, TokenMode.IDENTS).map { it.name }

        idents shouldContainExactly listOf("val", "strange name", "val", "s", "strange name")
    }


    @Test
    fun `idents recovers after malformed short backtick templates`() {
        val source = "val s = \"" + '$' + "`unclosed\"\n" +
            "val After = 1\n"

        val idents = IdentifierLexer.tokenize(source, TokenMode.IDENTS).map { it.name }

        idents shouldContainExactly listOf("val", "s", "val", "After")
    }

    @Test
    fun `java string literals do not enable template parsing`() {
        val source = "class Java {\n  String s = \"\${\";\n  void After() {}\n}\n"

        val idents = IdentifierLexer.tokenize(
            source,
            TokenMode.IDENTS,
            recognizeStringTemplates = false,
        ).map { it.name }

        idents shouldContainExactly listOf("class", "Java", "String", "s", "void", "After")
    }

    @Test
    fun `string template parsing is enabled only for kotlin source paths`() {
        IdentifierLexer.usesKotlinStringTemplates("Example.java") shouldBe false
        IdentifierLexer.usesKotlinStringTemplates("Example.kt") shouldBe true
        IdentifierLexer.usesKotlinStringTemplates("script.kts") shouldBe true
    }

    @Test
    fun `span tokens match string token positions`() {
        val triple = "\"\"\""
        val source =
            "// comment Token\n" +
                "class Bar {\n" +
                "  val msg = ${triple}hidden text${triple}\n" +
                "  fun `strange name`() {}\n" +
                "  val templated = \"\${foo.bar()} \$baz\"\n" +
                "}\n"
        for (mode in TokenMode.entries) {
            val strings = IdentifierLexer.tokenize(source, mode)
            val spans = mutableListOf<IdentifierOccurrence>()
            IdentifierLexer.tokenizeSpans(source, mode) { start, end, line, column ->
                spans.add(IdentifierOccurrence(source.substring(start, end), line, column))
            }
            spans shouldContainExactly strings
        }
    }
}

class NameDictionaryTest {
    @Test
    fun `span interning reuses existing names and whole strings`() {
        val dictionary = NameDictionary()
        val source = "xxAlpha yyBeta Alpha gamma"
        val alpha = source.indexOf("Alpha")
        val beta = source.indexOf("Beta")
        val gamma = source.indexOf("gamma")

        val alphaId = dictionary.internSpan(source, alpha, alpha + "Alpha".length)
        val betaId = dictionary.internSpan(source, beta, beta + "Beta".length)
        val repeatedAlphaId = dictionary.internSpan(source, source.lastIndexOf("Alpha"), source.lastIndexOf("Alpha") + 5)
        val gammaId = dictionary.internSpan(source, gamma, gamma + 5)

        repeatedAlphaId shouldBe alphaId
        dictionary.intern("Alpha") shouldBe alphaId
        dictionary.lookup("Beta") shouldBe betaId
        dictionary.lookup("gamma") shouldBe gammaId
        dictionary.names() shouldContainExactly listOf("Alpha", "Beta", "gamma")
    }

    @Test
    fun `hash collisions keep distinct names`() {
        val dictionary = NameDictionary()

        val aa = dictionary.intern("Aa")
        val bb = dictionary.intern("BB")

        (aa != bb) shouldBe true
        dictionary.lookup("Aa") shouldBe aa
        dictionary.lookup("BB") shouldBe bb
        dictionary.names() shouldContainExactly listOf("Aa", "BB")
    }

    @Test
    fun `collision clusters fall back while preserving ids spans and lookups`() {
        val dictionary = NameDictionary()
        val colliding = collidingNames(128)
        val expectedHash = javaHash(colliding.first())
        colliding.all { javaHash(it) == expectedHash } shouldBe true

        colliding.forEach(dictionary::intern)

        dictionary.usesFallbackIndex shouldBe true
        dictionary.size() shouldBe colliding.size
        dictionary.names() shouldContainExactly colliding
        colliding.forEachIndexed { index, name ->
            dictionary.lookup(name) shouldBe index
            dictionary.intern(name) shouldBe index
        }

        val source = "xxpostFallback yy postFallback"
        val firstStart = source.indexOf("postFallback")
        val repeatedStart = source.lastIndexOf("postFallback")
        val fallbackSpanId = dictionary.internSpan(source, firstStart, firstStart + "postFallback".length)
        val repeatedSpanId = dictionary.internSpan(source, repeatedStart, repeatedStart + "postFallback".length)

        repeatedSpanId shouldBe fallbackSpanId
        dictionary.lookup("postFallback") shouldBe fallbackSpanId
        dictionary.names() shouldContainExactly colliding + "postFallback"
    }

    @Test
    fun `repeated small collision clusters accumulate enough probe work to fall back`() {
        val dictionary = NameDictionary()
        val colliding = collidingNames(16)

        repeat(24) {
            colliding.forEach(dictionary::intern)
        }

        dictionary.usesFallbackIndex shouldBe true
        dictionary.size() shouldBe colliding.size
        colliding.forEachIndexed { index, name ->
            dictionary.lookup(name) shouldBe index
        }
    }

    @Test
    fun `resize preserves insertion order and lookups`() {
        val dictionary = NameDictionary()
        val expected = (0 until 2_000).map { "name$it" }

        expected.forEach(dictionary::intern)

        dictionary.size() shouldBe expected.size
        dictionary.usesFallbackIndex shouldBe false
        dictionary.names() shouldContainExactly expected
        expected.forEachIndexed { index, name ->
            dictionary.lookup(name) shouldBe index
        }
    }

    private fun collidingNames(count: Int): List<String> {
        var values = listOf("")
        while (values.size < count) {
            values = values.flatMap { prefix -> listOf(prefix + "Aa", prefix + "BB") }
        }
        return values.take(count)
    }

    private fun javaHash(value: String): Int {
        var hash = 0
        for (char in value) {
            hash = 31 * hash + char.code
        }
        return hash
    }
}


class NameLocateIndexTest {
    @TempDir
    lateinit var tempDir: File

    // mmap-backed loads lock postings.bin until closed (Windows tempDir teardown).
    private val openIndexes = mutableListOf<NameLocateIndex>()

    @AfterEach
    fun closeOpenIndexes() {
        openIndexes.forEach { it.close() }
        openIndexes.clear()
    }

    private fun NameLocateIndex?.trackForClose(): NameLocateIndex? =
        also { it?.let(openIndexes::add) }

    @Test
    fun `indexes source tree and persists with format version`() {
        val sources = File(tempDir, "sources").apply { mkdirs() }
        File(sources, "Demo.java").writeText(
            """
            // HttpClient helper
            public class Demo {
              void run(HttpClient client) {}
            }
            """.trimIndent(),
        )
        val members = listOf(KeepSetMember(gav = "demo:lib:1", sourceRoot = sources))
        val fingerprint = KeepSetFingerprint.compute(TokenMode.ALL, "explicit", members)
        val index = NameLocateIndex.build(members, TokenMode.ALL, fingerprint, "explicit")
        val indexDir = File(tempDir, "index")
        index.writeTo(indexDir)

        val hitsAll = index.locate("HttpClient")
        hitsAll.map { it.line }.sorted() shouldContainExactly listOf(1, 3)

        val loaded = NameLocateIndex.tryLoad(indexDir, fingerprint, TokenMode.ALL).trackForClose().shouldNotBeNull()
        loaded.stats(indexDir, cacheHit = true).formatVersion shouldBe IndexFormat.VERSION
        val loadedHits = loaded.locate("HttpClient")
        loadedHits.map { it.line }.sorted() shouldContainExactly listOf(1, 3)
        loadedHits.forEach { hit ->
            hit.gav shouldBe "demo:lib:1"
            hit.path shouldBe "Demo.java"
        }
        loadedHits.map { it.column }.all { it >= 0 } shouldBe true

        val idents = NameLocateIndex.build(
            members,
            TokenMode.IDENTS,
            KeepSetFingerprint.compute(TokenMode.IDENTS, "explicit", members),
            "explicit",
        )
        idents.locate("HttpClient").map { it.line } shouldContainExactly listOf(3)
    }

    @Test
    fun `v3 postings use offset table layout`() {
        val sources = File(tempDir, "v3-layout").apply { mkdirs() }
        File(sources, "Demo.java").writeText("class Demo { HttpClient c; }\n")
        val members = listOf(KeepSetMember(gav = "demo:lib:1", sourceRoot = sources))
        val fingerprint = KeepSetFingerprint.compute(TokenMode.IDENTS, "explicit", members)
        val index = NameLocateIndex.build(members, TokenMode.IDENTS, fingerprint, "explicit")
        val indexDir = File(tempDir, "idx-v3")
        index.writeTo(indexDir)

        val postingsFile = File(indexDir, NameLocateIndex.POSTINGS_NAME)
        val bytes = postingsFile.readBytes()
        val table = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        val nameCount = table.getInt(0)
        nameCount shouldBe index.stats(indexDir, cacheHit = false).nameCount
        var dataOffset = 0
        repeat(nameCount) { id ->
            val entryBase = 4 + id * PostingsTable.POSTING_ENTRY_SIZE
            table.getInt(entryBase) // count
            val offset = table.getInt(entryBase + 4)
            val len = table.getInt(entryBase + 8)
            offset shouldBe dataOffset
            dataOffset += len
        }
        postingsFile.length() shouldBe (4L + nameCount * PostingsTable.POSTING_ENTRY_SIZE + dataOffset)
    }

    @Test
    fun `mmap loaded index returns same hits as in-memory`() {
        val sources = File(tempDir, "mmap").apply { mkdirs() }
        File(sources, "A.kt").writeText("fun Foo() {}\nfun Foo() {}\n")
        val members = listOf(KeepSetMember(gav = "demo:lib:1", sourceRoot = sources))
        val fingerprint = KeepSetFingerprint.compute(TokenMode.IDENTS, "explicit", members)
        val built = NameLocateIndex.build(members, TokenMode.IDENTS, fingerprint, "explicit")
        val indexDir = File(tempDir, "idx-mmap")
        built.writeTo(indexDir)

        val loaded = NameLocateIndex.tryLoad(indexDir, fingerprint, TokenMode.IDENTS).trackForClose().shouldNotBeNull()
        built.locate("Foo", limit = null) shouldContainExactly loaded.locate("Foo", limit = null)
        loaded.locate("Foo", limit = 1) shouldHaveSize 1
    }

    @Test
    fun `locate limit zero returns empty without hits`() {
        val sources = File(tempDir, "limit-zero").apply { mkdirs() }
        File(sources, "Demo.java").writeText("class Demo { HttpClient c; }\n")
        val members = listOf(KeepSetMember(gav = "demo:lib:1", sourceRoot = sources))
        val index = NameLocateIndex.build(
            members,
            TokenMode.IDENTS,
            KeepSetFingerprint.compute(TokenMode.IDENTS, "explicit", members),
            "explicit",
        )
        index.locate("HttpClient", limit = 0) shouldContainExactly emptyList()
        index.locate("Missing", limit = 0) shouldContainExactly emptyList()
    }

    @Test
    fun `locate rejects negative limit`() {
        val sources = File(tempDir, "limit-neg").apply { mkdirs() }
        File(sources, "Demo.java").writeText("class Demo { HttpClient c; }\n")
        val members = listOf(KeepSetMember(gav = "demo:lib:1", sourceRoot = sources))
        val index = NameLocateIndex.build(
            members,
            TokenMode.IDENTS,
            KeepSetFingerprint.compute(TokenMode.IDENTS, "explicit", members),
            "explicit",
        )
        val error = shouldThrow<IllegalArgumentException> {
            index.locate("HttpClient", limit = -1)
        }
        error.message shouldContain "non-negative"
    }

    @Test
    fun `postingCount reports occurrences without locate decode`() {
        val sources = File(tempDir, "posting-count").apply { mkdirs() }
        File(sources, "A.kt").writeText("fun Foo() {}\nfun Foo() {}\n")
        val members = listOf(KeepSetMember(gav = "demo:lib:1", sourceRoot = sources))
        val index = NameLocateIndex.build(
            members,
            TokenMode.IDENTS,
            KeepSetFingerprint.compute(TokenMode.IDENTS, "explicit", members),
            "explicit",
        )
        index.postingCount("Foo") shouldBe 2
        index.postingCount("Missing") shouldBe 0
    }

    @Test
    fun `locate limit one returns first posting-order hit`() {
        val sources = File(tempDir, "limit-one").apply { mkdirs() }
        File(sources, "A.kt").writeText("fun Foo() {}\nfun Foo() {}\nfun Foo() {}\n")
        val members = listOf(KeepSetMember(gav = "demo:lib:1", sourceRoot = sources))
        val index = NameLocateIndex.build(
            members,
            TokenMode.IDENTS,
            KeepSetFingerprint.compute(TokenMode.IDENTS, "explicit", members),
            "explicit",
        )
        val hits = index.locate("Foo", limit = 1)
        hits shouldHaveSize 1
        hits.single().line shouldBe 1
    }

    @Test
    fun `searchMulti dedups and tags matched queries`() {
        val sources = File(tempDir, "multi").apply { mkdirs() }
        File(sources, "A.java").writeText("class A { HttpClient a; Foo b; }\n")
        val members = listOf(KeepSetMember(gav = "demo:lib:1", sourceRoot = sources))
        val index = NameLocateIndex.build(
            members,
            TokenMode.IDENTS,
            KeepSetFingerprint.compute(TokenMode.IDENTS, "explicit", members),
            "explicit",
        )
        val hits = index.searchMulti(
            queries = listOf("HttpClient", "Foo", "HttpClient"),
            limit = null,
            perQueryLimit = null,
        )
        hits shouldHaveSize 2
        val http = hits.single { it.matchedQueries.contains("HttpClient") }
        http.matchedQueries shouldContainExactly listOf("HttpClient")
    }

    @Test
    fun `searchMulti truncates after merge sort`() {
        val sources = File(tempDir, "multi-limit").apply { mkdirs() }
        File(sources, "B.java").writeText("class B { Zed z; Alpha a; }\n")
        val members = listOf(KeepSetMember(gav = "z:lib:1", sourceRoot = sources))
        val index = NameLocateIndex.build(
            members,
            TokenMode.IDENTS,
            KeepSetFingerprint.compute(TokenMode.IDENTS, "explicit", members),
            "explicit",
        )
        val hits = index.searchMulti(
            queries = listOf("Zed", "Alpha"),
            limit = 1,
            perQueryLimit = null,
        )
        hits shouldHaveSize 1
        hits.single().path shouldBe "B.java"
        hits.single().line shouldBe 1
        hits.single().matchedQueries shouldContainExactly listOf("Zed")
    }

    @Test
    fun `searchMulti per query limit caps each query before merge`() {
        val sources = File(tempDir, "per-query").apply { mkdirs() }
        File(sources, "C.kt").writeText("fun Foo() {}\nfun Foo() {}\nfun Bar() {}\n")
        val members = listOf(KeepSetMember(gav = "demo:lib:1", sourceRoot = sources))
        val index = NameLocateIndex.build(
            members,
            TokenMode.IDENTS,
            KeepSetFingerprint.compute(TokenMode.IDENTS, "explicit", members),
            "explicit",
        )
        val hits = index.searchMulti(
            queries = listOf("Foo", "Bar"),
            limit = null,
            perQueryLimit = 1,
        )
        hits shouldHaveSize 2
        hits.count { it.matchedQueries == listOf("Foo") } shouldBe 1
        hits.single { it.matchedQueries == listOf("Bar") }.line shouldBe 3
    }

    @Test
    fun `searchMulti rejects negative limit`() {
        val sources = File(tempDir, "multi-neg").apply { mkdirs() }
        File(sources, "A.kt").writeText("fun Foo() {}\n")
        val members = listOf(KeepSetMember(gav = "demo:lib:1", sourceRoot = sources))
        val index = NameLocateIndex.build(
            members,
            TokenMode.IDENTS,
            KeepSetFingerprint.compute(TokenMode.IDENTS, "explicit", members),
            "explicit",
        )
        val limitError = shouldThrow<IllegalArgumentException> {
            index.searchMulti(queries = listOf("Foo"), limit = -1, perQueryLimit = null)
        }
        limitError.message shouldContain "non-negative"

        val perQueryError = shouldThrow<IllegalArgumentException> {
            index.searchMulti(queries = listOf("Foo"), limit = null, perQueryLimit = -2)
        }
        perQueryError.message shouldContain "perQueryLimit"
    }

    @Test
    fun `rejects incompatible format version`() {
        val sources = File(tempDir, "src").apply { mkdirs() }
        File(sources, "A.kt").writeText("fun Foo() {}")
        val members = listOf(KeepSetMember(gav = "g:a:1", sourceRoot = sources))
        val fingerprint = KeepSetFingerprint.compute(TokenMode.ALL, "explicit", members)
        val index = NameLocateIndex.build(members, TokenMode.ALL, fingerprint, "explicit")
        val indexDir = File(tempDir, "idx")
        index.writeTo(indexDir)
        val manifest = File(indexDir, NameLocateIndex.MANIFEST_NAME)
        manifest.writeText(manifest.readText().replace("\"formatVersion\":${IndexFormat.VERSION}", "\"formatVersion\":99"))
        shouldThrow<UnsupportedIndexFormatException> {
            NameLocateIndex.tryLoad(indexDir, fingerprint, TokenMode.ALL)
        }.message shouldContain "unsupported index format version 99"
    }

    @Test
    fun `tryLoad rejects manifest without SHA-256 fingerprint`() {
        val sources = File(tempDir, "src-badfp").apply { mkdirs() }
        File(sources, "A.kt").writeText("fun Foo() {}")
        val members = listOf(KeepSetMember(gav = "g:a:1", sourceRoot = sources))
        val fingerprint = KeepSetFingerprint.compute(TokenMode.ALL, "explicit", members)
        val index = NameLocateIndex.build(members, TokenMode.ALL, fingerprint, "explicit")
        val indexDir = File(tempDir, "idx-badfp")
        index.writeTo(indexDir)
        val manifest = File(indexDir, NameLocateIndex.MANIFEST_NAME)
        manifest.writeText(
            manifest.readText().replace(
                "\"fingerprint\":\"$fingerprint\"",
                "\"fingerprint\":\"not-a-sha256\"",
            ),
        )
        NameLocateIndex.tryLoad(indexDir, null, TokenMode.ALL) shouldBe null
    }

    @Test
    fun `rejects v2 formatVersion`() {
        val sources = File(tempDir, "src-v2").apply { mkdirs() }
        File(sources, "A.kt").writeText("fun Foo() {}")
        val members = listOf(KeepSetMember(gav = "g:a:1", sourceRoot = sources))
        val fingerprint = KeepSetFingerprint.compute(TokenMode.ALL, "explicit", members)
        val index = NameLocateIndex.build(members, TokenMode.ALL, fingerprint, "explicit")
        val indexDir = File(tempDir, "idx-v2")
        index.writeTo(indexDir)
        val manifest = File(indexDir, NameLocateIndex.MANIFEST_NAME)
        manifest.writeText(manifest.readText().replace("\"formatVersion\":${IndexFormat.VERSION}", "\"formatVersion\":2"))
        shouldThrow<UnsupportedIndexFormatException> {
            NameLocateIndex.tryLoad(indexDir, fingerprint, TokenMode.ALL)
        }.message shouldContain "format v${IndexFormat.VERSION}"
    }

    @Test
    fun `rejects v1 formatVersion`() {
        val sources = File(tempDir, "src-v1").apply { mkdirs() }
        File(sources, "A.kt").writeText("fun Foo() {}")
        val members = listOf(KeepSetMember(gav = "g:a:1", sourceRoot = sources))
        val fingerprint = KeepSetFingerprint.compute(TokenMode.ALL, "explicit", members)
        val index = NameLocateIndex.build(members, TokenMode.ALL, fingerprint, "explicit")
        val indexDir = File(tempDir, "idx-v1")
        index.writeTo(indexDir)
        val manifest = File(indexDir, NameLocateIndex.MANIFEST_NAME)
        manifest.writeText(manifest.readText().replace("\"formatVersion\":${IndexFormat.VERSION}", "\"formatVersion\":1"))
        shouldThrow<UnsupportedIndexFormatException> {
            NameLocateIndex.tryLoad(indexDir, fingerprint, TokenMode.ALL)
        }
    }

    @Test
    fun `documents bin contains docs only`() {
        val sources = File(tempDir, "src-docs").apply { mkdirs() }
        File(sources, "Foo.java").writeText("class Foo {}")
        val members = listOf(KeepSetMember(gav = "g:a:1", sourceRoot = sources))
        val fingerprint = KeepSetFingerprint.compute(TokenMode.ALL, "explicit", members)
        val index = NameLocateIndex.build(members, TokenMode.ALL, fingerprint, "explicit")
        val indexDir = File(tempDir, "idx-docs")
        index.writeTo(indexDir)

        DataInputStream(File(indexDir, NameLocateIndex.DOCUMENTS_NAME).inputStream().buffered()).use { input ->
            input.readInt() shouldBe IndexFormat.MAGIC
            input.readInt() shouldBe IndexFormat.VERSION
            input.readInt() shouldBe 1
            val gavLen = input.readInt()
            val gav = ByteArray(gavLen).also { input.readFully(it) }.toString(Charsets.UTF_8)
            gav shouldBe "g:a:1"
            val pathLen = input.readInt()
            val path = ByteArray(pathLen).also { input.readFully(it) }.toString(Charsets.UTF_8)
            path shouldBe "Foo.java"
            input.read() shouldBe -1
        }
    }

    @Test
    fun `searchMulti limit zero probes without returning hits`() {
        val sources = File(tempDir, "multi-zero").apply { mkdirs() }
        File(sources, "A.kt").writeText("fun Foo() {}\nfun Foo() {}\n")
        val members = listOf(KeepSetMember(gav = "demo:lib:1", sourceRoot = sources))
        val index = NameLocateIndex.build(
            members,
            TokenMode.IDENTS,
            KeepSetFingerprint.compute(TokenMode.IDENTS, "explicit", members),
            "explicit",
        )
        index.searchMulti(queries = listOf("Foo"), limit = 0, perQueryLimit = null) shouldContainExactly emptyList()
    }

    @Test
    fun `locate limit zero rejects out-of-range docId`() {
        val sources = File(tempDir, "limit-zero-oob").apply { mkdirs() }
        File(sources, "A.kt").writeText("fun Foo() {}")
        val members = listOf(KeepSetMember(gav = "g:a:1", sourceRoot = sources))
        val fingerprint = KeepSetFingerprint.compute(TokenMode.ALL, "explicit", members)
        val index = NameLocateIndex.build(members, TokenMode.ALL, fingerprint, "explicit")
        val indexDir = File(tempDir, "idx-limit-zero-oob")
        index.writeTo(indexDir)

        val postings = readV3PostingEntries(File(indexDir, NameLocateIndex.POSTINGS_NAME))
        require(postings.isNotEmpty())
        val forgedBlob =
            GapEliasDeltaCodec.encodeOccurrences(listOf(OccPos(docId = 99, line = 1, column = 0)))
        val patchedAll = postings.map { (_, count) -> forgedBlob to count }
        writeV3Postings(File(indexDir, NameLocateIndex.POSTINGS_NAME), patchedAll)
        val reloaded = NameLocateIndex.tryLoad(indexDir, fingerprint, TokenMode.ALL).trackForClose().shouldNotBeNull()
        shouldThrow<IllegalArgumentException> {
            reloaded.locate("Foo", limit = 0)
        }
    }

    @Test
    fun `locate rejects out-of-range docId at search time`() {
        val sources = File(tempDir, "src-oob").apply { mkdirs() }
        File(sources, "A.kt").writeText("fun Foo() {}")
        val members = listOf(KeepSetMember(gav = "g:a:1", sourceRoot = sources))
        val fingerprint = KeepSetFingerprint.compute(TokenMode.ALL, "explicit", members)
        val index = NameLocateIndex.build(members, TokenMode.ALL, fingerprint, "explicit")
        val indexDir = File(tempDir, "idx-oob")
        index.writeTo(indexDir)

        val postings = readV3PostingEntries(File(indexDir, NameLocateIndex.POSTINGS_NAME))
        require(postings.isNotEmpty())
        val targetCount = postings.first().second
        require(targetCount >= 1) { "expected at least one occurrence to forge" }
        val forgedBlob =
            GapEliasDeltaCodec.encodeOccurrences(
                List(targetCount) { OccPos(docId = 99, line = it, column = 0) },
            )
        val patchedAll = postings.map { (_, count) -> forgedBlob to count }
        writeV3Postings(File(indexDir, NameLocateIndex.POSTINGS_NAME), patchedAll)
        val reloaded = NameLocateIndex.tryLoad(indexDir, fingerprint, TokenMode.ALL).trackForClose().shouldNotBeNull()
        shouldThrow<IllegalArgumentException> {
            reloaded.locate("Foo")
        }
    }

    @Test
    fun `rejects empty occCount with non-empty blob`() {
        val sources = File(tempDir, "src-empty-blob").apply { mkdirs() }
        File(sources, "A.kt").writeText("fun Foo() {}")
        val members = listOf(KeepSetMember(gav = "g:a:1", sourceRoot = sources))
        val fingerprint = KeepSetFingerprint.compute(TokenMode.ALL, "explicit", members)
        val index = NameLocateIndex.build(members, TokenMode.ALL, fingerprint, "explicit")
        val indexDir = File(tempDir, "idx-empty-blob")
        index.writeTo(indexDir)

        val postingsFile = File(indexDir, NameLocateIndex.POSTINGS_NAME)
        val bytes = postingsFile.readBytes().toMutableList()
        // First offset-table row starts at byte 4: force count=0 with non-zero len (little-endian).
        bytes[4] = 0
        bytes[5] = 0
        bytes[6] = 0
        bytes[7] = 0
        bytes[12] = 1
        postingsFile.writeBytes(bytes.toByteArray())
        NameLocateIndex.tryLoad(indexDir, fingerprint, TokenMode.ALL) shouldBe null
    }

    @Test
    fun `rejects positive occCount with empty blob`() {
        val sources = File(tempDir, "src-empty-blob-positive-count").apply { mkdirs() }
        File(sources, "A.kt").writeText("fun Foo() {}")
        val members = listOf(KeepSetMember(gav = "g:a:1", sourceRoot = sources))
        val fingerprint = KeepSetFingerprint.compute(TokenMode.ALL, "explicit", members)
        val index = NameLocateIndex.build(members, TokenMode.ALL, fingerprint, "explicit")
        val indexDir = File(tempDir, "idx-empty-blob-positive-count")
        index.writeTo(indexDir)

        val postingsFile = File(indexDir, NameLocateIndex.POSTINGS_NAME)
        val bytes = postingsFile.readBytes().toMutableList()
        // First offset-table row: keep count=1, force len=0 (little-endian).
        bytes[4] = 1
        bytes[5] = 0
        bytes[6] = 0
        bytes[7] = 0
        bytes[12] = 0
        bytes[13] = 0
        bytes[14] = 0
        bytes[15] = 0
        postingsFile.writeBytes(bytes.toByteArray())
        NameLocateIndex.tryLoad(indexDir, fingerprint, TokenMode.ALL) shouldBe null
    }

    @Test
    fun `rejects implausible occurrence count for blob length`() {
        val sources = File(tempDir, "src-huge-count-small-blob").apply { mkdirs() }
        File(sources, "A.kt").writeText("fun Foo() {}")
        val members = listOf(KeepSetMember(gav = "g:a:1", sourceRoot = sources))
        val fingerprint = KeepSetFingerprint.compute(TokenMode.ALL, "explicit", members)
        val index = NameLocateIndex.build(members, TokenMode.ALL, fingerprint, "explicit")
        val indexDir = File(tempDir, "idx-huge-count-small-blob")
        index.writeTo(indexDir)

        val postingsFile = File(indexDir, NameLocateIndex.POSTINGS_NAME)
        val bytes = postingsFile.readBytes().toMutableList()
        // count=100 with len=1 exceeds len*8 (little-endian).
        bytes[4] = 100.toByte()
        bytes[5] = 0
        bytes[6] = 0
        bytes[7] = 0
        bytes[12] = 1
        bytes[13] = 0
        bytes[14] = 0
        bytes[15] = 0
        postingsFile.writeBytes(bytes.toByteArray())
        NameLocateIndex.tryLoad(indexDir, fingerprint, TokenMode.ALL) shouldBe null
    }

    @Test
    fun `rejects absurd posting entry count`() {
        val sources = File(tempDir, "src-huge-count").apply { mkdirs() }
        File(sources, "A.kt").writeText("fun Foo() {}")
        val members = listOf(KeepSetMember(gav = "g:a:1", sourceRoot = sources))
        val fingerprint = KeepSetFingerprint.compute(TokenMode.ALL, "explicit", members)
        val index = NameLocateIndex.build(members, TokenMode.ALL, fingerprint, "explicit")
        val indexDir = File(tempDir, "idx-huge-count")
        index.writeTo(indexDir)

        val postingsFile = File(indexDir, NameLocateIndex.POSTINGS_NAME)
        val bytes = postingsFile.readBytes()
        // Overwrite name_count (first u32, little-endian) with Int.MAX_VALUE.
        require(bytes.size >= 4)
        bytes[0] = 0xFF.toByte()
        bytes[1] = 0xFF.toByte()
        bytes[2] = 0xFF.toByte()
        bytes[3] = 0x7F.toByte()
        postingsFile.writeBytes(bytes)
        NameLocateIndex.tryLoad(indexDir, fingerprint, TokenMode.ALL) shouldBe null
    }

    @Test
    fun `rejects oversized string length in dictionary`() {
        val sources = File(tempDir, "src-huge-strlen").apply { mkdirs() }
        File(sources, "A.kt").writeText("fun Foo() {}")
        val members = listOf(KeepSetMember(gav = "g:a:1", sourceRoot = sources))
        val fingerprint = KeepSetFingerprint.compute(TokenMode.ALL, "explicit", members)
        val index = NameLocateIndex.build(members, TokenMode.ALL, fingerprint, "explicit")
        val indexDir = File(tempDir, "idx-huge-strlen")
        index.writeTo(indexDir)

        val dictionaryFile = File(indexDir, NameLocateIndex.DICTIONARY_NAME)
        val bytes = dictionaryFile.readBytes()
        // First string length is a big-endian u32 after magic+version+count: claim Int.MAX_VALUE.
        bytes[12] = 0x7F.toByte()
        bytes[13] = 0xFF.toByte()
        bytes[14] = 0xFF.toByte()
        bytes[15] = 0xFF.toByte()
        dictionaryFile.writeBytes(bytes)
        NameLocateIndex.tryLoad(indexDir, fingerprint, TokenMode.ALL) shouldBe null
    }

    @Test
    fun `rejects oversized string length in documents`() {
        val sources = File(tempDir, "src-huge-docstrlen").apply { mkdirs() }
        File(sources, "A.kt").writeText("fun Foo() {}")
        val members = listOf(KeepSetMember(gav = "g:a:1", sourceRoot = sources))
        val fingerprint = KeepSetFingerprint.compute(TokenMode.ALL, "explicit", members)
        val index = NameLocateIndex.build(members, TokenMode.ALL, fingerprint, "explicit")
        val indexDir = File(tempDir, "idx-huge-docstrlen")
        index.writeTo(indexDir)

        val documentsFile = File(indexDir, NameLocateIndex.DOCUMENTS_NAME)
        val bytes = documentsFile.readBytes()
        // First gav length is a big-endian u32 after magic+version+docCount: claim Int.MAX_VALUE.
        bytes[12] = 0x7F.toByte()
        bytes[13] = 0xFF.toByte()
        bytes[14] = 0xFF.toByte()
        bytes[15] = 0xFF.toByte()
        documentsFile.writeBytes(bytes)
        NameLocateIndex.tryLoad(indexDir, fingerprint, TokenMode.ALL) shouldBe null
    }

    @Test
    fun `rejects oversized name count in dictionary`() {
        val sources = File(tempDir, "src-huge-namecount").apply { mkdirs() }
        File(sources, "A.kt").writeText("fun Foo() {}")
        val members = listOf(KeepSetMember(gav = "g:a:1", sourceRoot = sources))
        val fingerprint = KeepSetFingerprint.compute(TokenMode.ALL, "explicit", members)
        val index = NameLocateIndex.build(members, TokenMode.ALL, fingerprint, "explicit")
        val indexDir = File(tempDir, "idx-huge-namecount")
        index.writeTo(indexDir)

        val dictionaryFile = File(indexDir, NameLocateIndex.DICTIONARY_NAME)
        val bytes = dictionaryFile.readBytes()
        // Name count is a big-endian u32 after magic+version: claim Int.MAX_VALUE.
        bytes[8] = 0x7F.toByte()
        bytes[9] = 0xFF.toByte()
        bytes[10] = 0xFF.toByte()
        bytes[11] = 0xFF.toByte()
        dictionaryFile.writeBytes(bytes)
        NameLocateIndex.tryLoad(indexDir, fingerprint, TokenMode.ALL) shouldBe null
    }

    @Test
    fun `rejects oversized document count in documents`() {
        val sources = File(tempDir, "src-huge-doccount").apply { mkdirs() }
        File(sources, "A.kt").writeText("fun Foo() {}")
        val members = listOf(KeepSetMember(gav = "g:a:1", sourceRoot = sources))
        val fingerprint = KeepSetFingerprint.compute(TokenMode.ALL, "explicit", members)
        val index = NameLocateIndex.build(members, TokenMode.ALL, fingerprint, "explicit")
        val indexDir = File(tempDir, "idx-huge-doccount")
        index.writeTo(indexDir)

        val documentsFile = File(indexDir, NameLocateIndex.DOCUMENTS_NAME)
        val bytes = documentsFile.readBytes()
        // Doc count is a big-endian u32 after magic+version: claim Int.MAX_VALUE.
        bytes[8] = 0x7F.toByte()
        bytes[9] = 0xFF.toByte()
        bytes[10] = 0xFF.toByte()
        bytes[11] = 0xFF.toByte()
        documentsFile.writeBytes(bytes)
        NameLocateIndex.tryLoad(indexDir, fingerprint, TokenMode.ALL) shouldBe null
    }

    @Test
    fun `writeTo sweeps stale tmp and old sibling directories`() {
        val sources = File(tempDir, "src-sweep").apply { mkdirs() }
        File(sources, "A.kt").writeText("fun Foo() {}")
        val members = listOf(KeepSetMember(gav = "g:a:1", sourceRoot = sources))
        val fingerprint = KeepSetFingerprint.compute(TokenMode.ALL, "explicit", members)
        val index = NameLocateIndex.build(members, TokenMode.ALL, fingerprint, "explicit")
        val indexDir = File(tempDir, "idx-sweep")
        index.writeTo(indexDir)

        val staleTmp = File(tempDir, "idx-sweep.tmp-111").apply { mkdirs() }
        File(staleTmp, "leftover.bin").writeText("x")
        val staleOld = File(tempDir, "idx-sweep.old-222").apply { mkdirs() }
        File(staleOld, "leftover.bin").writeText("x")
        // An in-flight writer in another process keeps a fresh mtime; only
        // directories idle beyond the stale age are swept.
        val inflightTmp = File(tempDir, "idx-sweep.tmp-333").apply { mkdirs() }
        File(inflightTmp, "partial.bin").writeText("x")
        val backdated = System.currentTimeMillis() - NameLocateIndex.STALE_SIBLING_AGE_MS - 60_000
        staleTmp.setLastModified(backdated) shouldBe true
        staleOld.setLastModified(backdated) shouldBe true

        index.writeTo(indexDir)

        staleTmp.exists() shouldBe false
        staleOld.exists() shouldBe false
        inflightTmp.exists() shouldBe true
        indexDir.exists() shouldBe true
        NameLocateIndex.tryLoad(indexDir, fingerprint, TokenMode.ALL).trackForClose().shouldNotBeNull()
    }

    @Test
    fun `backup cleanup does not follow directory symlinks`() {
        val sources = File(tempDir, "src-backup-symlink").apply { mkdirs() }
        File(sources, "A.kt").writeText("fun Foo() {}")
        val members = listOf(KeepSetMember(gav = "g:a:1", sourceRoot = sources))
        val fingerprint = KeepSetFingerprint.compute(TokenMode.ALL, "explicit", members)
        val index = NameLocateIndex.build(members, TokenMode.ALL, fingerprint, "explicit")
        val indexDir = File(tempDir, "idx-backup-symlink")
        index.writeTo(indexDir)
        val victimDir = File(tempDir, "backup-victim").apply { mkdirs() }
        val victimFile = File(victimDir, "keep.txt").apply { writeText("keep") }
        Files.createSymbolicLink(File(indexDir, "escape").toPath(), victimDir.toPath())

        index.writeTo(indexDir)

        victimFile.exists() shouldBe true
    }

    @Test
    fun `stale sibling cleanup does not follow directory symlinks`() {
        val sources = File(tempDir, "src-stale-symlink").apply { mkdirs() }
        File(sources, "A.kt").writeText("fun Foo() {}")
        val members = listOf(KeepSetMember(gav = "g:a:1", sourceRoot = sources))
        val fingerprint = KeepSetFingerprint.compute(TokenMode.ALL, "explicit", members)
        val index = NameLocateIndex.build(members, TokenMode.ALL, fingerprint, "explicit")
        val indexDir = File(tempDir, "idx-stale-symlink")
        index.writeTo(indexDir)
        val victimDir = File(tempDir, "stale-victim").apply { mkdirs() }
        val victimFile = File(victimDir, "keep.txt").apply { writeText("keep") }
        val staleOld = File(tempDir, "idx-stale-symlink.old-222")
        Files.createSymbolicLink(staleOld.toPath(), victimDir.toPath())
        victimDir.setLastModified(
            System.currentTimeMillis() - NameLocateIndex.STALE_SIBLING_AGE_MS - 60_000,
        ) shouldBe true

        index.writeTo(indexDir)

        victimFile.exists() shouldBe true
        Files.exists(staleOld.toPath(), LinkOption.NOFOLLOW_LINKS) shouldBe false
    }

    @Test
    fun `writePacked emits the same bytes as packInMemory`() {
        val entries = listOf(
            byteArrayOf(1, 2, 3) to 7,
            byteArrayOf() to 0,
            byteArrayOf(-1, 0, 42, 9) to 3,
        )

        PostingsTable.writePacked(tempDir, entries)

        File(tempDir, NameLocateIndex.POSTINGS_NAME).readBytes().toList() shouldContainExactly
            PostingsTable.packInMemory(entries).toList()
    }
}

private fun readV3PostingEntries(file: File): List<Pair<ByteArray, Int>> {
    val bytes = file.readBytes()
    val table = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
    val nameCount = table.getInt(0)
    val metas = List(nameCount) { id ->
        val entryBase = 4 + id * PostingsTable.POSTING_ENTRY_SIZE
        Triple(table.getInt(entryBase), table.getInt(entryBase + 4), table.getInt(entryBase + 8))
    }
    val dataBase = 4 + nameCount * PostingsTable.POSTING_ENTRY_SIZE
    return metas.map { (count, offset, len) ->
        bytes.copyOfRange(dataBase + offset, dataBase + offset + len) to count
    }
}

private fun writeV3Postings(file: File, entries: List<Pair<ByteArray, Int>>) {
    file.writeBytes(PostingsTable.packInMemory(entries.map { (blob, count) -> blob to count }))
}
