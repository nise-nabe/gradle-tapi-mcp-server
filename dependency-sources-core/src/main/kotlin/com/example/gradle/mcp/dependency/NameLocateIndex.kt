package com.example.gradle.mcp.dependency

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest

object IndexFormat {
    /**
     * v3: postings.bin uses offset table + mmap-backed blobs; occurrence payloads unchanged.
     * v4: IdentifierLexer precision fixes (nested comments, backtick names, shebang, CR endings)
     *     change emitted tokens/positions; binary layout unchanged but indexes must rebuild.
     * v5: occurrence postings gap-encode lines and same-line columns within each document.
     * v6: corpus extraction size limits exclude oversized files; indexes built without
     *     them must rebuild so capped content is consistent.
     * v7: directory corpus extraction no longer follows symlinks and applies the member
     *     uncompressed cap; indexes built from escaped or uncapped trees must rebuild.
     * v8: identifier tokenization includes Kotlin string-template expressions; indexes
     *     built with template identifiers omitted must rebuild.
     * v9: template tokenization is source-language aware, short templates include
     *     backtick-escaped names, and fingerprints include the source root surface path.
     */
    const val VERSION: Int = 9
    const val MAGIC: Int = 0x4D445349 // MDSI
}

data class IndexManifest(
    val formatVersion: Int,
    val tokenMode: String,
    val fingerprint: String,
    val keepSetMode: String,
    val docCount: Int,
    val nameCount: Int,
    val occurrenceCount: Int,
    val builtAtEpochMs: Long,
)

data class LocateHit(
    val gav: String,
    val path: String,
    val line: Int,
    val column: Int,
    val matchedQueries: List<String> = emptyList(),
    val sourceRoot: String? = null,
) {
    internal fun locateKey(): LocateKey = LocateKey(gav, path, line, column)
}

internal data class LocateKey(
    val gav: String,
    val path: String,
    val line: Int,
    val column: Int,
)

private data class LocatedOccurrence(
    val documentId: Int,
    val hit: LocateHit,
)

data class IndexStats(
    val formatVersion: Int,
    val tokenMode: TokenMode,
    val fingerprint: String,
    val keepSetMode: String,
    val docCount: Int,
    val nameCount: Int,
    val occurrenceCount: Int,
    val indexDir: File,
    val cacheHit: Boolean,
)

private data class DocMeta(val gav: String, val path: String)

data class NameExpansion(
    val names: List<String>,
    val totalMatches: Int,
    val truncated: Boolean,
)

/** Tracks consumed bytes so persisted counts and length fields can be bounded by remaining file size. */
private class CountingInputStream(delegate: InputStream) : FilterInputStream(delegate) {
    var position: Long = 0
        private set

    override fun read(): Int = super.read().also { if (it >= 0) position++ }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int =
        super.read(buffer, offset, length).also { if (it > 0) position += it }

    override fun skip(count: Long): Long = super.skip(count).also { position += it }
}

private fun requireNonNegativeLimit(limit: Int?, paramName: String = "limit") {
    if (limit != null && limit < 0) {
        throw IllegalArgumentException("$paramName must be non-negative")
    }
}

class NameLocateIndex private constructor(
    val tokenMode: TokenMode,
    val fingerprint: String,
    val keepSetMode: String,
    private val dictionary: NameDictionary,
    private val documents: List<DocMeta>,
    private val postings: PostingsTable,
    private val occurrenceCount: Int,
) : AutoCloseable {
    override fun close() {
        postings.close()
    }

    fun stats(indexDir: File, cacheHit: Boolean): IndexStats =
        IndexStats(
            formatVersion = IndexFormat.VERSION,
            tokenMode = tokenMode,
            fingerprint = fingerprint,
            keepSetMode = keepSetMode,
            docCount = documents.size,
            nameCount = dictionary.size(),
            occurrenceCount = occurrenceCount,
            indexDir = indexDir,
            cacheHit = cacheHit,
        )

    /**
     * Occurrence count for [query] without decoding postings payloads.
     */
    fun postingCount(query: String): Int {
        val nameId = dictionary.lookup(query) ?: return 0
        return postings.postingAt(nameId)?.count ?: 0
    }

    /**
     * Exact simple-name locate. [limit] null = unlimited; 0 = decode first entry then discard.
     * Unknown names return empty without decode. Hits follow posting order (docId, line, column).
     */
    fun locate(query: String, limit: Int? = null): List<LocateHit> =
        locateOccurrences(query, limit).map { it.hit }

    private fun locateOccurrences(query: String, limit: Int? = null): List<LocatedOccurrence> {
        requireNonNegativeLimit(limit)
        val nameId = dictionary.lookup(query) ?: return emptyList()
        val posting = postings.postingAt(nameId) ?: return emptyList()
        val expectedHits =
            when (limit) {
                null -> minOf(posting.count, MAX_PREALLOCATED_HITS)
                0 -> 0
                else -> minOf(limit, posting.count, MAX_PREALLOCATED_HITS)
            }
        val hits = ArrayList<LocatedOccurrence>(expectedHits)
        posting.forEachOccurrence(documents.size, limit) { docId, line, column ->
            val doc = documents[docId]
            hits.add(LocatedOccurrence(docId, LocateHit(doc.gav, doc.path, line, column)))
            limit == null || hits.size < limit
        }
        return hits
    }

    /**
     * Expands [query] against dictionary names. Exact case-sensitive lookups do not scan.
     * [maxExpandedNames] caps expansion but [NameExpansion.totalMatches] still counts every match.
     */
    fun expandNames(
        query: String,
        matchMode: NameMatchMode,
        caseSensitive: Boolean,
        maxExpandedNames: Int,
    ): NameExpansion {
        require(query.isNotBlank()) { "query must not be blank" }
        require(maxExpandedNames >= 0) { "maxExpandedNames must be non-negative" }
        if (matchMode == NameMatchMode.EXACT && caseSensitive) {
            val exists = dictionary.lookup(query) != null
            return NameExpansion(
                names = if (exists) listOf(query) else emptyList(),
                totalMatches = if (exists) 1 else 0,
                truncated = false,
            )
        }
        val matches = ArrayList<String>()
        var total = 0
        dictionary.forEachName { name ->
            val matched =
                when (matchMode) {
                    NameMatchMode.EXACT -> name.equals(query, ignoreCase = !caseSensitive)
                    NameMatchMode.PREFIX -> name.startsWith(query, ignoreCase = !caseSensitive)
                    NameMatchMode.CONTAINS -> name.contains(query, ignoreCase = !caseSensitive)
                }
            if (matched) {
                total++
                if (matches.size < maxExpandedNames) {
                    matches.add(name)
                }
            }
        }
        return NameExpansion(matches, total, total > maxExpandedNames)
    }

    /**
     * Multi-query OR with dedup and [LocateHit.matchedQueries] tags.
     * Merged hits sort by (gav, path, line, column); overall [limit] truncates after merge.
     */
    fun searchMulti(
        queries: List<String>,
        limit: Int? = null,
        perQueryLimit: Int? = null,
    ): List<LocateHit> {
        requireNonNegativeLimit(limit)
        requireNonNegativeLimit(perQueryLimit, "perQueryLimit")
        val uniqueQueries = queries.distinct()
        if (limit == 0) {
            for (query in uniqueQueries) {
                locate(query, limit = 0)
            }
            return emptyList()
        }
        val merged = LinkedHashMap<Pair<Int, LocateKey>, LocateHit>()
        var decodeBudget = MAX_MERGED_HITS_PER_SEARCH
        for (query in uniqueQueries) {
            if (decodeBudget <= 0) {
                // Silently skipping hits would corrupt even a one-hit
                // response because ranking happens after the merge; fail
                // loudly instead of returning wrong results.
                throw IllegalStateException(
                    "searchMulti decode budget exhausted ($MAX_MERGED_HITS_PER_SEARCH hits); " +
                        "narrow the queries or set explicit perQueryLimit/limit values.",
                )
            }
            val effectivePerQuery = when {
                perQueryLimit != null -> minOf(perQueryLimit, decodeBudget)
                else -> decodeBudget
            }
            var decoded = 0
            for (occurrence in locateOccurrences(query, effectivePerQuery)) {
                decoded++
                val hit = occurrence.hit
                val key = occurrence.documentId to hit.locateKey()
                val existing = merged[key]
                if (existing == null) {
                    merged[key] = hit.copy(matchedQueries = listOf(query))
                } else if (!existing.matchedQueries.contains(query)) {
                    merged[key] = existing.copy(matchedQueries = existing.matchedQueries + query)
                }
            }
            decodeBudget -= decoded
        }
        val sorted = merged.values.sortedWith(compareBy({ it.gav }, { it.path }, { it.line }, { it.column }))
        return if (limit == null) sorted else sorted.take(limit)
    }

    fun writeTo(directory: File) {
        directory.parentFile?.mkdirs()
        sweepStaleSiblingDirs(directory)
        val tmp = File(directory.parentFile, "${directory.name}.tmp-${System.nanoTime()}")
        tmp.mkdirs()
        try {
            File(tmp, MANIFEST_NAME).writeText(
                ManifestJson.encode(
                    IndexManifest(
                        formatVersion = IndexFormat.VERSION,
                        tokenMode = tokenMode.wireName(),
                        fingerprint = fingerprint,
                        keepSetMode = keepSetMode,
                        docCount = documents.size,
                        nameCount = dictionary.size(),
                        occurrenceCount = occurrenceCount,
                        builtAtEpochMs = System.currentTimeMillis(),
                    ),
                ),
            )
            writeDictionary(tmp)
            writeDocuments(tmp)
            writePostings(tmp)
            if (directory.exists()) {
                val backup = File(directory.parentFile, "${directory.name}.old-${System.nanoTime()}")
                Files.move(directory.toPath(), backup.toPath())
                try {
                    Files.move(tmp.toPath(), directory.toPath())
                } catch (error: Exception) {
                    if (!directory.exists() && backup.exists()) {
                        runCatching { Files.move(backup.toPath(), directory.toPath()) }
                    }
                    throw error
                }
                // Best-effort: an unmapped leftover (e.g. mmap'd postings.bin on
                // Windows) is swept by the next writeTo instead of failing here.
                deleteRecursivelyWithoutFollowingSymlinksBestEffort(backup)
            } else {
                Files.move(tmp.toPath(), directory.toPath())
            }
        } catch (error: Exception) {
            deleteRecursivelyWithoutFollowingSymlinksBestEffort(tmp)
            throw error
        }
    }

    /**
     * Best-effort cleanup of `.tmp-*` / `.old-*` sibling directories left behind by
     * crashed writes or backups that could not be deleted. Only entries idle for at
     * least [STALE_SIBLING_AGE_MS] are removed; a concurrent writer in another
     * process keeps its directory's mtime recent while creating files, so the
     * grace period prevents deleting an in-flight write.
     */
    private fun sweepStaleSiblingDirs(directory: File) {
        val parent = directory.parentFile ?: return
        val staleBefore = System.currentTimeMillis() - STALE_SIBLING_AGE_MS
        val tmpPrefix = "${directory.name}.tmp-"
        val oldPrefix = "${directory.name}.old-"
        parent.listFiles()
            ?.filter {
                it.isDirectory &&
                    (it.name.startsWith(tmpPrefix) || it.name.startsWith(oldPrefix)) &&
                    it.lastModified() < staleBefore
            }
            ?.forEach { deleteRecursivelyWithoutFollowingSymlinksBestEffort(it) }
    }

    private fun writeDictionary(directory: File) {
        DataOutputStream(File(directory, DICTIONARY_NAME).outputStream().buffered()).use { out ->
            out.writeInt(IndexFormat.MAGIC)
            out.writeInt(IndexFormat.VERSION)
            val names = dictionary.names()
            out.writeInt(names.size)
            for (name in names) writeUtf(out, name)
        }
    }

    private fun writeDocuments(directory: File) {
        DataOutputStream(File(directory, DOCUMENTS_NAME).outputStream().buffered()).use { out ->
            out.writeInt(IndexFormat.MAGIC)
            out.writeInt(IndexFormat.VERSION)
            out.writeInt(documents.size)
            for (doc in documents) {
                writeUtf(out, doc.gav)
                writeUtf(out, doc.path)
            }
        }
    }

    private fun writePostings(directory: File) {
        val entries =
            (0 until postings.size).map { nameId ->
                val slice = postings.postingAt(nameId)
                    ?: error("missing posting for name id $nameId during write")
                val blob =
                    when {
                        slice.bytes != null -> slice.bytes
                        else -> ByteArray(slice.length).also { bytes ->
                            val buffer = slice.buffer!!.duplicate()
                            buffer.position(slice.offset)
                            buffer.get(bytes)
                        }
                    }
                blob to slice.count
            }
        PostingsTable.writePacked(directory, entries)
    }

    companion object {
        /**
         * Resource guards for broad prefix/contains multi-searches: postings
         * decode is proportional to matches, not to the response limit, so an
         * unbounded broad query can exhaust memory while producing a tiny
         * response. Array preallocation is capped independently of posting
         * sizes, and a single multi-search never decodes more than
         * [MAX_MERGED_HITS_PER_SEARCH] occurrences in total.
         */
        private const val MAX_PREALLOCATED_HITS = 4096
        internal const val MAX_MERGED_HITS_PER_SEARCH = 250_000
        const val MANIFEST_NAME: String = "manifest.json"
        const val DICTIONARY_NAME: String = "dictionary.bin"
        const val DOCUMENTS_NAME: String = "documents.bin"
        const val POSTINGS_NAME: String = "postings.bin"

        /** Minimum idle time before a `.tmp-*` / `.old-*` sibling is swept. */
        internal const val STALE_SIBLING_AGE_MS: Long = 10 * 60 * 1000L

        /** SHA-256 hex digest produced by [KeepSetFingerprint.compute]. */
        private val FINGERPRINT_PATTERN = Regex("[0-9a-f]{64}")

        fun build(
            members: List<KeepSetMember>,
            tokenMode: TokenMode,
            fingerprint: String,
            keepSetMode: String,
        ): NameLocateIndex {
            val dictionary = NameDictionary()
            val documents = ArrayList<DocMeta>()
            val postingEncoders = ArrayList<OccurrencePostingEncoder?>()

            fun ensurePostingEncoder(nameId: Int): OccurrencePostingEncoder {
                while (postingEncoders.size <= nameId) postingEncoders.add(null)
                return postingEncoders[nameId] ?: OccurrencePostingEncoder().also {
                    postingEncoders[nameId] = it
                }
            }

            for (member in members) {
                SourcesJarCorpus.forEachDocument(member) { doc ->
                    val docId = documents.size
                    documents.add(DocMeta(doc.gav, doc.path))
                    IdentifierLexer.tokenizeSpans(
                        doc.text,
                        tokenMode,
                        recognizeStringTemplates = IdentifierLexer.usesKotlinStringTemplates(doc.path),
                    ) { start, end, line, column ->
                        val nameId = dictionary.internSpan(doc.text, start, end)
                        ensurePostingEncoder(nameId).add(docId, line, column)
                    }
                }
            }

            val inMemoryEntries = ArrayList<Pair<ByteArray, Int>>(dictionary.size())
            var totalOccurrencesLong = 0L
            for (nameId in 0 until dictionary.size()) {
                val encoder = postingEncoders.getOrNull(nameId)
                val blob = encoder?.finish() ?: ByteArray(0)
                val count = encoder?.count ?: 0
                inMemoryEntries.add(blob to count)
                totalOccurrencesLong += count.toLong()
            }
            require(totalOccurrencesLong in 0L..Int.MAX_VALUE.toLong()) {
                "occurrence count $totalOccurrencesLong does not fit in Int"
            }

            return NameLocateIndex(
                tokenMode = tokenMode,
                fingerprint = fingerprint,
                keepSetMode = keepSetMode,
                dictionary = dictionary,
                documents = documents,
                postings = PostingsTable.InMemory(inMemoryEntries),
                occurrenceCount = totalOccurrencesLong.toInt(),
            )
        }

        /**
         * Merges member-local indexes into one index without re-reading source text.
         * Used for incremental rebuilds: unchanged members reuse their persisted postings,
         * while document IDs are remapped into the whole keep-set's document order.
         */
        internal fun mergeMemberIndexes(
            shards: List<NameLocateIndex>,
            tokenMode: TokenMode,
            fingerprint: String,
            keepSetMode: String,
        ): NameLocateIndex {
            require(shards.all { it.tokenMode == tokenMode }) { "member index tokenMode mismatch" }
            val dictionary = NameDictionary()
            val documents = ArrayList<DocMeta>()
            val postingEncoders = ArrayList<OccurrencePostingEncoder?>()

            fun ensurePostingEncoder(nameId: Int): OccurrencePostingEncoder {
                while (postingEncoders.size <= nameId) postingEncoders.add(null)
                return postingEncoders[nameId] ?: OccurrencePostingEncoder().also {
                    postingEncoders[nameId] = it
                }
            }

            for (shard in shards) {
                val docIdOffset = documents.size
                documents.addAll(shard.documents)
                for (name in shard.dictionary.names()) {
                    val targetNameId = dictionary.intern(name)
                    val sourceNameId = shard.dictionary.lookup(name) ?: continue
                    val posting = shard.postings.postingAt(sourceNameId) ?: continue
                    posting.forEachOccurrence(shard.documents.size, null) { localDocId, line, column ->
                        ensurePostingEncoder(targetNameId).add(docIdOffset + localDocId, line, column)
                        true
                    }
                }
            }

            val inMemoryEntries = ArrayList<Pair<ByteArray, Int>>(dictionary.size())
            var totalOccurrencesLong = 0L
            for (nameId in 0 until dictionary.size()) {
                val encoder = postingEncoders.getOrNull(nameId)
                val blob = encoder?.finish() ?: ByteArray(0)
                val count = encoder?.count ?: 0
                inMemoryEntries.add(blob to count)
                totalOccurrencesLong += count.toLong()
            }
            require(totalOccurrencesLong in 0L..Int.MAX_VALUE.toLong()) {
                "occurrence count $totalOccurrencesLong does not fit in Int"
            }
            return NameLocateIndex(
                tokenMode = tokenMode,
                fingerprint = fingerprint,
                keepSetMode = keepSetMode,
                dictionary = dictionary,
                documents = documents,
                postings = PostingsTable.InMemory(inMemoryEntries),
                occurrenceCount = totalOccurrencesLong.toInt(),
            )
        }

        /**
         * Load an on-disk index when present and compatible.
         *
         * Returns null when the directory or manifest is missing, or when fingerprint/tokenMode
         * constraints do not match. Throws [UnsupportedIndexFormatException] when the manifest
         * [IndexManifest.formatVersion] does not match [IndexFormat.VERSION].
         */
        fun tryLoad(
            directory: File,
            expectedFingerprint: String?,
            expectedTokenMode: TokenMode?,
        ): NameLocateIndex? {
            if (!directory.isDirectory) return null
            val manifestFile = File(directory, MANIFEST_NAME)
            if (!manifestFile.isFile) return null
            val manifest = ManifestJson.decode(manifestFile.readText()) ?: return null
            if (manifest.formatVersion != IndexFormat.VERSION) {
                throw UnsupportedIndexFormatException(manifest.formatVersion, IndexFormat.VERSION)
            }
            // Search loads cannot recompute the keep-set fingerprint, so require
            // the SHA-256 fingerprint written at index construction instead of
            // trusting any manifest that happens to parse.
            if (!FINGERPRINT_PATTERN.matches(manifest.fingerprint)) return null
            if (expectedFingerprint != null && manifest.fingerprint != expectedFingerprint) return null
            val tokenMode = runCatching { TokenMode.parse(manifest.tokenMode) }.getOrNull() ?: return null
            if (expectedTokenMode != null && tokenMode != expectedTokenMode) return null
            return try {
                readBins(directory, manifest, tokenMode)
            } catch (error: IOException) {
                null
            } catch (error: IllegalArgumentException) {
                null
            }
        }

        private fun readBins(
            directory: File,
            manifest: IndexManifest,
            tokenMode: TokenMode,
        ): NameLocateIndex {
            val dictionary = readDictionary(File(directory, DICTIONARY_NAME))
            val documents = readDocuments(File(directory, DOCUMENTS_NAME))
            val postings = PostingsTable.mmap(File(directory, POSTINGS_NAME))
            val totalOccurrences =
                try {
                    require(dictionary.size() == manifest.nameCount)
                    require(documents.size == manifest.docCount)
                    require(postings.size == dictionary.size())
                    val totalOccurrencesLong =
                        (0 until postings.size).fold(0L) { acc, nameId ->
                            acc + (postings.postingAt(nameId)?.count?.toLong() ?: 0L)
                        }
                    require(totalOccurrencesLong in 0L..Int.MAX_VALUE.toLong()) {
                        "occurrence count $totalOccurrencesLong does not fit in Int"
                    }
                    totalOccurrencesLong.toInt().also { total ->
                        require(total == manifest.occurrenceCount)
                    }
                } catch (error: Exception) {
                    runCatching { postings.close() }
                    throw error
                }
            return NameLocateIndex(
                tokenMode = tokenMode,
                fingerprint = manifest.fingerprint,
                keepSetMode = manifest.keepSetMode,
                dictionary = dictionary,
                documents = documents,
                postings = postings,
                occurrenceCount = totalOccurrences,
            )
        }

        private fun readDictionary(file: File): NameDictionary {
            val counting = CountingInputStream(file.inputStream().buffered())
            DataInputStream(counting).use { input ->
                requireMagic(input)
                val count = input.readInt()
                val fileLength = file.length()
                val remaining = { fileLength - counting.position }
                require(count >= 0 && count.toLong() <= remaining() / Int.SIZE_BYTES) {
                    "name count $count exceeds dictionary file capacity"
                }
                val dictionary = NameDictionary()
                repeat(count) { dictionary.intern(readUtf(input, remaining)) }
                return dictionary
            }
        }

        private fun readDocuments(file: File): List<DocMeta> {
            val counting = CountingInputStream(file.inputStream().buffered())
            DataInputStream(counting).use { input ->
                requireMagic(input)
                val docCount = input.readInt()
                val fileLength = file.length()
                val remaining = { fileLength - counting.position }
                require(docCount >= 0 && docCount.toLong() <= remaining() / (2L * Int.SIZE_BYTES)) {
                    "document count $docCount exceeds documents file capacity"
                }
                val documents = ArrayList<DocMeta>(docCount)
                repeat(docCount) { documents.add(DocMeta(readUtf(input, remaining), readUtf(input, remaining))) }
                return documents
            }
        }

        private fun requireMagic(input: DataInputStream) {
            require(input.readInt() == IndexFormat.MAGIC)
            require(input.readInt() == IndexFormat.VERSION)
        }

        private fun writeUtf(out: DataOutputStream, value: String) {
            val bytes = value.toByteArray(Charsets.UTF_8)
            out.writeInt(bytes.size)
            out.write(bytes)
        }

        private fun readUtf(input: DataInputStream, remainingBytes: () -> Long): String {
            val length = input.readInt()
            val remaining = remainingBytes()
            require(length >= 0 && length.toLong() <= remaining) {
                "string byte length $length exceeds $remaining remaining input bytes"
            }
            val bytes = ByteArray(length)
            input.readFully(bytes)
            return String(bytes, Charsets.UTF_8)
        }
    }
}

object KeepSetFingerprint {
    internal data class DetailedFingerprint(
        val keepSetFingerprint: String,
        val memberFingerprints: Map<KeepSetMember, String>,
    )

    fun compute(tokenMode: TokenMode, keepSetMode: String, members: List<KeepSetMember>): String =
        computeDetailed(tokenMode, keepSetMode, members).keepSetFingerprint

    internal fun computeDetailed(
        tokenMode: TokenMode,
        keepSetMode: String,
        members: List<KeepSetMember>,
    ): DetailedFingerprint {
        val memberFingerprints = members.associateWith { member -> computeMember(tokenMode, member) }
        val digest = MessageDigest.getInstance("SHA-256")
        digest.update(IndexFormat.VERSION.toString().toByteArray(Charsets.UTF_8))
        digest.update(0)
        digest.update(tokenMode.wireName().toByteArray(Charsets.UTF_8))
        digest.update(0)
        digest.update(keepSetMode.toByteArray(Charsets.UTF_8))
        digest.update(0)
        val sorted = members.sortedWith(compareBy({ it.gav }, { it.fingerprintFile.absolutePath }))
        for (member in sorted) {
            digest.update(member.gav.toByteArray(Charsets.UTF_8))
            digest.update(0)
            digest.update(memberFingerprints.getValue(member).toByteArray(Charsets.UTF_8))
            digest.update(0)
        }
        return DetailedFingerprint(
            keepSetFingerprint = digest.digest().joinToString("") { "%02x".format(it) },
            memberFingerprints = memberFingerprints,
        )
    }

    /** Fingerprint for one member, independent of the rest of the keep-set. */
    internal fun computeMember(tokenMode: TokenMode, member: KeepSetMember): String {
        val digest = MessageDigest.getInstance("SHA-256")
        digest.update(IndexFormat.VERSION.toString().toByteArray(Charsets.UTF_8))
        digest.update(0)
        digest.update(tokenMode.wireName().toByteArray(Charsets.UTF_8))
        digest.update(0)
        digest.update(member.gav.toByteArray(Charsets.UTF_8))
        digest.update(0)
        appendFileFingerprint(digest, member.fingerprintFile)
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun appendFileFingerprint(digest: MessageDigest, file: File) {
        // A symlinked source root is canonicalized for traversal, but its surface path
        // remains part of the indexing contract: single-file roots use that name as the
        // indexed document path, and readers report the caller-selected root. Include it
        // before the canonical target so renaming the selected link invalidates the cache.
        digest.update(file.absoluteFile.absolutePath.toByteArray(Charsets.UTF_8))
        digest.update(0)
        val canonicalFile =
            try {
                file.canonicalFile
            } catch (error: IOException) {
                digest.update("missing".toByteArray(Charsets.UTF_8))
                return
            }
        val attrs =
            try {
                Files.readAttributes(canonicalFile.toPath(), BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
            } catch (error: IOException) {
                digest.update("missing".toByteArray(Charsets.UTF_8))
                return
            }
        val buffer = ByteArray(64 * 1024)
        if (attrs.isRegularFile) {
            appendRegularFileFingerprint(digest, canonicalFile, attrs.size(), buffer)
            return
        }
        if (!attrs.isDirectory) {
            digest.update(canonicalFile.absolutePath.toByteArray(Charsets.UTF_8))
            return
        }
        digest.update(canonicalFile.absolutePath.toByteArray(Charsets.UTF_8))
        digest.update(0)
        val children = ArrayList<Pair<File, BasicFileAttributes>>()
        Files.walk(canonicalFile.toPath()).use { stream ->
            val iterator = stream.iterator()
            while (iterator.hasNext()) {
                val child = iterator.next()
                val childAttrs =
                    try {
                        Files.readAttributes(child, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
                    } catch (error: IOException) {
                        null
                    }
                if (childAttrs != null && childAttrs.isRegularFile &&
                    SourcesJarCorpus.isSourceFile(child.fileName?.toString() ?: "")
                ) {
                    children.add(child.toFile() to childAttrs)
                }
            }
        }
        children
            .sortedBy { it.first.absolutePath }
            .forEach { (child, childAttrs) ->
                appendRegularFileFingerprint(digest, child, childAttrs.size(), buffer)
            }
    }

    private fun appendRegularFileFingerprint(
        digest: MessageDigest,
        file: File,
        size: Long,
        buffer: ByteArray,
    ) {
        digest.update(file.absolutePath.toByteArray(Charsets.UTF_8))
        digest.update(0)
        digest.update(size.toString().toByteArray(Charsets.UTF_8))
        digest.update(0)
        try {
            Files.newInputStream(file.toPath(), LinkOption.NOFOLLOW_LINKS).use { input ->
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    if (read > 0) digest.update(buffer, 0, read)
                }
            }
        } catch (error: IOException) {
            digest.update("unreadable".toByteArray(Charsets.UTF_8))
        }
        digest.update(0)
    }
}

internal object ManifestJson {
    fun encode(manifest: IndexManifest): String =
        buildString {
            append('{')
            field("formatVersion", manifest.formatVersion)
            append(',')
            field("tokenMode", manifest.tokenMode)
            append(',')
            field("fingerprint", manifest.fingerprint)
            append(',')
            field("keepSetMode", manifest.keepSetMode)
            append(',')
            field("docCount", manifest.docCount)
            append(',')
            field("nameCount", manifest.nameCount)
            append(',')
            field("occurrenceCount", manifest.occurrenceCount)
            append(',')
            field("builtAtEpochMs", manifest.builtAtEpochMs)
            append('}')
        }

    fun decode(text: String): IndexManifest? {
        fun str(key: String): String? =
            "\"$key\"\\s*:\\s*\"((?:\\\\.|[^\"\\\\])*)\"".toRegex()
                .find(text)?.groupValues?.get(1)
                ?.replace("\\\"", "\"")
                ?.replace("\\\\", "\\")

        fun num(key: String): Long? =
            "\"$key\"\\s*:\\s*(-?\\d+)".toRegex().find(text)?.groupValues?.get(1)?.toLongOrNull()

        return IndexManifest(
            formatVersion = num("formatVersion")?.toInt() ?: return null,
            tokenMode = str("tokenMode") ?: return null,
            fingerprint = str("fingerprint") ?: return null,
            keepSetMode = str("keepSetMode") ?: return null,
            docCount = num("docCount")?.toInt() ?: return null,
            nameCount = num("nameCount")?.toInt() ?: return null,
            occurrenceCount = num("occurrenceCount")?.toInt() ?: return null,
            builtAtEpochMs = num("builtAtEpochMs") ?: return null,
        )
    }

    private fun StringBuilder.field(key: String, value: String) {
        append('"').append(key).append('"').append(':')
        append('"').append(value.replace("\\", "\\\\").replace("\"", "\\\"")).append('"')
    }

    private fun StringBuilder.field(key: String, value: Int) {
        append('"').append(key).append('"').append(':').append(value)
    }

    private fun StringBuilder.field(key: String, value: Long) {
        append('"').append(key).append('"').append(':').append(value)
    }
}
