package com.example.gradle.mcp.model

import org.gradle.tooling.ProjectConnection

internal fun <T> ProjectConnection.fetchModel(modelType: Class<T>, prepareTasks: List<String>): T {
    // Outside a request context there is no cancellation token; keep the
    // direct getModel fast path there.
    if (!com.example.gradle.mcp.protocol.ToolingCancellation.hasToken() && prepareTasks.isEmpty()) {
        return getModel(modelType)
    }
    val launcher = model(modelType)
    if (prepareTasks.isNotEmpty()) {
        launcher.forTasks(*prepareTasks.toTypedArray())
    }
    com.example.gradle.mcp.protocol.ToolingCancellation.applyTo(launcher)
    return launcher.get()
}
