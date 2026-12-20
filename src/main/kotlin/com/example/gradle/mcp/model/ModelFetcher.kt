package com.example.gradle.mcp.model

import org.gradle.tooling.ProjectConnection

internal fun <T> ProjectConnection.fetchModel(modelType: Class<T>, prepareTasks: List<String>): T {
    val launcher = model(modelType)
    if (prepareTasks.isNotEmpty()) {
        launcher.forTasks(*prepareTasks.toTypedArray())
    }
    com.example.gradle.mcp.protocol.ToolingCancellation.applyTo(launcher)
    return launcher.get()
}
