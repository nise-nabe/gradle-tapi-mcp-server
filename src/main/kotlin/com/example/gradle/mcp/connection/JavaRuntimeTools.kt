package com.example.gradle.mcp.connection

import com.example.gradle.mcp.build.CapturingStreams
import com.example.gradle.mcp.GradleMcpRuntime
import com.example.gradle.mcp.build.BuildExecutionManager
import com.example.gradle.mcp.protocol.McpErrorCode
import com.example.gradle.mcp.protocol.McpException
import com.example.gradle.mcp.protocol.McpToolAnnotations
import com.example.gradle.mcp.protocol.McpToolDescriptions
import com.example.gradle.mcp.protocol.OutputNormalizer
import com.example.gradle.mcp.protocol.booleanProperty
import com.example.gradle.mcp.protocol.jsonResult
import com.example.gradle.mcp.protocol.objectSchema
import com.example.gradle.mcp.protocol.optionalBoolean
import com.example.gradle.mcp.protocol.rejectUnsupportedProjectPath
import com.example.gradle.mcp.protocol.resolveRequiredProjectDirectoryProperty
import com.example.gradle.mcp.protocol.registerTool
import io.modelcontextprotocol.kotlin.sdk.server.Server
import kotlinx.coroutines.CoroutineScope
import org.gradle.tooling.ProjectConnection
import java.io.File
import java.nio.charset.Charset

private const val JAVA_RUNTIMES_DETECTION_SOURCE_BUILD_ENVIRONMENT = "buildEnvironment"
private const val JAVA_RUNTIMES_DETECTION_SOURCE_TOOLCHAINS_TASK = "javaToolchainsTask"

private val javaToolchainsSectionRegex = Regex("""^\+\s+(.+?)\s*$""")
private val javaToolchainsPropertyRegex = Regex("""^\|\s*([^:]+):\s*(.*)$""")

internal fun javaRuntimesSchema(): Map<String, Any> =
    objectSchema(
        properties = mapOf(
            "projectDirectory" to resolveRequiredProjectDirectoryProperty(),
            "includeToolchains" to booleanProperty(
                "List local JDKs via javaToolchains. Default true; false returns daemon Java only.",
            ),
        ),
    )

internal data class DaemonJavaRuntime(
    val javaHome: String?,
    val javaVersion: String?,
)

internal data class DetectedJdk(
    val javaHome: String,
    val javaVersion: String,
)

internal data class JavaRuntimesSnapshot(
    val daemon: DaemonJavaRuntime,
    val detectedJdks: List<DetectedJdk>,
    val detectionSource: String,
)

internal fun JavaRuntimesSnapshot.toMap(projectDirectory: String): Map<String, Any?> =
    linkedMapOf(
        "projectDirectory" to projectDirectory,
        "detectionSource" to detectionSource,
        "daemon" to mapOf(
            "javaHome" to daemon.javaHome,
            "javaVersion" to daemon.javaVersion,
        ),
        "detectedJdks" to detectedJdks.map { detected ->
            mapOf(
                "javaHome" to detected.javaHome,
                "javaVersion" to detected.javaVersion,
            )
        },
    )

internal object JavaToolchainsParser {
    fun parse(output: String): List<DetectedJdk> {
        if (output.isBlank()) {
            return emptyList()
        }

        val sections = mutableListOf<JavaToolchainsSection>()
        var title: String? = null
        var properties = linkedMapOf<String, String>()

        fun flush() {
            val sectionTitle = title ?: return
            sections += JavaToolchainsSection(sectionTitle, properties.toMap())
        }

        OutputNormalizer.normalizeNewlines(output).lineSequence().forEach { rawLine ->
            val line = rawLine.trimEnd()
            val headerMatch = javaToolchainsSectionRegex.matchEntire(line.trimStart())
            if (headerMatch != null) {
                flush()
                title = headerMatch.groupValues[1].trim()
                properties = linkedMapOf()
                return@forEach
            }

            val propertyMatch = javaToolchainsPropertyRegex.matchEntire(line.trimStart())
            if (propertyMatch != null && title != null) {
                properties[propertyMatch.groupValues[1].trim()] = propertyMatch.groupValues[2].trim()
            }
        }
        flush()

        return sections.mapNotNull(JavaToolchainsSection::toDetectedJdk)
            .distinctBy(DetectedJdk::javaHome)
    }
}

private data class JavaToolchainsSection(
    val title: String,
    val properties: Map<String, String>,
) {
    fun toDetectedJdk(): DetectedJdk? {
        if (title.equals("Options", ignoreCase = true)) {
            return null
        }

        val isJdk = properties["Is JDK"]?.equals("true", ignoreCase = true)
            ?: title.contains("JDK", ignoreCase = true)
        if (!isJdk) {
            return null
        }

        val javaHome = properties["Location"]?.takeIf(String::isNotBlank) ?: return null
        val javaVersion = versionFromTitle(title)
            ?: properties["Language Version"]?.takeIf(String::isNotBlank)
            ?: return null
        return DetectedJdk(javaHome = javaHome, javaVersion = javaVersion)
    }

    private fun versionFromTitle(title: String): String? =
        title.substringAfter('(', "").substringBeforeLast(")", "").trim().takeIf(String::isNotBlank)
}

internal object JavaRuntimesCollector {
    fun collect(
        projectDirectory: File,
        connection: ProjectConnection,
        environment: BuildEnvironmentSnapshot,
        includeToolchains: Boolean = true,
    ): JavaRuntimesSnapshot {
        val detectedJdks = if (includeToolchains) {
            detectInstalledJdks(connection, projectDirectory)
        } else {
            emptyList()
        }
        return JavaRuntimesSnapshot(
            daemon = DaemonJavaRuntime(
                javaHome = environment.javaHome,
                javaVersion = environment.javaVersion,
            ),
            detectedJdks = detectedJdks,
            detectionSource = if (includeToolchains) {
                JAVA_RUNTIMES_DETECTION_SOURCE_TOOLCHAINS_TASK
            } else {
                JAVA_RUNTIMES_DETECTION_SOURCE_BUILD_ENVIRONMENT
            },
        )
    }

    private fun detectInstalledJdks(
        connection: ProjectConnection,
        projectDirectory: File,
    ): List<DetectedJdk> {
        // Bounded tail capture: the toolchain report is task output and lands
        // at the end, while a misbehaving build script cannot exhaust server
        // memory with configuration-time noise. The cap is generous so that
        // even noisy output after the report rarely truncates it away.
        val streams = CapturingStreams(maxRetainedChars = TOOLCHAINS_CAPTURE_CHARS)
        try {
            val launcher = connection.newBuild()
                .forTasks("javaToolchains")
                .addArguments("-q")
            com.example.gradle.mcp.protocol.ToolingCancellation.applyTo(launcher)
            streams.applyTo(launcher)
            launcher.run()
        } catch (exception: Exception) {
            if (exception is InterruptedException) {
                Thread.currentThread().interrupt()
            }
            throw McpException(
                McpErrorCode.BUILD_FAILED,
                buildFailureMessage(projectDirectory, exception, streams),
                exception,
            )
        }
        val stdout = streams.stdoutSnapshot()
        val detected = JavaToolchainsParser.parse(stdout.text)
        if (detected.isEmpty() && stdout.totalChars > stdout.text.length) {
            throw McpException(
                McpErrorCode.BUILD_FAILED,
                "javaToolchains output for ${projectDirectory.path} exceeded the capture limit and the " +
                    "retained tail contains no toolchain entries; reduce build output verbosity and retry.",
            )
        }
        return detected
    }

    private fun buildFailureMessage(
        projectDirectory: File,
        exception: Exception,
        streams: CapturingStreams,
    ): String {
        val stdoutExcerpt = streams.stdoutText().trim().take(300)
        val stderrExcerpt = streams.stderrText().trim().take(300)
        return buildString {
            append("Failed to detect installed JDKs for ${projectDirectory.path} via `javaToolchains -q`.")
            exception.message?.takeIf(String::isNotBlank)?.let { append(" $it") }
            if (stderrExcerpt.isNotBlank()) {
                append(" stderrExcerpt=")
                append(stderrExcerpt)
            } else if (stdoutExcerpt.isNotBlank()) {
                append(" stdoutExcerpt=")
                append(stdoutExcerpt)
            }
        }
    }
}

private const val TOOLCHAINS_CAPTURE_CHARS = 1_048_576

private fun toolchainDetectionBlockedMessage(projectDirectory: File): String =
    "Cannot detect installed JDKs while a Gradle build is active for ${projectDirectory.path}. " +
        "Wait for the build to finish, call gradle_get_build_status, or set includeToolchains=false."

private fun environmentFetchBlockedMessage(projectDirectory: File): String =
    "Cannot query the Gradle build environment while a build is active for ${projectDirectory.path}. " +
        "Wait for the build to finish, call gradle_cancel_build, or poll gradle_get_build_status."

internal fun requireNoActiveBuildForToolchainDetection(
    includeToolchains: Boolean,
    projectDirectory: File,
    buildExecutionManager: BuildExecutionManager,
) {
    if (!includeToolchains) {
        return
    }
    ProjectLifecycleGuard.withNoActiveBuild(
        projectDirectory = projectDirectory,
        buildExecutionManager = buildExecutionManager,
        message = ::toolchainDetectionBlockedMessage,
    ) { }
}

context(runtime: GradleMcpRuntime)
fun Server.registerJavaRuntimeTools(scope: CoroutineScope, session: SessionProjectContext? = null) {
    registerTool(
        scope,
        name = "gradle_get_java_runtimes",
        description = McpToolDescriptions.JAVA_RUNTIMES,
        schema = javaRuntimesSchema(),
        annotations = McpToolAnnotations.EXECUTE,
    ) { args ->
        jsonResult(javaRuntimesPayload(runtime, args, session))
    }
}

internal fun javaRuntimesPayload(
    runtime: GradleMcpRuntime,
    args: Map<String, Any>,
    session: SessionProjectContext? = null,
): Map<String, Any?> {
    rejectUnsupportedProjectPath(args, "gradle_get_java_runtimes")
    val includeToolchains = args.optionalBoolean("includeToolchains", default = true)
    val projectDirectory =
        ProjectDirectoryResolver.resolveRequired(args, runtime.connectionManager, session)
    if (!includeToolchains) {
        return daemonOnlyJavaRuntimesPayload(runtime, projectDirectory)
    }
    return ProjectLifecycleGuard.withNoActiveBuild(
        projectDirectory = projectDirectory,
        buildExecutionManager = runtime.buildExecutionManager,
        message = ::toolchainDetectionBlockedMessage,
    ) {
        runtime.connectionManager.withConnectionResult(projectDirectory) { connection ->
            val environment = runtime.connectionManager.cachedEnvironment(projectDirectory)
                ?: runtime.connectionManager.fetchAndCacheEnvironment(projectDirectory, connection)
            JavaRuntimesCollector.collect(
                projectDirectory = projectDirectory,
                connection = connection,
                environment = environment,
                includeToolchains = true,
            ).toMap(projectDirectory.path)
        }
    }
}

private fun daemonOnlyJavaRuntimesPayload(
    runtime: GradleMcpRuntime,
    projectDirectory: File,
): Map<String, Any?> {
    fun collect(environment: BuildEnvironmentSnapshot): Map<String, Any?> =
        runtime.connectionManager.withConnectionResult(projectDirectory) { connection ->
            JavaRuntimesCollector.collect(
                projectDirectory = projectDirectory,
                connection = connection,
                environment = environment,
                includeToolchains = false,
            ).toMap(projectDirectory.path)
        }

    // The Tooling API connection is not thread-safe: serve the cached snapshot
    // without touching it, otherwise fetch under the same no-active-build guard
    // used by every other model query.
    runtime.connectionManager.cachedEnvironment(projectDirectory)?.let { return collect(it) }
    return ProjectLifecycleGuard.withNoActiveBuild(
        projectDirectory = projectDirectory,
        buildExecutionManager = runtime.buildExecutionManager,
        message = ::environmentFetchBlockedMessage,
    ) {
        runtime.connectionManager.withConnectionResult(projectDirectory) { connection ->
            val environment = runtime.connectionManager.cachedEnvironment(projectDirectory)
                ?: runtime.connectionManager.fetchAndCacheEnvironment(projectDirectory, connection)
            collect(environment)
        }
    }
}
