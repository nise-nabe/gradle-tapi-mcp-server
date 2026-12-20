package com.example.gradle.mcp.protocol

internal object McpToolDescriptions {
    const val CONNECT =
        "Connect via Tooling API; becomes session default. First connect may download the " +
            "distribution. Busy connects reject with activeBuildId; mismatched pooled " +
            "connections are reused with a warning."

    const val CONNECTION_STATUS =
        "Connection status for session-known projects. refresh=true fetches BuildEnvironment; " +
            "connecting=true during distribution download."

    const val DISCONNECT =
        "Release a project connection. Omit projectDirectory for session default; all=true " +
            "closes server-wide connections when permitted. Shared connections close on last " +
            "release; running builds are cancelled."

    const val BUILD_ENVIRONMENT =
        "Resolved Gradle/Java (BuildEnvironment). No projectPath; versionInfo needs Gradle 9.4+."

    const val JAVA_RUNTIMES =
        "Daemon Java + local JDKs from javaToolchains (default). No projectPath."

    const val BUILD_CACHE_STATUS =
        "Build/configuration cache settings. No projectPath. probeConfigurationCache=true for probe."

    const val PROJECT_OVERVIEW =
        "Project hierarchy and task counts; projectPath or buildTreePath. Partial+failures if some projects fail."

    const val GRADLE_BUILD =
        "GradleBuild: projects, included/editable builds. No projectPath/buildTreePath. " +
            "Partial+failures if some builds fail."

    const val PROJECT_MODEL =
        "GradleProject model; projectPath or buildTreePath. includeTasks=true for tasks. " +
            "Partial+failures if some projects fail."

    const val BUILD_INVOCATIONS =
        "Runnable tasks; projectPath or buildTreePath. includeTaskSelectors=true for selectors. " +
            "Partial+failures if some projects fail."

    const val PROJECT_PUBLICATIONS =
        "Declared publications. buildTreePath for included/buildSrc; no projectPath. " +
            "Partial+failures if some projects fail."

    const val DEPENDENCY_RESOLUTION =
        "ResolutionResult graph or config catalog (omit configuration to list). Optional dependency filter. Caps 500 graph / 200 catalog."

    const val HELP =
        "Gradle CLI help (--help). No projectPath. Requires Gradle 9.4+."

    const val LIST_BUILDS =
        "Recent MCP builds from memory and .gradle/mcp-builds/. No Tooling API required."

    const val CANCEL_BUILD =
        "Cancel a build by buildId. Finished builds return not_running. Poll gradle_get_build_status."

    const val BUILD_STATUS =
        "Poll buildId (memory/disk). No includeOutput while running. " +
            "GRADLE_TASK→capped problems; includeProblems=liveProblems. " +
            "Prefer short polls. Passed retries are flakyTests."

    const val RUN_TASKS =
        "Run Gradle tasks. background→buildId (queues if busy); foreground auto-detaches ~45s; busy→activeBuildId."

    const val TASK_EXECUTION_PLAN =
        "Ordered task execution plan via dry run; no task actions run. " +
            "Returns taskPlan {taskCount, tasks[{path}]}. Foreground only; busy→activeBuildId."

    const val RUN_TESTS =
        "Run selected JVM tests (classes/methods/patterns). Whole suite→gradle_run_tasks. " +
            "Infers multi-project taskPath; queues like gradle_run_tasks. Passed retries→flakyTests."
}
