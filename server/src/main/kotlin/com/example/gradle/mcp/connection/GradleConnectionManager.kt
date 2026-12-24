package com.example.gradle.mcp.connection

import com.example.gradle.mcp.protocol.McpErrorCode
import com.example.gradle.mcp.protocol.McpException
import com.example.gradle.mcp.protocol.ToolingCancellation
import org.gradle.tooling.GradleConnector
import org.gradle.tooling.ProjectConnection
import org.gradle.tooling.events.OperationType
import org.gradle.tooling.model.build.BuildEnvironment
import java.io.File
import java.util.concurrent.ConcurrentHashMap

class GradleConnectionManager(
    private val connectionOpener: (ConnectionConfig, File, ConnectHooks) -> Pair<ProjectConnection, BuildEnvironmentSnapshot?> =
        Companion::openConnection,
) {
    internal val lifecycleCoordinator = ProjectLifecycleCoordinator()
    private data class PooledConnection(
        val projectDirectory: File,
        val connection: ProjectConnection,
        val cachedEnvironment: BuildEnvironmentSnapshot?,
        val config: ConnectionConfig,
    )

    private data class InflightConnect(
        val directory: File,
        var count: Int,
        val holderCounts: MutableMap<SessionProjectContext?, Int> = mutableMapOf(),
    )

    private val pool = ConcurrentHashMap<String, PooledConnection>()

    /**
     * Canonical key -> sessions that hold the pooled connection. A pooled
     * connection is only physically closed when its last holder releases it,
     * so `gradle_disconnect` from one HTTP session cannot tear down a
     * connection another session still uses. Entries are mutated under
     * `synchronized(pool)`.
     */
    private val holders = ConcurrentHashMap<String, MutableSet<SessionProjectContext>>()

    /**
     * Incremented inside `synchronized(pool)` on every [disconnectAll]. Startup
     * auto-connect uses the epoch to avoid reporting a connection that was
     * detached by a disconnect-all while it was still being established.
     */
    private var disconnectAllEpoch = 0L

    /**
     * Canonical keys with connects currently in flight (a first-time Gradle
     * distribution download happens inside this window), so [status] can report
     * `connecting` instead of a misleading `connected: false`. Holder counts
     * let one session's disconnect close only ambient or its own connect
     * attempts rather than another session's connect.
     */
    private val inflightConnects = mutableMapOf<String, InflightConnect>()

    fun ensureConnected(
        config: ConnectionConfig,
        hooks: ConnectHooks = ConnectHooks(),
        holder: SessionProjectContext? = null,
    ): ConnectionInfo {
        val projectDir = validateProjectDirectory(config.projectDirectory)
        val key = ProjectDirectoryResolver.canonicalKey(projectDir)
        val normalizedConfig = config.copy(projectDirectory = projectDir.path)
        val lease = lifecycleCoordinator.tryAcquire(
            projectDir,
            ProjectLifecycleCoordinator.LeaseKind.CONNECT,
            onCancel = { hooks.cancellationTokenSource?.cancel() },
        ) ?: throw lifecycleUnavailable(projectDir)

        try {
            synchronized(pool) {
                pool[key]?.let { existing ->
                    holder?.let { registerHolderLocked(key, it) }
                    return existingConnectionInfo(existing, normalizedConfig, projectDir, holder)
                }
            }

            synchronized(inflightConnects) {
                inflightConnects.getOrPut(key) { InflightConnect(projectDir, 0) }.let { inflight ->
                    inflight.count += 1
                    inflight.holderCounts[holder] = (inflight.holderCounts[holder] ?: 0) + 1
                }
            }
            try {
                val (newConnection, snapshot) = connectionOpener(normalizedConfig, projectDir, hooks)
                val newPooled = PooledConnection(
                    projectDirectory = projectDir,
                    connection = newConnection,
                    cachedEnvironment = snapshot,
                    config = normalizedConfig,
                )

                synchronized(pool) {
                    if (lifecycleCoordinator.isStale(lease)) {
                        closeQuietly(newConnection)
                        return ConnectionInfo(projectDir.path, "disconnected")
                    }
                    // Connect runs outside the pool lock. If that session was released
                    // during the window, do not pool a connection nobody can hold.
                    if (holder != null && holder.isReleased) {
                        closeQuietly(newConnection)
                        return ConnectionInfo(projectDir.path, "disconnected")
                    }
                    pool.putIfAbsent(key, newPooled)?.let { existing ->
                        closeQuietly(newConnection)
                        holder?.let { registerHolderLocked(key, it) }
                        return existingConnectionInfo(existing, normalizedConfig, projectDir, holder)
                    }
                    holder?.let { registerHolderLocked(key, it) }
                }
                return ConnectionInfo(projectDir.path, "connected")
            } finally {
                synchronized(inflightConnects) {
                    inflightConnects[key]?.let { inflight ->
                        inflight.count -= 1
                        inflight.holderCounts[holder]?.let { holderCount ->
                            if (holderCount <= 1) {
                                inflight.holderCounts.remove(holder)
                            } else {
                                inflight.holderCounts[holder] = holderCount - 1
                            }
                        }
                        if (inflight.count <= 0) {
                            inflightConnects.remove(key)
                        }
                    }
                }
            }
        } finally {
            lease.close()
        }
    }

    /**
     * Admit a build start atomically with lifecycle close handling. The caller
     * must complete registry admission before the returned block exits; after
     * that, disconnect handling can see and cancel the registered build.
     */
    fun <T> withBuildAdmission(projectDirectory: File, block: () -> T): T {
        val lease = lifecycleCoordinator.tryAcquire(
            projectDirectory,
            ProjectLifecycleCoordinator.LeaseKind.BUILD_ADMISSION,
        ) ?: throw lifecycleUnavailable(projectDirectory)
        return try {
            borrowConnection(projectDirectory)
            block()
        } finally {
            lease.close()
        }
    }

    fun <T> withConnectionResult(projectDirectory: File, block: (ProjectConnection) -> T): T {
        val cancellationSource = ToolingCancellation.currentSource()
        val lease = lifecycleCoordinator.tryAcquire(
            projectDirectory,
            ProjectLifecycleCoordinator.LeaseKind.CONNECTION,
            onCancel = { cancellationSource?.cancel() },
        ) ?: throw lifecycleUnavailable(projectDirectory)
        return try {
            block(borrowConnection(projectDirectory))
        } finally {
            lease.close()
        }
    }

    fun <T> withConnectionResult(block: (ProjectConnection) -> T): T =
        withConnectionResult(requireDefaultProjectDirectory(), block)

    /**
     * Releases [projectDirectory] (null = every project).
     *
     * With a [session], only that session's hold is released: the pooled
     * connection is closed just when no session holds it anymore, and the
     * result reports `retainedByOtherSessions`. Without a session the pooled
     * connection is closed unconditionally (legacy/test behaviour).
     */
    /** A connection detached from the pool whose physical close is the caller's responsibility. */
    data class DetachedConnection(
        val info: ConnectionInfo,
        val connection: ProjectConnection?,
    )

    /**
     * Remove the connection from the pool without closing it. Disconnect
     * handling closes the connection only after the project's build workers
     * finish, because closing underneath a cancelled but in-flight Tooling
     * API operation turns its cancellation into an error.
     */
    fun detach(
        projectDirectory: File,
        session: SessionProjectContext? = null,
    ): DetachedConnection? {
        val key = ProjectDirectoryResolver.canonicalKey(projectDirectory)
        var retained = false
        val removed = synchronized(pool) {
            if (session != null) {
                val holderSet = holders[key]
                holderSet?.remove(session)
                if (holderSet.isNullOrEmpty()) {
                    holders.remove(key)
                    pool.remove(key)
                } else {
                    retained = true
                    null
                }
            } else {
                pool.remove(key)
            }
        }
        if (retained) {
            return DetachedConnection(
                ConnectionInfo(
                    projectDirectory.path,
                    "disconnected",
                    retainedByOtherSessions = true,
                ),
                null,
            )
        }
        return removed?.let {
            DetachedConnection(
                ConnectionInfo(it.projectDirectory.path, "disconnected", closedPooledConnection = true),
                it.connection,
            )
        }
    }

    internal fun disconnect(
        projectDirectory: File? = null,
        session: SessionProjectContext? = null,
    ): ConnectionInfo? {
        if (projectDirectory == null) {
            // disconnectAll closes every detached connection; routing this
            // through detach() would drop all but the last handle.
            return disconnectAll().lastOrNull()
        }
        return lifecycleCoordinator.withCloseLock {
            val ticket = lifecycleCoordinator.beginClose(projectDirectory)
            val detached = detach(projectDirectory, session)
            if (detached == null) {
                if (ticket != null && hasInflightConnect(projectDirectory, session)) {
                    lifecycleCoordinator.cancelActive(
                        ticket,
                        kinds = setOf(ProjectLifecycleCoordinator.LeaseKind.CONNECT),
                    )
                    lifecycleCoordinator.resumeAdmissions(ticket)
                    return@withCloseLock ConnectionInfo(projectDirectory.path, "disconnected")
                }
                ticket?.let(lifecycleCoordinator::abandonClose)
                return@withCloseLock null
            }
            val connection = detached.connection
            if (connection == null) {
                ticket?.let(lifecycleCoordinator::abandonClose)
            } else if (ticket == null) {
                closeQuietly(connection)
            } else {
                lifecycleCoordinator.cancelActive(ticket)
                lifecycleCoordinator.resumeAdmissions(ticket)
                lifecycleCoordinator.closeWhenDrained(
                    ticket,
                    kinds = setOf(ProjectLifecycleCoordinator.LeaseKind.CONNECTION),
                ) {
                    closeQuietly(connection)
                }
            }
            detached.info
        }
    }

    internal fun closeDetached(connection: ProjectConnection) {
        closeQuietly(connection)
    }

    /**
     * Whether [disconnect] on [directory] by [session] would physically close
     * the pooled connection — i.e. the pool has it and no other session holds
     * it. Lets callers cancel running builds before the close (like the old
     * unconditional disconnect) while leaving a shared connection untouched.
     */
    fun hasInflightConnect(directory: File, session: SessionProjectContext? = null): Boolean =
        synchronized(inflightConnects) {
            val inflight = inflightConnects[ProjectDirectoryResolver.canonicalKey(directory)]
                ?: return@synchronized false
            session == null || inflight.holderCounts.containsKey(session) || inflight.holderCounts.containsKey(null)
        }

    fun disconnectWouldClosePool(directory: File, session: SessionProjectContext?): Boolean {
        val key = ProjectDirectoryResolver.canonicalKey(directory)
        return synchronized(pool) {
            if (!pool.containsKey(key)) {
                return@synchronized false
            }
            if (session == null) {
                return@synchronized true
            }
            val holderSet = holders[key]
            holderSet.isNullOrEmpty() || (holderSet.size == 1 && session in holderSet)
        }
    }

    /**
     * Drops every hold of [session] (session teardown); pooled connections
     * left without holders are closed. [preparePhysicalClose] runs under the
     * project lifecycle lock immediately after the hold is removed and must be
     * non-blocking; [beforePhysicalClose] runs after that lock is released but
     * before the underlying connection is physically closed, so callers can
     * wait for build workers without blocking lifecycle admission.
     */
    fun releaseSession(
        session: SessionProjectContext,
        closeUnheldConnections: Boolean = true,
        preparePhysicalClose: (File) -> Unit = {},
        beforePhysicalClose: (File) -> Unit = {},
    ) {
        val candidateKeys = synchronized(pool) {
            session.markReleased()
            holders.entries.filter { session in it.value }.map { it.key }
        }
        for (key in candidateKeys) {
            val directory = synchronized(pool) { pool[key]?.projectDirectory } ?: continue
            lifecycleCoordinator.withCloseLock {
                val ticket = lifecycleCoordinator.beginClose(directory)
                var toClose: ProjectConnection? = null
                var admissionsResumed = false
                try {
                    ProjectLifecycleLock.withProjectLock(directory) {
                        toClose = synchronized(pool) {
                            val holderSet = holders[key] ?: return@synchronized null
                            if (!holderSet.remove(session)) {
                                return@synchronized null
                            }
                            if (holderSet.isEmpty()) {
                                holders.remove(key)
                                if (closeUnheldConnections) {
                                    pool.remove(key)?.connection
                                } else {
                                    // Shared long-lived server: the pooled
                                    // connection outlives every session. A later
                                    // session re-registers as holder through
                                    // attachHolderIfConnected and reuses the warm
                                    // connection instead of reconnecting.
                                    null
                                }
                            } else {
                                null
                            }
                        }
                        if (toClose != null && ticket != null) {
                            lifecycleCoordinator.cancelActive(ticket)
                            preparePhysicalClose(directory)
                        }
                    }
                    if (toClose != null) {
                        if (ticket != null) {
                            lifecycleCoordinator.resumeAdmissions(ticket)
                            admissionsResumed = true
                        }
                        beforePhysicalClose(directory)
                    }
                } finally {
                    val connection = toClose
                    if (connection != null) {
                        if (ticket == null) {
                            closeQuietly(connection)
                        } else {
                            if (!admissionsResumed) {
                                lifecycleCoordinator.resumeAdmissions(ticket)
                            }
                            lifecycleCoordinator.closeWhenDrained(
                                ticket,
                                kinds = setOf(ProjectLifecycleCoordinator.LeaseKind.CONNECTION),
                            ) {
                                closeQuietly(connection)
                            }
                        }
                    } else if (ticket != null && !admissionsResumed) {
                        lifecycleCoordinator.abandonClose(ticket)
                    }
                }
            }
        }
    }

    /**
     * Registers [session] as a holder of every ambient connection that already
     * exists in the pool (e.g. environment auto-connect finished before the
     * session was created). Late-arriving connections are attached lazily by
     * [attachHolderIfConnected] during project resolution.
     */
    fun attachAmbientHolder(session: SessionProjectContext) {
        session.knownProjects().forEach { project ->
            attachHolderIfConnected(project, session)
        }
    }

    /**
     * Atomically registers [session] as a holder when [projectDirectory] is
     * pooled. The check and hold share the pool monitor so disconnect cannot
     * close the connection between resolution and use.
     */
    fun attachHolderIfConnected(projectDirectory: File, session: SessionProjectContext): Boolean {
        val key = ProjectDirectoryResolver.canonicalKey(projectDirectory)
        return synchronized(pool) {
            if (!pool.containsKey(key)) {
                false
            } else {
                registerHolderLocked(key, session)
                true
            }
        }
    }

    private fun registerHolderLocked(key: String, session: SessionProjectContext) {
        if (!session.isReleased) {
            holders.getOrPut(key) { mutableSetOf() }.add(session)
        }
    }

    fun detachAll(): List<DetachedConnection> {
        val removed = synchronized(pool) {
            disconnectAllEpoch++
            val snapshot = pool.values.toList()
            pool.clear()
            holders.clear()
            snapshot
        }
        return removed.map { pooled ->
            DetachedConnection(
                ConnectionInfo(pooled.projectDirectory.path, "disconnected", closedPooledConnection = true),
                pooled.connection,
            )
        }
    }

    internal fun disconnectAll(): List<ConnectionInfo> {
        return lifecycleCoordinator.withCloseLock {
            val ticket = lifecycleCoordinator.beginClose(null)
            val detached = detachAll()
            if (ticket == null) {
                detached.forEach { it.connection?.let(::closeQuietly) }
            } else {
                lifecycleCoordinator.cancelActive(ticket)
                lifecycleCoordinator.resumeAdmissions(ticket)
                lifecycleCoordinator.closeWhenDrained(
                    ticket,
                    kinds = setOf(ProjectLifecycleCoordinator.LeaseKind.CONNECTION),
                ) {
                    detached.forEach { it.connection?.let(::closeQuietly) }
                }
            }
            detached.map { it.info }
        }
    }

    fun defaultProjectDirectory(): File? {
        val workspace = ProjectDirectoryResolver.workspaceFromEnvironment()
        if (workspace != null) {
            if (pool.containsKey(ProjectDirectoryResolver.canonicalKey(workspace))) {
                return workspace
            }
            return null
        }
        if (pool.size == 1) {
            return pool.values.first().projectDirectory
        }
        return null
    }

    fun connectedProjectDirectories(): List<File> =
        pool.values.map { it.projectDirectory }.sortedBy { it.path }

    fun isConnected(projectDirectory: File): Boolean =
        pool.containsKey(ProjectDirectoryResolver.canonicalKey(projectDirectory))

    fun cachedEnvironment(projectDirectory: File): BuildEnvironmentSnapshot? =
        pool[ProjectDirectoryResolver.canonicalKey(projectDirectory)]?.cachedEnvironment

    /**
     * Resolved Gradle user home for a connected project, or null when not connected.
     * Prefers the Tooling API [BuildEnvironment] snapshot, then the connect-time config override.
     */
    fun gradleUserHome(projectDirectory: File): File? {
        val pooled = pool[ProjectDirectoryResolver.canonicalKey(projectDirectory)] ?: return null
        pooled.cachedEnvironment?.gradleUserHome?.takeIf { it.isNotBlank() }?.let { return File(it) }
        pooled.config.gradleUserHome?.takeIf { it.isNotBlank() }?.let { return File(it).absoluteFile }
        return null
    }

    fun cacheEnvironmentSnapshot(projectDirectory: File, snapshot: BuildEnvironmentSnapshot) {
        val key = ProjectDirectoryResolver.canonicalKey(projectDirectory)
        synchronized(pool) {
            val existing = pool[key] ?: return
            pool[key] = existing.copy(cachedEnvironment = snapshot)
        }
    }

    fun fetchAndCacheEnvironment(
        projectDirectory: File,
        connection: ProjectConnection,
    ): BuildEnvironmentSnapshot {
        val snapshot = requireBuildEnvironmentSnapshot(connection, projectDirectory)
        cacheEnvironmentSnapshot(projectDirectory, snapshot)
        return snapshot
    }

    fun refreshEnvironmentIfMissing(
        projectDirectory: File,
        connection: ProjectConnection,
    ): BuildEnvironmentSnapshot? =
        loadEnvironmentSnapshot(connection)?.also { cacheEnvironmentSnapshot(projectDirectory, it) }

    fun status(
        projectDirectory: File? = null,
        refresh: Boolean = false,
        isBuildActive: (File) -> Boolean = { false },
    ): Map<String, Any?> {
        if (projectDirectory != null) {
            return connectionStatus(projectDirectory, refresh, isBuildActive).toResponseMap()
        }
        val default = defaultProjectDirectory()
        val connectingOnly = synchronized(inflightConnects) {
            inflightConnects.values.map { it.directory }
        }
            .filter { ProjectDirectoryResolver.canonicalKey(it) !in pool.keys }
            .map { dir ->
                ConnectionStatus(connected = false, projectDirectory = dir.path, connecting = true)
            }
        val connections = (
            pool.values.map { pooled ->
                connectionStatus(pooled.projectDirectory, refresh, isBuildActive)
            } + connectingOnly
            ).sortedBy { it.projectDirectory }
        return MultiConnectionStatus(
            defaultProjectDirectory = default?.path,
            connections = connections,
        ).toResponseMap()
    }

    fun currentDisconnectAllEpoch(): Long = synchronized(pool) { disconnectAllEpoch }

    fun tryAutoConnectFromEnvironment(
        holder: SessionProjectContext? = null,
        expectedDisconnectAllEpoch: Long? = null,
    ) {
        val projectDir = ProjectDirectoryResolver.workspaceFromEnvironment() ?: return
        tryAutoConnectFromDirectory(projectDir, holder, expectedDisconnectAllEpoch)
    }

    internal fun tryAutoConnectFromDirectory(
        projectDirectory: File,
        holder: SessionProjectContext? = null,
        expectedDisconnectAllEpoch: Long? = null,
    ) {
        if (holder != null && attachHolderIfConnected(projectDirectory, holder)) {
            return
        }
        if (holder == null && isConnected(projectDirectory)) {
            return
        }
        try {
            // The project lock serializes this background auto-connect with an
            // explicit gradle_connect for the same project, so a first-time
            // distribution download cannot run twice concurrently into the
            // same wrapper dists directory.
            ProjectLifecycleLock.withProjectLock(projectDirectory) {
                if (expectedDisconnectAllEpoch != null &&
                    currentDisconnectAllEpoch() != expectedDisconnectAllEpoch
                ) {
                    return@withProjectLock
                }
                ensureConnected(
                    ConnectionConfig(
                        projectDirectory = projectDirectory.canonicalFile.path,
                        gradleUserHome = System.getenv("GRADLE_USER_HOME")?.takeIf { it.isNotBlank() },
                        gradleVersion = System.getenv("GRADLE_VERSION")?.takeIf { it.isNotBlank() },
                        gradleInstallation = System.getenv("GRADLE_INSTALLATION")?.takeIf { it.isNotBlank() },
                    ),
                    holder = holder,
                )
            }
        } catch (exception: Exception) {
            if (exception is InterruptedException) {
                Thread.currentThread().interrupt()
                return
            }
            // Auto-connect is best-effort at startup; the next gradle_connect reports the real error.
            System.err.println(
                "Auto-connect to ${projectDirectory.path} failed: ${exception.message}",
            )
        }
    }

    internal fun seedConnectionForTests(
        connection: ProjectConnection,
        projectDirectory: File = File("."),
        environment: BuildEnvironmentSnapshot? = null,
        config: ConnectionConfig? = null,
    ) {
        val canonical = projectDirectory.canonicalFile
        pool[ProjectDirectoryResolver.canonicalKey(canonical)] =
            PooledConnection(
                projectDirectory = canonical,
                connection = connection,
                cachedEnvironment = environment,
                config = config ?: ConnectionConfig(projectDirectory = canonical.path),
            )
    }

    /**
     * Reports the status of projects [session] knows (its ambient workspace
     * plus projects it connected), so a shared HTTP server does not leak
     * other sessions' project paths through `gradle_connection_status`.
     */
    fun statusForSession(
        session: SessionProjectContext,
        refresh: Boolean = false,
        isBuildActive: (File) -> Boolean = { false },
    ): Map<String, Any?> {
        val connections = session.knownProjects()
            .map { connectionStatus(it, refresh, isBuildActive) }
            .sortedBy { it.projectDirectory }
        return MultiConnectionStatus(
            defaultProjectDirectory = session.defaultProject()?.path,
            connections = connections,
        ).toResponseMap()
    }

    private fun existingConnectionInfo(
        existing: PooledConnection,
        config: ConnectionConfig,
        projectDir: File,
        session: SessionProjectContext? = null,
    ): ConnectionInfo {
        if (!existing.config.hasSameConnectionSettings(config)) {
            // A session joining a connection pooled by another session cannot
            // reconfigure it, but refusing outright would block the session
            // on a shared server — reuse it and report the ignored settings.
            // A session that already knows the project is its effective
            // owner, so a differing re-connect stays a hard error.
            if (session == null || session.isKnown(projectDir)) {
                throw McpException(
                    McpErrorCode.INVALID_ARGUMENT,
                    "Project ${projectDir.path} is already connected with different Gradle settings. " +
                        "Call gradle_disconnect first or use matching gradleUserHome, gradleVersion, " +
                        "and gradleInstallation.",
                )
            }
            return ConnectionInfo(
                projectDir.path,
                "connected",
                warning = "Project ${projectDir.path} is already connected with different Gradle " +
                    "settings; the existing connection was reused and the requested " +
                    "gradleUserHome/gradleVersion/gradleInstallation were not applied.",
                reusedExistingConnection = true,
            )
        }
        return ConnectionInfo(projectDir.path, "connected")
    }

    private fun connectionStatus(
        projectDirectory: File,
        refresh: Boolean,
        isBuildActive: (File) -> Boolean = { false },
    ): ConnectionStatus {
        val key = ProjectDirectoryResolver.canonicalKey(projectDirectory)
        val pooled = pool[key]
        // Only connected projects can refresh; a refresh while a connect is
        // still in flight would otherwise block on the project lock for the
        // whole download.
        val env = pooled?.cachedEnvironment
            ?: if (pooled != null && refresh) {
                refreshEnvironmentWhenIdle(projectDirectory, isBuildActive)
            } else {
                null
            }
        return ConnectionStatus(
            connected = pooled != null,
            connecting = hasInflightConnect(projectDirectory),
            projectDirectory = projectDirectory.path,
            gradleVersion = env?.gradleVersion,
            versionInfo = env?.versionInfo,
            javaHome = env?.javaHome,
            javaVersion = env?.javaVersion,
            runtimeStackAvailable = env != null,
        )
    }

    private fun lifecycleUnavailable(projectDirectory: File): McpException =
        McpException(
            McpErrorCode.NOT_CONNECTED,
            "Not connected to Gradle project: ${projectDirectory.path}, or its connection lifecycle is closing. " +
                "Call gradle_connect after the lifecycle close completes.",
        )

    private fun borrowConnection(projectDirectory: File): ProjectConnection {
        val key = ProjectDirectoryResolver.canonicalKey(projectDirectory)
        val pooled = pool[key]
            ?: throw McpException(
                McpErrorCode.NOT_CONNECTED,
                "Not connected to Gradle project: ${projectDirectory.path}. Call gradle_connect first.",
            )
        return pooled.connection
    }

    private fun requireDefaultProjectDirectory(): File =
        defaultProjectDirectory()
            ?: throw McpException(
                McpErrorCode.NOT_CONNECTED,
                "Not connected to a Gradle project. Call gradle_connect first or set GRADLE_PROJECT_DIR.",
            )

    private fun validateProjectDirectory(path: String): File {
        val projectDir = File(path).absoluteFile
        if (!projectDir.isDirectory) {
            throw McpException(
                McpErrorCode.PROJECT_NOT_FOUND,
                "Project directory does not exist: ${projectDir.path}",
            )
        }
        return projectDir.canonicalFile
    }

    /**
     * Fetch BuildEnvironment only while the project has no active build.
     * The Tooling API connection is not thread-safe, so the fetch runs under
     * the per-project lifecycle lock: build starts take the same lock, which
     * serializes this getModel against them. A build that was already running
     * is reported by [isBuildActive] and the refresh is skipped.
     */
    private fun refreshEnvironmentWhenIdle(
        projectDirectory: File,
        isBuildActive: (File) -> Boolean,
    ): BuildEnvironmentSnapshot? =
        ProjectLifecycleLock.withProjectLock(projectDirectory) {
            val pooled = pool[ProjectDirectoryResolver.canonicalKey(projectDirectory)]
            if (pooled == null || isBuildActive(projectDirectory)) {
                null
            } else {
                withConnectionResult(pooled.projectDirectory) { connection ->
                    refreshEnvironmentIfMissing(pooled.projectDirectory, connection)
                }
            }
        }

    private fun closeQuietly(connection: ProjectConnection) {
        try {
            connection.close()
        } catch (_: Exception) {
            // Best-effort close.
        }
    }

    companion object {
        private fun openConnection(
            config: ConnectionConfig,
            projectDir: File,
            hooks: ConnectHooks,
        ): Pair<ProjectConnection, BuildEnvironmentSnapshot?> {
            val connector = GradleConnector.newConnector().forProjectDirectory(projectDir)
            config.gradleInstallation?.let { connector.useInstallation(File(it).absoluteFile) }
            config.gradleVersion?.let { connector.useGradleVersion(it) }
            config.gradleUserHome?.let { connector.useGradleUserHomeDir(File(it).absoluteFile) }
            val connection = connector.connect()
            // The Tooling API resolves (downloads) the Gradle distribution
            // lazily inside the first model call, so this fetch can block for
            // minutes on a cold GRADLE_USER_HOME or after a version bump.
            // Failures must propagate: pooling a connection that reports
            // "connected" but cannot run anything makes every later tool call
            // retry the same download.
            val snapshot = try {
                requireBuildEnvironmentSnapshot(connection, projectDir) {
                    hooks.cancellationToken?.let(::withCancellationToken)
                    hooks.progressListener?.let { listener ->
                        addProgressListener(listener, OperationType.FILE_DOWNLOAD)
                    }
                }
            } catch (exception: Exception) {
                if (exception is InterruptedException) {
                    Thread.currentThread().interrupt()
                }
                try {
                    connection.close()
                } catch (_: Exception) {
                    // Best-effort close.
                }
                when (exception) {
                    is McpException -> throw exception
                    is InterruptedException -> throw exception
                    else -> throw McpException(
                        McpErrorCode.INTERNAL_ERROR,
                        "Failed to initialize the Gradle connection for ${projectDir.path} " +
                            "(distribution install or daemon startup): ${exception.message}",
                        exception,
                    )
                }
            }
            return connection to snapshot
        }

        private fun loadEnvironmentSnapshot(connection: ProjectConnection): BuildEnvironmentSnapshot? =
            try {
                buildEnvironmentSnapshotFrom(
                    if (com.example.gradle.mcp.protocol.ToolingCancellation.hasToken()) {
                        connection.model(BuildEnvironment::class.java).also {
                            com.example.gradle.mcp.protocol.ToolingCancellation.applyTo(it)
                        }.get()
                    } else {
                        connection.getModel(BuildEnvironment::class.java)
                    },
                )
            } catch (exception: Exception) {
                if (exception is InterruptedException) {
                    Thread.currentThread().interrupt()
                }
                null
            }
    }
}
