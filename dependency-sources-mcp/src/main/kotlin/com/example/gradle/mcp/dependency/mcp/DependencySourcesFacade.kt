package com.example.gradle.mcp.dependency.mcp

import com.example.gradle.mcp.dependency.DependencyArtifactRef
import com.example.gradle.mcp.dependency.DependencyIndexStore
import com.example.gradle.mcp.dependency.DependencySourceReader
import com.example.gradle.mcp.dependency.IdeaProjectPathScope
import com.example.gradle.mcp.dependency.IndexSourceRoots
import com.example.gradle.mcp.dependency.SourceRootResolution
import com.example.gradle.mcp.dependency.IndexRequest
import com.example.gradle.mcp.dependency.MavenCentralSourcesJarFetcher
import com.example.gradle.mcp.dependency.NameMatchMode
import com.example.gradle.mcp.dependency.ReadSourceRequest
import com.example.gradle.mcp.dependency.SearchMultiRequest
import com.example.gradle.mcp.dependency.SearchRequest
import com.example.gradle.mcp.dependency.SourceAccessBoundary
import com.example.gradle.mcp.dependency.SourcePathRef
import com.example.gradle.mcp.dependency.SourcesJarCacheLayout
import com.example.gradle.mcp.dependency.SourcesJarFetcher
import com.example.gradle.mcp.dependency.TokenMode
import com.example.gradle.mcp.protocol.optionalBoolean
import com.example.gradle.mcp.protocol.optionalNonNegativeInt
import com.example.gradle.mcp.protocol.optionalNonNegativeIntWithAlias
import com.example.gradle.mcp.protocol.optionalPositiveInt
import com.example.gradle.mcp.protocol.optionalString
import com.example.gradle.mcp.protocol.requiredString
import com.example.gradle.mcp.protocol.requiredStringList
import org.gradle.tooling.model.idea.IdeaProject
import java.io.File
import java.io.IOException

class DependencySourcesFacade(
    private val store: DependencyIndexStore = DependencyIndexStore(),
    private val sourcesJarFetcher: SourcesJarFetcher = MavenCentralSourcesJarFetcher,
    private val indexJobs: DependencySourcesIndexJobs = DependencySourcesIndexJobs(),
) : AutoCloseable {

    override fun close() {
        runCatching { indexJobs.shutdown() }
        runCatching { store.close() }
    }

    fun index(args: Map<String, Any>, access: DependencySourcesGradleAccess): Map<String, Any?> {
        rejectIndexDirOverride(args)
        val projectDirectory = access.resolveProjectDirectory(args)
        val tokenMode = TokenMode.parse(args.optionalString("tokenMode"))
        val artifacts = parseArtifacts(args["artifacts"])
        val sourcePaths = parseSourcePaths(args["sourcePaths"])
        val projectPath = validateProjectPathArg(
            raw = args.optionalString("projectPath"),
            hasExplicitKeepSet = artifacts.isNotEmpty() || sourcePaths.isNotEmpty(),
        )
        val sourcesRepositories = parseSourcesRepositories(args["sourcesRepositories"])
        val boundaryRoots = sourceBoundaryRoots(projectDirectory, access)
        sourcePaths.forEach { ref ->
            SourceAccessBoundary.requireWithin(ref.path, boundaryRoots, "sourcePaths entry")
        }
        val forceReindex = args.optionalBoolean("forceReindex", default = false)
        val downloadSources = args.optionalBoolean("downloadSources", default = false)
        val background = args.optionalBoolean("background", default = false)
        val needsConnection = artifacts.isEmpty() && sourcePaths.isEmpty()
        val gradleUserHome = resolveGradleUserHome(
            explicit = args.optionalString("gradleUserHome")?.let(::File),
            projectDirectory = projectDirectory,
            access = access,
            needsArtifactsLookup = artifacts.isNotEmpty(),
        )

        val request = IndexRequest(
            projectDirectory = projectDirectory,
            tokenMode = tokenMode,
            artifacts = artifacts,
            sourcePaths = sourcePaths,
            projectPath = projectPath,
            forceReindex = forceReindex,
            gradleUserHome = gradleUserHome,
            downloadSources = downloadSources,
            sourcesRepositories = sourcesRepositories,
            // Explicit repos win; otherwise honor constructor injection (tests / Central default).
            sourcesJarFetcher = if (sourcesRepositories.isEmpty()) sourcesJarFetcher else null,
        )

        val job =
            indexJobs.start(
                projectDirectory = projectDirectory,
                tokenMode = tokenMode.wireName(),
                projectPath = projectPath,
                ownerKey = access.indexJobOwner(),
            ) { job ->
                indexSync(
                    request = request,
                    needsConnection = needsConnection,
                    access = access,
                    jobHint = job,
                )
            }

        return if (background) {
            indexJobs.acceptedBackgroundResponse(job)
        } else {
            indexJobs.awaitOrDetach(job)
        }
    }

    /**
     * Fail fast before scheduling a background job so malformed `projectPath` / keep-set
     * conflicts return `INVALID_ARGUMENT` on the index call itself (not only on status poll).
     */
    private fun validateProjectPathArg(raw: String?, hasExplicitKeepSet: Boolean): String? {
        val normalized = IdeaProjectPathScope.normalizeOrNull(raw)
        if (normalized != null && hasExplicitKeepSet) {
            throw IllegalArgumentException(
                "projectPath applies only to the Idea keep-set. " +
                    "Omit artifacts[] / sourcePaths[] when scoping with projectPath, " +
                    "or omit projectPath when using an explicit keep-set.",
            )
        }
        return normalized
    }

    fun indexStatus(args: Map<String, Any>, access: DependencySourcesGradleAccess): Map<String, Any?> {
        val indexId = args.requiredString("indexId")
        val job = indexJobs.get(indexId)
            ?: throw IllegalArgumentException("Index job not found: $indexId")
        val callerOwner = access.indexJobOwner()
        val owned = callerOwner != null && job.ownerKey != null && callerOwner == job.ownerKey
        if (!owned) {
            try {
                access.requireIndexVisible(job.projectDirectory)
            } catch (error: Exception) {
                // Same response as an unknown id: the job's existence and project
                // must not leak across session boundaries.
                throw IllegalArgumentException("Index job not found: $indexId")
            }
        }
        return job.statusResponse()
    }

    private fun indexSync(
        request: IndexRequest,
        needsConnection: Boolean,
        access: DependencySourcesGradleAccess,
        jobHint: IndexJob? = null,
    ): Map<String, Any?> {
        jobHint?.markPhase("resolving_keep_set")
        // The Idea model fetch must serialize with builds sharing the
        // connection, so it stays under the project lock. Member extraction
        // walks the detached model and runs unlocked, as do corpus lex /
        // disk write, so unrelated lifecycle operations are not blocked.
        val keepSet = if (needsConnection) {
            val ideaProject = access.withNoActiveBuild(request.projectDirectory) {
                access.withConnection(request.projectDirectory) { connection ->
                    connection.getModel(IdeaProject::class.java)
                }
            }
            store.resolveKeepSet(request, ideaProject)
        } else {
            store.resolveKeepSet(request, connection = null)
        }
        jobHint?.markPhase("indexing", members = keepSet.members.size)
        val result = store.index(request, keepSet)

        val stats = result.stats
        val response = linkedMapOf(
            "cacheHit" to stats.cacheHit,
            "formatVersion" to stats.formatVersion,
            "tokenMode" to stats.tokenMode.wireName(),
            "keepSetMode" to stats.keepSetMode,
            "indexDir" to stats.indexDir.absolutePath,
            "fingerprint" to stats.fingerprint,
            "docCount" to stats.docCount,
            "nameCount" to stats.nameCount,
            "occurrenceCount" to stats.occurrenceCount,
            "memberCount" to result.memberCount,
            "downloadedSources" to keepSet.downloadedGavs,
            "projectPath" to request.projectPath,
        )
        if (result.reusedMemberCount != null) {
            response["reusedMemberCount"] = result.reusedMemberCount
        }
        return response
    }

    fun search(args: Map<String, Any>, access: DependencySourcesGradleAccess): Map<String, Any?> {
        rejectIndexDirOverride(args)
        val projectDirectory = access.resolveProjectDirectory(args)
        val query = args.requiredString("query")
        val tokenMode = args.optionalString("tokenMode")?.let(TokenMode::parse)
        val limit = args.optionalNonNegativeInt("limit")
        val matchMode = NameMatchMode.parse(args.optionalString("matchMode"))
        val caseSensitive = args.optionalBoolean("caseSensitive", default = true)
        val maxExpandedNames = args.optionalNonNegativeInt("maxExpandedNames")
            ?: com.example.gradle.mcp.dependency.DEFAULT_MAX_EXPANDED_NAMES

        val result = store.search(
            SearchRequest(
                projectDirectory = projectDirectory,
                query = query,
                tokenMode = tokenMode,
                limit = limit,
                matchMode = matchMode,
                caseSensitive = caseSensitive,
                maxExpandedNames = maxExpandedNames,
                sourceBoundaryRoots = sourceBoundaryRoots(projectDirectory, access),
            ),
        )
        return searchResponse(
            query = query,
            result = result,
            matchMode = matchMode,
            includeMatchedQueries = matchMode != NameMatchMode.EXACT || !caseSensitive,
        )
    }

    fun searchMulti(args: Map<String, Any>, access: DependencySourcesGradleAccess): Map<String, Any?> {
        rejectIndexDirOverride(args)
        val projectDirectory = access.resolveProjectDirectory(args)
        val queries = args.requiredStringList("queries")
        val tokenMode = args.optionalString("tokenMode")?.let(TokenMode::parse)
        val limit = args.optionalNonNegativeInt("limit")
        val perQueryLimit = args.optionalNonNegativeIntWithAlias("perQueryLimit", "per_query_limit")

        val result = store.searchMulti(
            SearchMultiRequest(
                projectDirectory = projectDirectory,
                queries = queries,
                tokenMode = tokenMode,
                limit = limit,
                perQueryLimit = perQueryLimit,
                sourceBoundaryRoots = sourceBoundaryRoots(projectDirectory, access),
            ),
        )
        return searchMultiResponse(queries = queries, result = result)
    }

    fun read(args: Map<String, Any>, access: DependencySourcesGradleAccess): Map<String, Any?> {
        rejectIndexDirOverride(args)
        val artifact = parseReadArtifact(args)
        val path = args.requiredString("path")
        val line = args.optionalPositiveInt("line")
        val contextLines = args.optionalNonNegativeInt("contextLines")
            ?: ReadSourceRequest.DEFAULT_CONTEXT_LINES
        val maxLines = args.optionalPositiveInt(
            "maxLines",
        ) ?: ReadSourceRequest.DEFAULT_MAX_LINES
        val projectDirectory = access.resolveProjectDirectory(args)
        val boundaryRoots = sourceBoundaryRoots(projectDirectory, access)
        val explicitSourceRoot = args.optionalString("sourceRoot")?.let(::File)
        val gradleUserHome = resolveGradleUserHome(
            explicit = args.optionalString("gradleUserHome")?.let(::File),
            projectDirectory = projectDirectory,
            access = access,
            needsArtifactsLookup = explicitSourceRoot == null,
        )
        var sourceRoot = explicitSourceRoot
        if (sourceRoot != null) {
            SourceAccessBoundary.requireWithin(sourceRoot, boundaryRoots, "sourceRoot")
        } else {
            val tokenMode = args.optionalString("tokenMode")?.let(TokenMode::parse)
            sourceRoot = resolveIndexedSourceRoot(
                projectDirectory = projectDirectory,
                artifact = artifact,
                path = path,
                tokenMode = tokenMode,
                boundaryRoots = boundaryRoots,
            )
        }

        val result = DependencySourceReader.read(
            ReadSourceRequest(
                artifact = artifact,
                path = path,
                line = line,
                contextLines = contextLines,
                maxLines = maxLines,
                sourceRoot = sourceRoot,
                gradleUserHome = gradleUserHome,
                sourcesJarCacheDir = SourcesJarCacheLayout.defaultDir(projectDirectory),
            ),
        )
        return linkedMapOf(
            "gav" to result.gav,
            "path" to result.path,
            "sourceRoot" to result.sourceRoot,
            "startLine" to result.startLine,
            "endLine" to result.endLine,
            "lineCount" to result.lineCount,
            "truncated" to result.truncated,
            "snippet" to result.snippet,
        )
    }

    private fun parseReadArtifact(args: Map<String, Any>): DependencyArtifactRef {
        val gav = args.optionalString("gav")
        if (gav != null) {
            if (args.containsKey("group") || args.containsKey("name") || args.containsKey("version")) {
                throw IllegalArgumentException("Provide either gav or group/name/version, not both")
            }
            return DependencySourceReader.parseGav(gav)
        }
        val group = args.optionalString("group")
        val name = args.optionalString("name")
        val version = args.optionalString("version")
        if (group == null || name == null || version == null) {
            throw IllegalArgumentException(
                "Missing artifact coordinates: provide gav or group+name+version",
            )
        }
        return DependencyArtifactRef(group = group, name = name, version = version).also { it.validate() }
    }

    private fun searchResponse(
        query: String,
        result: com.example.gradle.mcp.dependency.SearchResult,
        matchMode: NameMatchMode,
        includeMatchedQueries: Boolean,
    ): Map<String, Any?> {
        val stats = result.stats
        val response = linkedMapOf(
            "query" to query,
            "matchMode" to matchMode.wireName(),
            "tokenMode" to stats.tokenMode.wireName(),
            "formatVersion" to stats.formatVersion,
            "indexDir" to stats.indexDir.absolutePath,
            "hitCount" to result.hitCount,
            "hitsTruncated" to result.hitsTruncated,
            "docCount" to stats.docCount,
            "nameCount" to stats.nameCount,
            "hits" to result.hits.map { hit -> hitToMap(hit, includeMatchedQueries) },
        )
        if (result.expandedNameCount != null) {
            response["expandedNameCount"] = result.expandedNameCount
            response["expandedNamesTruncated"] = result.expandedNamesTruncated
        }
        return response
    }

    private fun searchMultiResponse(
        queries: List<String>,
        result: com.example.gradle.mcp.dependency.SearchMultiResult,
    ): Map<String, Any?> {
        val stats = result.stats
        return linkedMapOf(
            "queries" to queries,
            "tokenMode" to stats.tokenMode.wireName(),
            "formatVersion" to stats.formatVersion,
            "indexDir" to stats.indexDir.absolutePath,
            "hitCount" to result.hitCount,
            "hitsTruncated" to result.hitsTruncated,
            "docCount" to stats.docCount,
            "nameCount" to stats.nameCount,
            "hits" to result.hits.map { hit -> hitToMap(hit, includeMatchedQueries = true) },
        )
    }

    private fun hitToMap(hit: com.example.gradle.mcp.dependency.LocateHit, includeMatchedQueries: Boolean): Map<String, Any?> {
        val map = linkedMapOf<String, Any?>(
            "gav" to hit.gav,
            "path" to hit.path,
            "line" to hit.line,
            "column" to hit.column,
        )
        if (hit.sourceRoot != null) {
            map["sourceRoot"] = hit.sourceRoot
        }
        if (includeMatchedQueries && hit.matchedQueries.isNotEmpty()) {
            map["matchedQueries"] = hit.matchedQueries
        }
        return map
    }

    /**
     * Index directories are server-managed under
     * `<project>/.gradle/mcp-dependency-sources/<tokenMode>/`; a client-chosen
     * directory could point reads/writes at arbitrary host paths.
     */
    private fun rejectIndexDirOverride(args: Map<String, Any>) {
        if (args.containsKey("indexDir")) {
            throw IllegalArgumentException(
                "indexDir is not supported; indexes are stored under " +
                    "<project>/.gradle/mcp-dependency-sources/<tokenMode>/.",
            )
        }
    }

    /**
     * Boundary roots for client-supplied source paths: the connected project
     * directory and the Gradle user home reported by the Tooling API. An
     * explicit `gradleUserHome` argument is accepted only when it resolves to
     * that same cache home, so it must not widen this boundary.
     */
    private fun sourceBoundaryRoots(
        projectDirectory: File,
        access: DependencySourcesGradleAccess,
    ): List<File> =
        SourceAccessBoundary.roots(projectDirectory, access.gradleUserHome(projectDirectory))

    private fun resolveGradleUserHome(
        explicit: File?,
        projectDirectory: File?,
        access: DependencySourcesGradleAccess,
        needsArtifactsLookup: Boolean,
    ): File? {
        val connected = projectDirectory?.let(access::gradleUserHome)
        if (explicit != null) {
            if (!explicit.isAbsolute) {
                throw IllegalArgumentException(
                    "gradleUserHome must be an absolute path and resolve to the connected project's Gradle user home",
                )
            }
            if (connected == null) {
                throw IllegalArgumentException(
                    "gradleUserHome requires a connected project with a known Gradle user home; " +
                        "omit it or connect the project first",
                )
            }
            if (!sameCanonicalFile(explicit, connected)) {
                throw IllegalArgumentException(
                    "gradleUserHome must resolve to the connected project's Gradle user home; " +
                        "omit it or reconnect the project with the desired cache home",
                )
            }
            return connected
        }
        if (!needsArtifactsLookup) return null
        return connected
    }

    private fun sameCanonicalFile(left: File, right: File): Boolean =
        canonicalOrNull(left) != null && canonicalOrNull(left) == canonicalOrNull(right)

    private fun canonicalOrNull(file: File): File? =
        try {
            file.canonicalFile
        } catch (error: IOException) {
            null
        }

    private fun parseArtifacts(raw: Any?): List<DependencyArtifactRef> {
        if (raw == null) return emptyList()
        val list = raw as? List<*>
            ?: throw IllegalArgumentException("artifacts must be an array of objects")
        return list.mapIndexed { index, item ->
            val map = item as? Map<*, *>
                ?: throw IllegalArgumentException("artifacts[$index] must be an object")
            DependencyArtifactRef(
                group = map.requiredMapString("group", "artifacts[$index]"),
                name = map.requiredMapString("name", "artifacts[$index]"),
                version = map.requiredMapString("version", "artifacts[$index]"),
            )
        }
    }

    private fun parseSourcePaths(raw: Any?): List<SourcePathRef> {
        if (raw == null) return emptyList()
        val list = raw as? List<*>
            ?: throw IllegalArgumentException("sourcePaths must be an array of objects")
        return list.mapIndexed { index, item ->
            val map = item as? Map<*, *>
                ?: throw IllegalArgumentException("sourcePaths[$index] must be an object")
            SourcePathRef(
                path = File(map.requiredMapString("path", "sourcePaths[$index]")),
                group = map.mapString("group"),
                name = map.mapString("name"),
                version = map.mapString("version"),
            )
        }
    }

    private fun parseSourcesRepositories(raw: Any?): List<String> {
        if (raw == null) return emptyList()
        val list = raw as? List<*>
            ?: throw IllegalArgumentException("sourcesRepositories must be an array of strings")
        if (list.isEmpty()) {
            throw IllegalArgumentException("sourcesRepositories must not be empty when provided")
        }
        return list.mapIndexed { index, item ->
            val value = item as? String
            if (value == null || value.isBlank()) {
                throw IllegalArgumentException(
                    "sourcesRepositories[$index] must be a non-blank string",
                )
            }
            value
        }
    }

    private fun resolveIndexedSourceRoot(
        projectDirectory: File,
        artifact: DependencyArtifactRef,
        path: String,
        tokenMode: TokenMode?,
        boundaryRoots: List<File>,
    ): File? {
        val modes = if (tokenMode != null) {
            listOf(tokenMode)
        } else {
            listOf(TokenMode.ALL, TokenMode.IDENTS)
        }
        var sawAmbiguous = false
        for (mode in modes) {
            val dir = store.resolveIndexDir(projectDirectory, mode)
            val roots = IndexSourceRoots.load(dir, allowedRoots = boundaryRoots)
            when (val resolved = IndexSourceRoots.resolve(roots, artifact.gav(), path)) {
                is SourceRootResolution.Found -> return resolved.root
                SourceRootResolution.Ambiguous -> sawAmbiguous = true
                SourceRootResolution.Missing -> Unit
            }
        }
        if (sawAmbiguous) {
            throw IllegalArgumentException(
                "Multiple indexed source roots contain path '$path' for ${artifact.gav()}. " +
                    "Pass sourceRoot explicitly to disambiguate.",
            )
        }
        return null
    }
}

private fun Map<*, *>.mapString(key: String): String? =
    (this[key] as? String)?.takeIf { it.isNotBlank() }

private fun Map<*, *>.requiredMapString(key: String, context: String): String {
    val value = mapString(key)
    if (value != null) return value
    throw IllegalArgumentException("$context.$key must be a non-blank string")
}