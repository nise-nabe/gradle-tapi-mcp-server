package com.example.gradle.mcp.connection

import com.example.gradle.mcp.build.BuildExecutionManager
import java.io.File

/** Result of detach-and-close lifecycle orchestration. */
internal data class LifecycleCloseExecution(
    val detached: List<GradleConnectionManager.DetachedConnection>,
    val drainStarted: Boolean,
    val closePending: Boolean,
)

/**
 * Shared close pipeline for physical connection close.
 *
 * The order is intentional: admission is suspended before detaching the old
 * connection generation, in-flight leases from that generation are cancelled,
 * short build-admission critical sections finish before the build registry is
 * scanned, and only then is admission resumed for replacement generations. The
 * detached connection is physically closed when the last connection-use lease
 * from its own generation is released; replacement generations are not
 * cancelled or awaited.
 * When detach shows that another session retained the connection and no
 * in-flight connect is being closed, the generation close is abandoned instead
 * of cancelling work on the retained connection.
 */
internal fun closePhysicalConnections(
    connectionManager: GradleConnectionManager,
    buildExecutionManager: BuildExecutionManager,
    projectDirectory: File? = null,
    terminal: Boolean = false,
    cancelInFlightConnects: () -> Boolean = { true },
    detachConnections: () -> List<GradleConnectionManager.DetachedConnection>,
): LifecycleCloseExecution {
    val coordinator = connectionManager.lifecycleCoordinator
    return coordinator.withCloseLock(projectDirectory) {
        val ticket = if (projectDirectory != null && !terminal) {
            coordinator.beginClose(projectDirectory)
        } else {
            coordinator.beginClose(projectDirectory, terminal)
        }
        if (ticket == null) {
            return@withCloseLock LifecycleCloseExecution(
                detached = emptyList(),
                drainStarted = false,
                closePending = true,
            )
        }

        var detached: List<GradleConnectionManager.DetachedConnection>? = null
        var admissionsResumed = terminal
        try {
            val detachedNow = detachConnections()
            detached = detachedNow
            if (projectDirectory != null && !terminal && detachedNow.none { it.connection != null }) {
                if (!cancelInFlightConnects()) {
                    coordinator.abandonClose(ticket)
                    return@withCloseLock LifecycleCloseExecution(
                        detached = detachedNow,
                        drainStarted = false,
                        closePending = false,
                    )
                }
                coordinator.cancelActive(
                    ticket,
                    kinds = setOf(ProjectLifecycleCoordinator.LeaseKind.CONNECT),
                )
                coordinator.resumeAdmissions(ticket)
                return@withCloseLock LifecycleCloseExecution(
                    detached = detachedNow,
                    drainStarted = true,
                    closePending = false,
                )
            }
            coordinator.cancelActive(ticket)
            coordinator.awaitDrained(
                ticket,
                kinds = setOf(ProjectLifecycleCoordinator.LeaseKind.BUILD_ADMISSION),
            )
            if (terminal) {
                buildExecutionManager.shutdownBuildsAfterLifecycleDrain()
            } else {
                try {
                    if (projectDirectory != null) {
                        ProjectLifecycleLock.withProjectLock(projectDirectory) {
                            buildExecutionManager.prepareDisconnect(projectDirectory)
                        }
                    } else {
                        buildExecutionManager.prepareDisconnect(null)
                    }
                } finally {
                    coordinator.resumeAdmissions(ticket)
                    admissionsResumed = true
                }
                buildExecutionManager.completeDisconnect(projectDirectory)
            }
            val closedSynchronously = coordinator.closeWhenDrained(
                ticket,
                kinds = setOf(ProjectLifecycleCoordinator.LeaseKind.CONNECTION),
            ) {
                detachedNow.mapNotNull { it.connection }.forEach(connectionManager::closeDetached)
            }
            LifecycleCloseExecution(
                detached = detachedNow,
                drainStarted = true,
                closePending = !closedSynchronously,
            )
        } catch (throwable: Throwable) {
            if (!admissionsResumed) {
                coordinator.resumeAdmissions(ticket)
            }
            detached?.let { detachedConnections ->
                coordinator.closeWhenDrained(
                    ticket,
                    kinds = setOf(ProjectLifecycleCoordinator.LeaseKind.CONNECTION),
                ) {
                    detachedConnections.mapNotNull { it.connection }.forEach(connectionManager::closeDetached)
                }
            }
            throw throwable
        }
    }
}
