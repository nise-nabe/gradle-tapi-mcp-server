package com.example.gradle.mcp.build

import com.example.gradle.mcp.GradleMcpRuntime
import com.example.gradle.mcp.connection.ProjectDirectoryResolver
import com.example.gradle.mcp.connection.ProjectDirectoryScope
import com.example.gradle.mcp.connection.SessionProjectContext
import com.example.gradle.mcp.model.OutputLimitOptions
import com.example.gradle.mcp.protocol.McpErrorCode
import com.example.gradle.mcp.protocol.McpException
import com.example.gradle.mcp.protocol.McpToolAnnotations
import com.example.gradle.mcp.protocol.McpToolDescriptions
import com.example.gradle.mcp.protocol.ProgressResponseOptions
import com.example.gradle.mcp.protocol.booleanProperty
import com.example.gradle.mcp.protocol.integerProperty
import com.example.gradle.mcp.protocol.jsonResult
import com.example.gradle.mcp.protocol.optionalPositiveInt
import com.example.gradle.mcp.protocol.objectSchema
import com.example.gradle.mcp.protocol.testMethodsProperty
import com.example.gradle.mcp.protocol.optionalBoolean
import com.example.gradle.mcp.protocol.optionalString
import com.example.gradle.mcp.protocol.optionalStringList
import com.example.gradle.mcp.protocol.optionalProjectDirectoryProperty
import com.example.gradle.mcp.protocol.requiredString
import com.example.gradle.mcp.protocol.requiredStringList
import com.example.gradle.mcp.protocol.stringArrayProperty
import com.example.gradle.mcp.protocol.stringProperty
import com.example.gradle.mcp.protocol.resolveRequiredProjectDirectoryProperty
import com.example.gradle.mcp.protocol.registerTool
import io.modelcontextprotocol.kotlin.sdk.server.Server
import kotlinx.coroutines.CoroutineScope

private const val USER_GRADLE_ARGUMENTS_DESCRIPTION =
    "Gradle CLI args. Rejects -p/-g/-b/-c/--include-build, user home, init scripts, @files, mcp.*."

private const val USER_JVM_ARGUMENTS_DESCRIPTION =
    "Allowlist: memory flags, safe -D. No agents."

internal fun progressProperties(): Map<String, Any> =
    mapOf(
        "includeProgress" to booleanProperty("Task/test progress. Default false."),
        "includeProblems" to booleanProperty("Live Problems API. Default false."),
        "includeDownloads" to booleanProperty("Download progress. Default false."),
        "includeTestDetails" to booleanProperty(
            "Test metadata and failedTests. Needs includeProgress for live events.",
        ),
        "includeTestTimings" to booleanProperty("Method timings. Default false."),
        "maxFailureMessageChars" to integerProperty(
            "Cap chars for failure messages in test failure entries; cut text is marked truncated. Default: no cap.",
        ),
    )

internal fun outputProperties(): Map<String, Any> =
    mapOf(
        "includeOutput" to booleanProperty("Stdout/stderr. Default false (outcome/summary only)."),
        "maxOutputChars" to integerProperty(
            "Max chars per stream when includeOutput=true (default ${OutputLimitOptions.DEFAULT_MAX_OUTPUT_CHARS})",
        ),
        "tailOutput" to booleanProperty("Keep tail when truncating output. Default true."),
        "sinceStdoutOffset" to integerProperty("Delta stdout from char offset (with includeOutput)."),
        "sinceStderrOffset" to integerProperty("Delta stderr from char offset (with includeOutput)."),
    )

internal fun listBuildsSchema(): Map<String, Any> =
    objectSchema(
        properties = mapOf(
            "projectDirectory" to optionalProjectDirectoryProperty(),
            "limit" to integerProperty(
                "Max builds, most recent first (default ${BuildExecutionManager.DEFAULT_LIST_BUILDS}, max ${BuildExecutionManager.MAX_LIST_BUILDS})",
            ),
        ),
    )

internal fun cancelBuildSchema(): Map<String, Any> =
    objectSchema(
        required = listOf("buildId"),
        properties = mapOf(
            "buildId" to stringProperty("Build ID from background gradle_run_tasks or gradle_run_tests"),
            "projectDirectory" to optionalProjectDirectoryProperty(),
        ),
    )

internal fun buildStatusSchema(): Map<String, Any> =
    objectSchema(
        required = listOf("buildId"),
        properties = progressProperties() + outputProperties() + mapOf(
            "buildId" to stringProperty("Build ID from background gradle_run_tasks or gradle_run_tests"),
            "projectDirectory" to optionalProjectDirectoryProperty(),
            "waitUntilComplete" to booleanProperty(
                "Server-side wait until terminal/timeout (default false). Prefer short waits.",
            ),
            "waitTimeoutMs" to integerProperty("Max server wait ms (default 30000, max 60000)."),
            "pollIntervalMs" to integerProperty("Poll interval while waiting (default 2000)."),
        ),
    )

internal fun runOutputSchema(
    required: List<String>,
    extraProperties: Map<String, Any>,
): Map<String, Any> =
    objectSchema(
        required = required,
        properties = mapOf(
            "projectDirectory" to resolveRequiredProjectDirectoryProperty(),
        ) + extraProperties + progressProperties() + outputProperties() + mapOf(
            "arguments" to stringArrayProperty(USER_GRADLE_ARGUMENTS_DESCRIPTION),
            "jvmArguments" to stringArrayProperty(USER_JVM_ARGUMENTS_DESCRIPTION),
        ),
    )

internal fun runTasksSchema(): Map<String, Any> =
    runOutputSchema(
        required = listOf("tasks"),
        extraProperties = mapOf(
            "tasks" to stringArrayProperty("Gradle task paths to execute"),
            "background" to booleanProperty("Return buildId immediately. Default false."),
            "queueIfBusy" to booleanProperty("Enqueue if busy (true if background)."),
        ),
    )

internal fun taskExecutionPlanSchema(): Map<String, Any> =
    objectSchema(
        required = listOf("tasks"),
        properties = mapOf(
            "projectDirectory" to resolveRequiredProjectDirectoryProperty(),
            "tasks" to stringArrayProperty("Gradle task paths to plan via dry run (no task actions run)"),
            "arguments" to stringArrayProperty(USER_GRADLE_ARGUMENTS_DESCRIPTION),
            "jvmArguments" to stringArrayProperty(USER_JVM_ARGUMENTS_DESCRIPTION),
            "includeOutput" to booleanProperty("Stdout/stderr. Default false (plan only)."),
            "maxOutputChars" to integerProperty(
                "Max chars per stream when includeOutput=true (default ${OutputLimitOptions.DEFAULT_MAX_OUTPUT_CHARS})",
            ),
        ),
    )

internal fun runTestsSchema(): Map<String, Any> =
    runOutputSchema(
        required = emptyList(),
        extraProperties = mapOf(
            "testClasses" to stringArrayProperty(
                "FQCNs of JVM test classes; Class.method entries normalize to testMethods.",
            ),
            "testMethods" to testMethodsProperty(),
            "taskPath" to stringProperty("Test task path. Requires testClasses or testMethods."),
            "includePattern" to stringProperty("Test include pattern (Gradle 7.6+). Requires tasks."),
            "includePatterns" to stringArrayProperty(
                "Include patterns applied to each path in tasks (Gradle 7.6+). Requires tasks.",
            ),
            "tasks" to stringArrayProperty(
                "Test task paths (Gradle 7.6+). Without selectors use gradle_run_tasks.",
            ),
            "background" to booleanProperty("Return buildId immediately. Default false."),
            "queueIfBusy" to booleanProperty("Enqueue if busy (true if background)."),
        ),
    )

internal fun listBuildsPayload(
    runtime: GradleMcpRuntime,
    args: Map<String, Any>,
    session: SessionProjectContext? = null,
): Map<String, Any?> {
    val projectScope = session?.let { ProjectDirectoryScope(runtime.connectionManager, it) }
        ?: ProjectDirectoryScope(runtime.connectionManager)
    val projectDirectory = ProjectDirectoryResolver.resolveOptionalHint(
        args,
        boundary = projectScope::requireWithinBoundary,
    )
    val limit = args.optionalPositiveInt("limit") ?: BuildExecutionManager.DEFAULT_LIST_BUILDS
    return runtime.buildExecutionManager.listBuilds(
        projectDirectory,
        limit,
        scope = projectScope.takeIf { session != null },
    )
}

internal fun buildStatusPayload(
    runtime: GradleMcpRuntime,
    args: Map<String, Any>,
    session: SessionProjectContext? = null,
): Map<String, Any?> {
    val outputLimit = OutputLimitOptions.fromArgs(args)
    val progressOptions = ProgressResponseOptions.fromArgs(args)
    val waitOptions = BuildStatusWaitOptions.fromArgs(args)
    val projectScope = session?.let { ProjectDirectoryScope(runtime.connectionManager, it) }
        ?: ProjectDirectoryScope(runtime.connectionManager)
    val projectDirectory = ProjectDirectoryResolver.resolveOptionalHint(
        args,
        boundary = projectScope::requireWithinBoundary,
    )
    return runtime.buildExecutionManager.status(
        args.requiredString("buildId"),
        outputLimit,
        progressOptions,
        projectDirectory,
        waitOptions,
        scope = projectScope.takeIf { session != null },
    )
}

context(runtime: GradleMcpRuntime)
fun Server.registerBuildTools(serverScope: CoroutineScope, session: SessionProjectContext? = null) {
    registerTool(
        serverScope,
        name = "gradle_list_builds",
        description = McpToolDescriptions.LIST_BUILDS,
        schema = listBuildsSchema(),
        annotations = McpToolAnnotations.READ_ONLY,
    ) { args ->
        jsonResult(listBuildsPayload(runtime, args, session))
    }
    registerTool(
        serverScope,
        name = "gradle_cancel_build",
        description = McpToolDescriptions.CANCEL_BUILD,
        schema = cancelBuildSchema(),
        annotations = McpToolAnnotations.DESTRUCTIVE,
    ) { args ->
        val projectScope = session?.let { ProjectDirectoryScope(runtime.connectionManager, it) }
            ?: ProjectDirectoryScope(runtime.connectionManager)
        val projectDirectory = ProjectDirectoryResolver.resolveOptionalHint(
            args,
            boundary = projectScope::requireWithinBoundary,
        )
        jsonResult(
            runtime.buildExecutionManager.cancelBuild(
                args.requiredString("buildId"),
                projectDirectory,
                scope = projectScope.takeIf { session != null },
            ),
        )
    }
    registerTool(
        serverScope,
        name = "gradle_get_build_status",
        description = McpToolDescriptions.BUILD_STATUS,
        schema = buildStatusSchema(),
        annotations = McpToolAnnotations.READ_ONLY,
    ) { args ->
        jsonResult(buildStatusPayload(runtime, args, session))
    }
    registerTool(
        serverScope,
        name = "gradle_run_tasks",
        description = McpToolDescriptions.RUN_TASKS,
        schema = runTasksSchema(),
        annotations = McpToolAnnotations.EXECUTE,
    ) { args, notifier ->
        val projectDirectory =
            ProjectDirectoryResolver.resolveRequired(args, runtime.connectionManager, session)
        val tasks = args.requiredStringList("tasks")
        val (arguments, jvmArguments) = validatedUserBuildArguments(args)
        val request = BuildRunRequest(
            projectDirectory = projectDirectory,
            kind = BuildKind.TASKS,
            tasks = tasks,
            arguments = arguments,
            jvmArguments = jvmArguments,
            outputLimit = OutputLimitOptions.fromArgs(args),
            progressOptions = ProgressResponseOptions.fromArgs(args),
        )
        val background = args.optionalBoolean("background", default = false)
        val queueIfBusy = requireQueueIfBusyWithBackground(args, background)
        if (background) {
            jsonResult(runtime.buildExecutionManager.startBackground(request, notifier, queueIfBusy))
        } else {
            jsonResult(runtime.buildExecutionManager.runForeground(request, notifier))
        }
    }
    registerTool(
        serverScope,
        name = "gradle_get_task_execution_plan",
        description = McpToolDescriptions.TASK_EXECUTION_PLAN,
        schema = taskExecutionPlanSchema(),
        annotations = McpToolAnnotations.EXECUTE,
    ) { args, notifier ->
        val projectDirectory =
            ProjectDirectoryResolver.resolveRequired(args, runtime.connectionManager, session)
        val (arguments, jvmArguments) = validatedUserBuildArguments(args)
        val request = BuildRunRequest(
            projectDirectory = projectDirectory,
            kind = BuildKind.PLAN,
            tasks = args.requiredStringList("tasks"),
            arguments = arguments,
            jvmArguments = jvmArguments,
            outputLimit = OutputLimitOptions.fromArgs(args),
            progressOptions = ProgressResponseOptions.fromArgs(args),
        )
        jsonResult(runtime.buildExecutionManager.runForeground(request, notifier))
    }
    registerTool(
        serverScope,
        name = "gradle_run_tests",
        description = McpToolDescriptions.RUN_TESTS,
        schema = runTestsSchema(),
        annotations = McpToolAnnotations.EXECUTE,
    ) { args, notifier ->
        val projectDirectory =
            ProjectDirectoryResolver.resolveRequired(args, runtime.connectionManager, session)
        val parsed = parseTestRunOptions(args)
        val testOptions = parsed.options.validate(args.optionalString("taskPath"))
        val background = args.optionalBoolean("background", default = false)
        val queueIfBusy = requireQueueIfBusyWithBackground(args, background)
        val deferScopeModelCheck = background && queueIfBusy
        val (arguments, jvmArguments) = validatedUserBuildArguments(args)
        val scopeResolution = preflightRunTests(
            projectDirectory,
            testOptions,
            deferScopeModelCheck = deferScopeModelCheck,
        )
        val request = scopeResolution.options.toBuildRunRequest(
            projectDirectory = projectDirectory,
            arguments = arguments,
            jvmArguments = jvmArguments,
            outputLimit = OutputLimitOptions.fromArgs(args),
            progressOptions = ProgressResponseOptions.fromArgs(args),
        )
        val scopedRequest = request.copy(
            testScopeValidatedAtPreflight = !deferScopeModelCheck,
            taskPathInferred = scopeResolution.taskPathInferred,
        )
        val response = if (background) {
            runtime.buildExecutionManager.startBackground(scopedRequest, notifier, queueIfBusy)
        } else {
            runtime.buildExecutionManager.runForeground(scopedRequest, notifier)
        }
        jsonResult(
            withTestRunResponseMetadata(
                response,
                selectionNormalized = parsed.selectionNormalized,
                taskPathInferred = scopeResolution.taskPathInferred,
            ),
        )
    }
}

// Validate user-supplied Gradle CLI arguments at admission time so invalid input
// fails as INVALID_ARGUMENT before the build is queued or any preflight model
// fetch runs. Execution-time validation in BuildRunner stays as defense in depth.
internal fun validatedUserBuildArguments(args: Map<String, Any>): Pair<List<String>, List<String>> {
    val arguments = args.optionalStringList("arguments").orEmpty()
    val jvmArguments = args.optionalStringList("jvmArguments").orEmpty()
    GradleArgumentPolicy.validateUserBuildArguments(arguments, jvmArguments)
    return arguments to jvmArguments
}

internal fun requireQueueIfBusyWithBackground(args: Map<String, Any>, background: Boolean): Boolean {
    val queueIfBusy = args.optionalBoolean("queueIfBusy", default = background)
    if (queueIfBusy && !background) {
        throw McpException(
            McpErrorCode.INVALID_ARGUMENT,
            "queueIfBusy requires background=true. Pass background=true or omit queueIfBusy.",
        )
    }
    return queueIfBusy
}

internal fun withTestRunResponseMetadata(
    response: Map<String, Any?>,
    selectionNormalized: Boolean,
    taskPathInferred: Boolean = false,
): Map<String, Any?> {
    var result = response
    if (selectionNormalized) {
        result = result + ("selectionNormalized" to true)
    }
    if (taskPathInferred) {
        result = result + ("taskPathInferred" to true)
    }
    return result
}
