package com.example.gradle.mcp.dependency

import java.io.File
import java.io.IOException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes

/**
 * Deletes cache-owned trees without treating a symlinked directory as a tree.
 * Cache contents can be influenced by project files, so recursive deletion must
 * remove the link itself rather than descend into its target.
 */
internal fun deleteRecursivelyWithoutFollowingSymlinks(root: File) {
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

/** Best-effort variant for cache cleanup paths that must not fail the caller. */
internal fun deleteRecursivelyWithoutFollowingSymlinksBestEffort(root: File) {
    try {
        deleteRecursivelyWithoutFollowingSymlinks(root)
    } catch (_: IOException) {
    } catch (_: SecurityException) {
    }
}
