package com.example.gradle.mcp.build

/**
 * Build status constants shared across modules. They live in this stable
 * output-parsing module so parsers do not depend on the execution engine;
 * `BuildProgressTracker` re-exposes them for existing callers.
 */
object BuildStatuses {
    const val QUEUED = "queued"
    const val RUNNING = "running"
    const val SUCCEEDED = "succeeded"
    const val FAILED = "failed"
    const val CANCELLED = "cancelled"
    const val NOT_RUNNING = "not_running"

    fun isTerminal(status: String?): Boolean =
        status == SUCCEEDED || status == FAILED || status == CANCELLED
}
