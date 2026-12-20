package com.example.gradle.mcp.dependency

import java.io.File
import java.util.zip.ZipFile

data class KeepSetMember(
    val gav: String,
    val sourceRoot: File,
    val fingerprintFile: File = sourceRoot,
)

data class SourceDocument(
    val gav: String,
    val path: String,
    val text: String,
)

object SourcesJarCorpus {
    private val sourceExtensions = setOf("java", "kt", "kts")

    /**
     * A downloaded sources jar is compressed, so its entries expand well past
     * the download cap; pathological archives (or generated mega-files) must
     * not exhaust server memory during indexing. Oversized entries are
     * skipped and indexing stops once a member's uncompressed total exceeds
     * [MAX_MEMBER_UNCOMPRESSED_BYTES].
     */
    internal const val MAX_SOURCE_FILE_BYTES = 2L * 1024 * 1024
    private const val MAX_MEMBER_UNCOMPRESSED_BYTES = 256L * 1024 * 1024

    fun isSourceFile(name: String): Boolean {
        val ext = name.substringAfterLast('.', missingDelimiterValue = "").lowercase()
        return ext in sourceExtensions
    }

    fun load(member: KeepSetMember): List<SourceDocument> =
        buildList { forEachDocument(member, ::add) }

    fun forEachDocument(member: KeepSetMember, consume: (SourceDocument) -> Unit) {
        val root = member.sourceRoot
        when {
            root.isDirectory -> SourceTreeCorpus.forEachDocument(member, consume)
            root.isFile && (root.extensionEquals("jar") || root.extensionEquals("zip")) ->
                forEachZipEntry(member, consume)
            root.isFile && isSourceFile(root.name) ->
                consume(
                    SourceDocument(
                        gav = member.gav,
                        path = root.name,
                        text = root.readText(Charsets.UTF_8),
                    ),
                )
        }
    }

    private fun forEachZipEntry(member: KeepSetMember, consume: (SourceDocument) -> Unit) {
        ZipFile(member.sourceRoot).use { zip ->
            var totalBytes = 0L
            val entries = zip.entries()
            while (entries.hasMoreElements()) {
                val entry = entries.nextElement()
                if (entry.isDirectory || !isSourceFile(entry.name)) {
                    continue
                }
                if (entry.size > MAX_SOURCE_FILE_BYTES) {
                    System.err.println(
                        "Skipping ${logSafe(entry.name)} in ${member.sourceRoot.name}: exceeds the per-file corpus limit",
                    )
                    continue
                }
                // Read at most the cap plus one byte: unknown-size entries
                // must not expand into memory without bound either.
                val rawBytes = zip.getInputStream(entry).use {
                    it.readNBytes(MAX_SOURCE_FILE_BYTES.toInt() + 1)
                }
                if (rawBytes.size.toLong() > MAX_SOURCE_FILE_BYTES) {
                    System.err.println(
                        "Skipping ${logSafe(entry.name)} in ${member.sourceRoot.name}: exceeds the per-file corpus limit",
                    )
                    continue
                }
                if (totalBytes + rawBytes.size > MAX_MEMBER_UNCOMPRESSED_BYTES) {
                    System.err.println(
                        "Stopping corpus extraction for ${member.sourceRoot.name}: " +
                            "uncompressed sources exceed the member corpus limit",
                    )
                    break
                }
                totalBytes += rawBytes.size
                consume(
                    SourceDocument(
                        gav = member.gav,
                        path = entry.name.trimStart('/'),
                        text = String(rawBytes, Charsets.UTF_8),
                    ),
                )
            }
        }
    }

    /** Zip entry names are attacker-controlled; strip control characters before logging. */
    internal fun logSafe(name: String): String =
        name.replace(Regex("[\\u0000-\\u001f\\u007f]"), "?")

    private fun File.extensionEquals(ext: String): Boolean =
        name.endsWith(".$ext", ignoreCase = true)
}

object SourceTreeCorpus {
    fun load(member: KeepSetMember): List<SourceDocument> =
        buildList { forEachDocument(member, ::add) }

    fun forEachDocument(member: KeepSetMember, consume: (SourceDocument) -> Unit) {
        val root = member.sourceRoot
        if (!root.isDirectory) {
            return
        }
        val rootPath = root.toPath()
        root.walkTopDown()
            .filter { it.isFile && SourcesJarCorpus.isSourceFile(it.name) }
            .forEach { file ->
                if (file.length() > SourcesJarCorpus.MAX_SOURCE_FILE_BYTES) {
                    System.err.println(
                        "Skipping ${SourcesJarCorpus.logSafe(file.name)}: exceeds the per-file corpus limit",
                    )
                    return@forEach
                }
                val relative = rootPath.relativize(file.toPath()).toString().replace('\\', '/')
                consume(
                    SourceDocument(
                        gav = member.gav,
                        path = relative,
                        text = file.readText(Charsets.UTF_8),
                    ),
                )
            }
    }
}