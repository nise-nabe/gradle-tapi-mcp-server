package com.example.gradle.mcp.dependency.mcp

import com.example.gradle.mcp.protocol.booleanProperty
import com.example.gradle.mcp.protocol.integerProperty
import com.example.gradle.mcp.protocol.nullableIntegerProperty
import com.example.gradle.mcp.protocol.objectArrayProperty
import com.example.gradle.mcp.protocol.objectSchema
import com.example.gradle.mcp.protocol.stringArrayProperty
import com.example.gradle.mcp.protocol.stringProperty

data class DependencySourceToolSpec(
    val name: String,
    val description: String,
    val schema: Map<String, Any>,
)

object DependencySourceToolCatalog {
    const val INDEX_TOOL: String = "gradle_index_dependency_sources"
    const val INDEX_STATUS_TOOL: String = "gradle_get_dependency_sources_index_status"
    const val SEARCH_TOOL: String = "gradle_search_dependency_sources"
    const val SEARCH_MULTI_TOOL: String = "gradle_search_dependency_sources_multi"
    const val READ_TOOL: String = "gradle_read_dependency_source"

    const val INDEX_DESCRIPTION: String =
        "Index dependency sources. background→indexId; foreground detaches ~45s. " +
            "Idea (projectPath) or artifacts[]/sourcePaths[]. Prefer idents on large repos."

    const val INDEX_STATUS_DESCRIPTION: String =
        "Poll dependency-sources index job by indexId."

    const val SEARCH_DESCRIPTION: String =
        "Simple-name locate in dependency sources (exact, prefix, or contains). Requires prior index for tokenMode."

    const val SEARCH_MULTI_DESCRIPTION: String =
        "Multi-name OR locate; dedup hits and tag matchedQueries. Requires prior index."

    const val READ_DESCRIPTION: String =
        "Read UTF-8 snippet from sources jar/dir. Need gav|GAV + path. " +
            "line+contextLines=10; omit line → maxLines=200."

    fun specs(): List<DependencySourceToolSpec> =
        listOf(
            DependencySourceToolSpec(INDEX_TOOL, INDEX_DESCRIPTION, indexSchema()),
            DependencySourceToolSpec(INDEX_STATUS_TOOL, INDEX_STATUS_DESCRIPTION, indexStatusSchema()),
            DependencySourceToolSpec(SEARCH_TOOL, SEARCH_DESCRIPTION, searchSchema()),
            DependencySourceToolSpec(SEARCH_MULTI_TOOL, SEARCH_MULTI_DESCRIPTION, searchMultiSchema()),
            DependencySourceToolSpec(READ_TOOL, READ_DESCRIPTION, readSchema()),
        )

    fun indexSchema(): Map<String, Any> =
        objectSchema(
            properties = mapOf(
                "projectDirectory" to stringProperty("Project root; omit for GRADLE_PROJECT_DIR."),
                "tokenMode" to stringProperty("all (default) or idents."),
                "projectPath" to stringProperty("Idea only: scope subtree (e.g. :worker)."),
                "artifacts" to objectArrayProperty(
                    description = "GAVs; skips Idea keep-set.",
                    itemProperties = mapOf(
                        "group" to stringProperty("Group"),
                        "name" to stringProperty("Name"),
                        "version" to stringProperty("Version"),
                    ),
                    required = listOf("group", "name", "version"),
                ),
                "sourcePaths" to objectArrayProperty(
                    description = "Local trees/jars inside the project or Gradle user home.",
                    itemProperties = mapOf(
                        "path" to stringProperty("Directory, jar, or zip"),
                        "group" to stringProperty("Group label"),
                        "name" to stringProperty("Name label"),
                        "version" to stringProperty("Version label"),
                    ),
                    required = listOf("path"),
                ),
                "downloadSources" to booleanProperty(
                    "Fetch missing artifacts[] jars (default false).",
                ),
                "sourcesRepositories" to stringArrayProperty(
                    description = "Maven bases for downloadSources (omit=Central).",
                ),
                "gradleUserHome" to stringProperty("Cache home; else connected."),
                "forceReindex" to booleanProperty("Rebuild on hit."),
                "background" to booleanProperty("Return indexId immediately (default false)."),
            ),
        )

    fun indexStatusSchema(): Map<String, Any> =
        objectSchema(
            properties = mapOf(
                "indexId" to stringProperty("Job id from gradle_index_dependency_sources."),
            ),
            required = listOf("indexId"),
        )

    fun searchSchema(): Map<String, Any> =
        objectSchema(
            properties = mapOf(
                "projectDirectory" to stringProperty("Project root; omit for default/GRADLE_PROJECT_DIR."),
                "query" to stringProperty("Simple name or substring to locate"),
                "matchMode" to stringProperty("exact (default), prefix, or contains."),
                "caseSensitive" to booleanProperty("Case-sensitive matching (default true)."),
                "maxExpandedNames" to nullableIntegerProperty(
                    "Cap for prefix/contains dictionary expansion; default 100, 0=empty, max int=unlimited.",
                ),
                "tokenMode" to stringProperty("Must match an index (all|idents). Prefer all."),
                "limit" to nullableIntegerProperty("Max hits; default 500, 0=empty, max int=unlimited."),
            ),
            required = listOf("query"),
        )

    fun searchMultiSchema(): Map<String, Any> =
        objectSchema(
            properties = mapOf(
                "projectDirectory" to stringProperty("Project root; omit for default/GRADLE_PROJECT_DIR."),
                "queries" to stringArrayProperty(
                    description = "Non-empty simple names (OR).",
                    minItems = 1,
                    itemMinLength = 1,
                ),
                "tokenMode" to stringProperty("Must match an index (all|idents). Prefer all."),
                "limit" to nullableIntegerProperty(
                    "Overall max after merge/sort; default 500, 0=empty, max int=unlimited.",
                ),
                "perQueryLimit" to nullableIntegerProperty(
                    "Per-query cap; omit/null=unlimited, 0=empty. Alias: per_query_limit.",
                ),
            ),
            required = listOf("queries"),
        )

    fun readSchema(): Map<String, Any> =
        objectSchema(
            properties = mapOf(
                "projectDirectory" to stringProperty("Project root; omit for default/GRADLE_PROJECT_DIR."),
                "gav" to stringProperty("Required unless group+name+version: group:name:version."),
                "group" to stringProperty("With name+version when gav omitted."),
                "name" to stringProperty("With group+version when gav omitted."),
                "version" to stringProperty("With group+name when gav omitted."),
                "path" to stringProperty("Path inside sources jar/tree (from search hit)."),
                "line" to integerProperty("Optional 1-based anchor; must be within file."),
                "contextLines" to integerProperty("Lines before/after line (default 10, max 100)."),
                "maxLines" to integerProperty("Whole-file cap when line omitted (default 200, max 2000)."),
                "sourceRoot" to stringProperty("Jar/zip/dir/file override; must stay within the project or Gradle user home."),
                "tokenMode" to stringProperty("Index mode for roots lookup (all|idents)."),
                "gradleUserHome" to stringProperty("Cache home for *-sources.jar; else connected."),
            ),
            required = listOf("path"),
        )
}