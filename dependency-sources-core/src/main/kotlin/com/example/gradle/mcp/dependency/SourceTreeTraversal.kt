package com.example.gradle.mcp.dependency

import java.io.IOException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes

/**
 * Visits regular source files below [rootPath] without following symlinked directories.
 * Unreadable files and directories are skipped rather than aborting the whole tree.
 */
internal fun forEachSourceFileNoFollow(
    rootPath: Path,
    shouldStop: () -> Boolean = { false },
    onUnreadable: (Path) -> Unit = {},
    visit: (Path, BasicFileAttributes) -> Unit,
) {
    fun result(): FileVisitResult =
        if (shouldStop()) FileVisitResult.TERMINATE else FileVisitResult.CONTINUE

    Files.walkFileTree(
        rootPath,
        object : SimpleFileVisitor<Path>() {
            override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult = result()

            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                if (attrs.isRegularFile && SourcesJarCorpus.isSourceFile(file.fileName?.toString() ?: "")) {
                    visit(file, attrs)
                }
                return result()
            }

            override fun visitFileFailed(file: Path, exc: IOException): FileVisitResult {
                onUnreadable(file)
                return result()
            }
        },
    )
}
