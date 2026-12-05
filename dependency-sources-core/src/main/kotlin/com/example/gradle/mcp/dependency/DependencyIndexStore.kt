package com.example.gradle.mcp.dependency

import org.gradle.tooling.ProjectConnection
import org.gradle.tooling.model.idea.IdeaProject
import java.io.File
import java.io.IOException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.withLock

data class IndexRequest(
    val projectDirectory: File,
    val tokenMode: TokenMode = TokenMode.ALL,
    val artifacts: List<DependencyArtifactRef> = emptyList(),
    val sourcePaths: List<SourcePathRef> = emptyList(),
    /** When set (Idea keep-set only), index dependencies for this project subtree. */
    val projectPath: String? = null,
    val forceReindex: Boolean = false,
    val gradleUserHome: File? = null,
    val downloadSources: Boolean = false,
    val sourcesRepositories: List<String> = emptyList(),
    val sourcesJarFetcher: SourcesJarFetcher? = null,
)

const val DEFAULT_MAX_EXPANDED_NAMES: Int = 100

data class SearchRequest(
    val projectDirectory: File,
    val query: String,
    val tokenMode: TokenMode? = null,
    val limit: Int? = null,
    val matchMode: NameMatchMode = NameMatchMode.EXACT,
    val caseSensitive: Boolean = true,
    val maxExpandedNames: Int = DEFAULT_MAX_EXPANDED_NAMES,
    /** Canonical roots that `source-roots.tsv` entries must stay within; empty disables filtering. */
    val sourceBoundaryRoots: List<File> = emptyList(),
)

data class SearchMultiRequest(
    val projectDirectory: File,
    val queries: List<String>,
    val tokenMode: TokenMode? = null,
    val limit: Int? = null,
    val perQueryLimit: Int? = null,
    /** Canonical roots that `source-roots.tsv` entries must stay within; empty disables filtering. */
    val sourceBoundaryRoots: List<File> = emptyList(),
)

data class IndexResult(
    val stats: IndexStats,
    val memberCount: Int,
    /** Number of member shards reused instead of re-lexed; null when shard reuse was not attempted. */
    val reusedMemberCount: Int? = null,
)

data class SearchResult(
    val hits: List<LocateHit>,
    val stats: IndexStats,
    val hitCount: Int,
    val hitsTruncated: Boolean,
    val expandedNameCount: Int? = null,
    val expandedNamesTruncated: Boolean = false,
)

data class SearchMultiResult(
    val hits: List<LocateHit>,
    val stats: IndexStats,
    val hitCount: Int,
    val hitsTruncated: Boolean,
)

class DependencyIndexStore : AutoCloseable {
    private val memory = ConcurrentHashMap<String, NameLocateIndex>()

    // Guards every cache close(): unmapping an in-use MappedByteBuffer can crash
    // the JVM, so eviction waits until no reader holds the index. Readers may
    // proceed concurrently; writers exclude readers for the whole
    // evict-and-replace-files section.
    private val cacheLock = ReentrantReadWriteLock()

    /**
     * Jar entry listings shared across searches so large archives are not
     * re-enumerated per query; validated by last-modified time inside.
     */
    private val jarEntries = IndexSourceRoots.JarEntriesCache()

    fun defaultIndexDir(projectDirectory: File, tokenMode: TokenMode): File =
        File(projectDirectory, ".gradle/mcp-dependency-sources/${tokenMode.wireName()}")

    fun resolveIndexDir(projectDirectory: File, tokenMode: TokenMode): File =
        defaultIndexDir(projectDirectory, tokenMode)

    fun resolveKeepSet(
        request: IndexRequest,
        connection: ProjectConnection?,
    ): ResolvedKeepSet {
        val explicit = request.artifacts.isNotEmpty() || request.sourcePaths.isNotEmpty()
        val sourcesJarCacheDir = SourcesJarCacheLayout.defaultDir(request.projectDirectory)
        val fetcher = request.sourcesJarFetcher
            ?: MavenRepositorySourcesJarFetcher.defaultOr(request.sourcesRepositories)
        return DependencyKeepSetResolver.resolve(
            connection = if (explicit) null else connection,
            artifacts = request.artifacts,
            sourcePaths = request.sourcePaths,
            projectPath = request.projectPath,
            gradleUserHome = request.gradleUserHome,
            downloadSources = request.downloadSources,
            sourcesJarCacheDir = sourcesJarCacheDir,
            sourcesJarFetcher = fetcher,
        )
    }

    /**
     * Idea keep-set variant taking an already-fetched [IdeaProject] so the
     * caller can bound how long the project lifecycle lock is held — the
     * Tooling API model fetch serializes against builds sharing the
     * connection, but member extraction is pure work on the detached model.
     */
    fun resolveKeepSet(
        request: IndexRequest,
        ideaProject: IdeaProject,
    ): ResolvedKeepSet =
        DependencyKeepSetResolver.resolveFromIdeaModel(
            idea = ideaProject,
            projectPath = request.projectPath,
            downloadSources = request.downloadSources,
        )

    fun index(
        request: IndexRequest,
        keepSet: ResolvedKeepSet,
    ): IndexResult {
        val fingerprintResult = KeepSetFingerprint.computeDetailed(
            tokenMode = request.tokenMode,
            keepSetMode = keepSet.mode,
            members = keepSet.members,
        )
        val fingerprint = fingerprintResult.keepSetFingerprint
        val indexDir = resolveIndexDir(request.projectDirectory, request.tokenMode)
        val key = cacheKey(request.projectDirectory, request.tokenMode, indexDir)

        if (request.forceReindex) {
            cacheLock.writeLock().withLock { memory.remove(key)?.close() }
        } else {
            // Load, publish, and side-car write under the write lock so a concurrent
            // rebuild cannot swap on-disk files between tryLoad and memory.put, and
            // cannot evict/close a buffer the load is still mapping.
            val cached =
                cacheLock.writeLock().withLock {
                    val loaded =
                        try {
                            NameLocateIndex.tryLoad(
                                directory = indexDir,
                                expectedFingerprint = fingerprint,
                                expectedTokenMode = request.tokenMode,
                            )
                        } catch (_: UnsupportedIndexFormatException) {
                            null
                        }
                    loaded?.also {
                        memory.put(key, it)?.takeIf { prev -> prev !== it }?.close()
                        val sideCar = File(indexDir, IndexSourceRoots.FILE_NAME)
                        try {
                            IndexSourceRoots.write(indexDir, keepSet.members)
                        } catch (error: Exception) {
                            if (!sideCar.isFile) {
                                throw IllegalStateException(
                                    "Failed to write ${IndexSourceRoots.FILE_NAME} for cached index at " +
                                        "${indexDir.absolutePath}: ${error.message}",
                                    error,
                                )
                            }
                        }
                    }
                }
            if (cached != null) {
                return IndexResult(
                    stats = cached.stats(indexDir, cacheHit = true),
                    memberCount = keepSet.members.size,
                )
            }
        }

        val shardBuild =
            if (!request.forceReindex && keepSet.members.size > 1) {
                buildReusingMemberShards(
                    projectDirectory = request.projectDirectory,
                    members = keepSet.members,
                    tokenMode = request.tokenMode,
                    fingerprint = fingerprint,
                    keepSetMode = keepSet.mode,
                    memberFingerprints = fingerprintResult.memberFingerprints,
                )
            } else {
                null
            }
        val built = shardBuild?.index ?: NameLocateIndex.build(
            members = keepSet.members,
            tokenMode = request.tokenMode,
            fingerprint = fingerprint,
            keepSetMode = keepSet.mode,
        )
        // Drop any mmap-backed entry before replacing on-disk files (mapped buffers can
        // block directory moves/deletes, especially on Windows). The write lock spans
        // eviction through the file swap so no reader can map the old files mid-move.
        cacheLock.writeLock().withLock {
            memory.remove(key)?.close()
            built.writeTo(indexDir)
            IndexSourceRoots.write(indexDir, keepSet.members)
            memory[key] = built
        }
        return IndexResult(
            stats = built.stats(indexDir, cacheHit = false),
            memberCount = keepSet.members.size,
            reusedMemberCount = shardBuild?.reusedMemberCount,
        )
    }

    fun index(
        request: IndexRequest,
        connection: ProjectConnection?,
    ): IndexResult = index(request, resolveKeepSet(request, connection))

    private fun sweepStaleMemberShards(shardRoot: File, currentShardNames: Set<String>) {
        val staleBefore = System.currentTimeMillis() - STALE_MEMBER_SHARD_AGE_MS
        shardRoot.listFiles()
            ?.filter {
                it.isDirectory &&
                    it.name !in currentShardNames &&
                    it.name.matches(Regex("[0-9a-f]{64}")) &&
                    it.lastModified() < staleBefore
            }
            ?.forEach { shard -> runCatching { deleteRecursivelyWithoutFollowingSymlinks(shard) } }
    }

    /** Deletes cache entries without traversing directory symlinks into outside paths. */
    private fun deleteRecursivelyWithoutFollowingSymlinks(root: File) {
        val rootPath = root.toPath()
        if (!Files.exists(rootPath, LinkOption.NOFOLLOW_LINKS)) return
        Files.walkFileTree(
            rootPath,
            object : SimpleFileVisitor<Path>() {
                override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                    Files.deleteIfExists(file)
                    return FileVisitResult.CONTINUE
                }

                override fun postVisitDirectory(dir: Path, exc: IOException?): FileVisitResult {
                    if (exc != null) throw exc
                    Files.deleteIfExists(dir)
                    return FileVisitResult.CONTINUE
                }
            },
        )
    }

    private data class MemberShardBuild(
        val index: NameLocateIndex,
        val reusedMemberCount: Int,
    )

    /**
     * Rebuilds the whole-keep-set index while reusing unchanged member-local postings.
     * Member shards are content-addressed by their own source fingerprint, so changing one
     * dependency does not require lexing sources for unchanged dependencies again.
     */
    private fun buildReusingMemberShards(
        projectDirectory: File,
        members: List<KeepSetMember>,
        tokenMode: TokenMode,
        fingerprint: String,
        keepSetMode: String,
        memberFingerprints: Map<KeepSetMember, String>,
    ): MemberShardBuild {
        val shardRoot = File(
            projectDirectory,
            ".gradle/mcp-dependency-sources/${tokenMode.wireName()}.members",
        )
        shardRoot.mkdirs()
        val shards = ArrayList<NameLocateIndex>(members.size)
        val closeables = mutableSetOf<NameLocateIndex>()
        val currentShardNames = mutableSetOf<String>()
        var reusedMemberCount = 0
        try {
            for (member in members) {
                val memberFingerprint = memberFingerprints.getValue(member)
                val shardDir = File(shardRoot, memberFingerprint)
                currentShardNames.add(memberFingerprint)
                val loaded =
                    try {
                        NameLocateIndex.tryLoad(
                            directory = shardDir,
                            expectedFingerprint = memberFingerprint,
                            expectedTokenMode = tokenMode,
                        )
                    } catch (_: Exception) {
                        null
                    }
                if (loaded != null) reusedMemberCount++
                val shard =
                    loaded ?: NameLocateIndex.build(
                        members = listOf(member),
                        tokenMode = tokenMode,
                        fingerprint = memberFingerprint,
                        keepSetMode = "member",
                    ).also { it.writeTo(shardDir) }
                shards.add(shard)
                closeables.add(shard)
            }
            val merged = NameLocateIndex.mergeMemberIndexes(
                shards = shards,
                tokenMode = tokenMode,
                fingerprint = fingerprint,
                keepSetMode = keepSetMode,
            )
            sweepStaleMemberShards(shardRoot, currentShardNames)
            return MemberShardBuild(
                index = merged,
                reusedMemberCount = reusedMemberCount,
            )
        } finally {
            closeables.forEach { shard -> runCatching { shard.close() } }
        }
    }

    fun search(request: SearchRequest): SearchResult {
        require(request.query.isNotBlank()) { "query must not be blank" }
        require(request.limit == null || request.limit >= 0) { "limit must be non-negative" }
        require(request.maxExpandedNames >= 0) { "maxExpandedNames must be non-negative" }
        // Only the index reads need the lock; enriching hits touches the
        // filesystem (source-roots.tsv + source jars), not mapped buffers.
        val stage = cacheLock.readLock().withLock {
            val index = loadForSearch(request.projectDirectory, request.tokenMode)
                ?: throw IllegalArgumentException(
                    "No dependency-sources index found for this project/tokenMode. " +
                        "Call gradle_index_dependency_sources first.",
                )
            val indexDir = resolveIndexDir(request.projectDirectory, index.tokenMode)
            val exactFastPath = request.matchMode == NameMatchMode.EXACT && request.caseSensitive
            val expansion =
                if (exactFastPath) {
                    null
                } else {
                    index.expandNames(
                        query = request.query,
                        matchMode = request.matchMode,
                        caseSensitive = request.caseSensitive,
                        maxExpandedNames = request.maxExpandedNames,
                    )
                }
            val names = expansion?.names.orEmpty()
            when (val limit = request.limit ?: DEFAULT_SEARCH_HIT_LIMIT) {
                0 -> {
                    val truncated =
                        if (exactFastPath) {
                            index.locate(request.query, limit = 0)
                            index.postingCount(request.query) > 0
                        } else {
                            expansion?.totalMatches?.let { it > 0 } == true
                        }
                    SearchStage(
                        indexDir = indexDir,
                        hits = emptyList(),
                        stats = index.stats(indexDir, cacheHit = true),
                        truncated = truncated,
                        expandedNameCount = expansion?.totalMatches,
                        expandedNamesTruncated = expansion?.truncated == true,
                    )
                }
                else -> {
                    // Probe limit+1 so hitsTruncated is false when there are exactly `limit` matches.
                    // Only Int.MAX_VALUE skips +1 (signed overflow).
                    val probed =
                        if (exactFastPath) {
                            if (limit == Int.MAX_VALUE) {
                                index.locate(request.query, limit = Int.MAX_VALUE)
                            } else {
                                index.locate(request.query, limit = limit + 1)
                            }
                        } else {
                            if (limit == Int.MAX_VALUE) {
                                index.searchMulti(names, limit = Int.MAX_VALUE)
                            } else {
                                index.searchMulti(names, limit = limit + 1)
                            }
                        }
                    val hitLimitTruncated = limit < Int.MAX_VALUE && probed.size > limit
                    SearchStage(
                        indexDir = indexDir,
                        hits = if (hitLimitTruncated) probed.take(limit) else probed,
                        stats = index.stats(indexDir, cacheHit = true),
                        truncated = hitLimitTruncated || expansion?.truncated == true,
                        expandedNameCount = expansion?.totalMatches,
                        expandedNamesTruncated = expansion?.truncated == true,
                    )
                }
            }
        }
        val hits = enrichHits(stage.indexDir, stage.hits, request.sourceBoundaryRoots)
        return SearchResult(
            hits = hits,
            stats = stage.stats,
            hitCount = hits.size,
            hitsTruncated = stage.truncated,
            expandedNameCount = stage.expandedNameCount,
            expandedNamesTruncated = stage.expandedNamesTruncated,
        )
    }

    fun searchMulti(request: SearchMultiRequest): SearchMultiResult {
        require(request.queries.isNotEmpty()) { "queries must not be empty" }
        require(request.queries.all { it.isNotBlank() }) { "queries must not contain blank entries" }
        require(request.limit == null || request.limit >= 0) { "limit must be non-negative" }
        require(request.perQueryLimit == null || request.perQueryLimit >= 0) {
            "perQueryLimit must be non-negative"
        }
        val stage = cacheLock.readLock().withLock {
            val index = loadForSearch(request.projectDirectory, request.tokenMode)
                ?: throw IllegalArgumentException(
                    "No dependency-sources index found for this project/tokenMode. " +
                        "Call gradle_index_dependency_sources first.",
                )
            val indexDir = resolveIndexDir(request.projectDirectory, index.tokenMode)
            when (val limit = request.limit ?: DEFAULT_SEARCH_HIT_LIMIT) {
                0 -> {
                    for (query in request.queries.distinct()) {
                        index.locate(query, limit = 0)
                    }
                    SearchStage(
                        indexDir = indexDir,
                        hits = emptyList(),
                        stats = index.stats(indexDir, cacheHit = true),
                        truncated = request.queries.any { index.postingCount(it) > 0 } ||
                            perQueryHitsTruncated(index, request.queries, request.perQueryLimit),
                    )
                }
                else -> {
                    val probed =
                        if (limit == Int.MAX_VALUE) {
                            index.searchMulti(
                                request.queries,
                                limit = Int.MAX_VALUE,
                                perQueryLimit = request.perQueryLimit,
                            )
                        } else {
                            index.searchMulti(
                                request.queries,
                                limit = limit + 1,
                                perQueryLimit = request.perQueryLimit,
                            )
                        }
                    val truncated = limit < Int.MAX_VALUE && probed.size > limit
                    SearchStage(
                        indexDir = indexDir,
                        hits = if (truncated) probed.take(limit) else probed,
                        stats = index.stats(indexDir, cacheHit = true),
                        truncated = truncated ||
                            perQueryHitsTruncated(index, request.queries, request.perQueryLimit),
                    )
                }
            }
        }
        val hits = enrichHits(stage.indexDir, stage.hits, request.sourceBoundaryRoots)
        return SearchMultiResult(
            hits = hits,
            stats = stage.stats,
            hitCount = hits.size,
            hitsTruncated = stage.truncated,
        )
    }

    private fun perQueryHitsTruncated(
        index: NameLocateIndex,
        queries: List<String>,
        perQueryLimit: Int?,
    ): Boolean =
        when (perQueryLimit) {
            null -> false
            0 -> queries.any { index.postingCount(it) > 0 }
            Int.MAX_VALUE -> false
            else -> queries.any { index.postingCount(it) > perQueryLimit }
        }

    private fun loadForSearch(
        projectDirectory: File,
        tokenMode: TokenMode?,
    ): NameLocateIndex? {
        val modes = if (tokenMode != null) listOf(tokenMode) else listOf(TokenMode.ALL, TokenMode.IDENTS)
        var staleFormatError: UnsupportedIndexFormatException? = null
        for (mode in modes) {
            val indexDir = resolveIndexDir(projectDirectory, mode)
            val key = cacheKey(projectDirectory, mode, indexDir)
            memory[key]?.let { return it }
            val loaded =
                try {
                    NameLocateIndex.tryLoad(
                        directory = indexDir,
                        expectedFingerprint = null,
                        expectedTokenMode = mode,
                    )
                } catch (error: UnsupportedIndexFormatException) {
                    // Explicit mode: fail fast. Unspecified mode: try the next candidate
                    // (e.g. stale v2 ALL must not hide a valid v3 IDENTS index).
                    if (tokenMode != null) throw error
                    staleFormatError = error
                    continue
                } ?: continue
            // Two readers may race to load the same key: keep the winner and
            // unmap only the instance we created, which was never published.
            val cached = memory.putIfAbsent(key, loaded)
            if (cached != null) {
                loaded.close()
                return cached
            }
            return loaded
        }
        if (staleFormatError != null) throw staleFormatError
        return null
    }

    override fun close() {
        cacheLock.writeLock().withLock {
            memory.values.forEach { runCatching { it.close() } }
            memory.clear()
        }
        jarEntries.clear()
    }

    private class SearchStage(
        val indexDir: File,
        val hits: List<LocateHit>,
        val stats: IndexStats,
        val truncated: Boolean,
        val expandedNameCount: Int? = null,
        val expandedNamesTruncated: Boolean = false,
    )

    private fun enrichHits(
        indexDir: File,
        hits: List<LocateHit>,
        allowedRoots: List<File>,
    ): List<LocateHit> {
        if (hits.isEmpty()) return hits
        val roots = IndexSourceRoots.load(indexDir, allowedRoots)
        if (roots.isEmpty()) return hits
        return hits.map { hit ->
            if (hit.sourceRoot != null) return@map hit
            when (val resolved = IndexSourceRoots.resolve(roots, hit.gav, hit.path, jarEntries)) {
                is SourceRootResolution.Found -> hit.copy(sourceRoot = resolved.root.absolutePath)
                SourceRootResolution.Missing, SourceRootResolution.Ambiguous -> hit
            }
        }
    }

    private fun cacheKey(projectDirectory: File, tokenMode: TokenMode, indexDir: File): String =
        projectDirectory.canonicalFile.absolutePath + "|" + tokenMode.wireName() + "|" +
            indexDir.canonicalFile.absolutePath

    companion object {
        /**
         * Server-side hit cap applied when `limit` is omitted so broad queries
         * cannot produce unbounded responses. `Int.MAX_VALUE` opts out.
         */
        const val DEFAULT_SEARCH_HIT_LIMIT: Int = 500
        private const val STALE_MEMBER_SHARD_AGE_MS: Long = 7 * 24 * 60 * 60 * 1000L
    }
}
