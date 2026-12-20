package com.example.gradle.mcp.build

import com.example.gradle.mcp.cache.CompletedBuildSnapshot
import com.example.gradle.mcp.connection.ProjectDirectoryResolver
import com.example.gradle.mcp.connection.ProjectLifecycleLock
import java.io.File
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap

/**
 * Shared build state: the record map, the per-project queue, and the
 * last-completed snapshot cache. Lock-free reads go through the concurrent
 * maps; every [ProjectBuildQueue] access must run under
 * [ProjectLifecycleLock.withProjectLock] for that directory.
 */
internal class BuildRegistry {
    val records = ConcurrentHashMap<String, BuildRecord>()
    val projectQueue = ProjectBuildQueue()
    private val lastCompletedBuildSnapshotLock = Any()
    private val lastCompletedBuildSnapshots =
        java.util.LinkedHashMap<String, CompletedBuildSnapshot>(16, 0.75f, true)

    fun hasRunningBuild(projectDirectory: File? = null): Boolean =
        records.values.any { record ->
            record.progressTracker.snapshot().status == BuildProgressTracker.STATUS_RUNNING &&
                record.matchesProject(projectDirectory)
        }

    fun hasQueuedBuild(projectDirectory: File? = null): Boolean =
        records.values.any { record ->
            record.progressTracker.snapshot().status == BuildProgressTracker.STATUS_QUEUED &&
                record.matchesProject(projectDirectory)
        }

    fun hasActiveBuild(projectDirectory: File? = null): Boolean =
        hasRunningBuild(projectDirectory) || hasQueuedBuild(projectDirectory)

    fun runningBuildId(projectDirectory: File): String? =
        records.values.firstOrNull { record ->
            record.matchesProject(projectDirectory) &&
                record.progressTracker.snapshot().status == BuildProgressTracker.STATUS_RUNNING
        }?.id

    fun runningRecords(): List<BuildRecord> =
        records.values.filter { record ->
            record.progressTracker.snapshot().status == BuildProgressTracker.STATUS_RUNNING
        }

    fun activeBuildSnapshot(projectDirectory: File): ActiveBuildSnapshot? =
        ProjectLifecycleLock.withProjectLock(projectDirectory) {
            ActiveBuildSnapshot.forProject(
                builds = records.values,
                projectDirectory = projectDirectory,
                preferredQueuedBuildId = projectQueue.headBuildId(projectDirectory),
            )
        }

    fun pruneCompletedBuilds() {
        val completed = records.values
            .filter { record ->
                val status = record.progressTracker.snapshot().status
                status != BuildProgressTracker.STATUS_RUNNING &&
                    status != BuildProgressTracker.STATUS_QUEUED
            }
            .sortedByDescending { it.finishedAt ?: it.startedAt }
        if (completed.size <= MAX_RETAINED_BUILDS) {
            return
        }
        completed.drop(MAX_RETAINED_BUILDS).forEach { records.remove(it.id) }
    }

    fun lastCompletedBuildSnapshot(projectDirectory: File): CompletedBuildSnapshot? =
        synchronized(lastCompletedBuildSnapshotLock) {
            lastCompletedBuildSnapshots[ProjectDirectoryResolver.canonicalKey(projectDirectory)]
        }

    fun storeLastCompletedBuild(record: BuildRecord, outcome: String) {
        val projectDirectory = record.projectDirectory ?: return
        putLastCompletedSnapshot(
            CompletedBuildSnapshot(
                buildId = record.id,
                kind = record.kind,
                tasks = record.tasks,
                testClasses = record.testClasses,
                finishedAt = record.finishedAt ?: Instant.now(),
                outcome = outcome,
                stdout = record.streams.stdoutSnapshot().text,
                projectDirectory = record.projectDirectory,
            ),
        )
    }

    fun putLastCompletedSnapshot(snapshot: CompletedBuildSnapshot) {
        val projectDirectory = snapshot.projectDirectory ?: return
        synchronized(lastCompletedBuildSnapshotLock) {
            lastCompletedBuildSnapshots[ProjectDirectoryResolver.canonicalKey(File(projectDirectory))] = snapshot
            while (lastCompletedBuildSnapshots.size > MAX_RETAINED_COMPLETED_PROJECT_SNAPSHOTS) {
                val eldest = lastCompletedBuildSnapshots.entries.firstOrNull()?.key ?: break
                lastCompletedBuildSnapshots.remove(eldest)
            }
        }
    }

    fun clearLastCompletedBuilds(projectDirectory: File?) {
        synchronized(lastCompletedBuildSnapshotLock) {
            if (projectDirectory == null) {
                lastCompletedBuildSnapshots.clear()
            } else {
                lastCompletedBuildSnapshots.remove(ProjectDirectoryResolver.canonicalKey(projectDirectory))
            }
        }
    }

    companion object {
        private const val MAX_RETAINED_BUILDS = 10
        private const val MAX_RETAINED_COMPLETED_PROJECT_SNAPSHOTS = 10
    }
}
