package com.example.gradle.mcp.protocol

import kotlin.coroutines.AbstractCoroutineContextElement
import kotlinx.coroutines.ThreadContextElement
import org.gradle.tooling.ConfigurableLauncher
import kotlin.coroutines.CoroutineContext

/**
 * Propagates the MCP request coroutine's cancellation into blocking Gradle
 * Tooling API operations. Kotlin coroutine cancellation cannot interrupt a
 * blocking `run()`/`get()` call on its own, so request handlers carry a
 * cancellation token source in their coroutine context and Tooling API entry
 * points apply it to launchers and action executers that do not already own
 * one (build records keep their own per-build token).
 */
internal object ToolingCancellation {
    private val current = ThreadLocal<org.gradle.tooling.CancellationTokenSource?>()

    fun hasToken(): Boolean = current.get() != null

    fun currentSource(): org.gradle.tooling.CancellationTokenSource? = current.get()

    fun <T> runWithSource(source: org.gradle.tooling.CancellationTokenSource, block: () -> T): T {
        val previous = current.get()
        current.set(source)
        return try {
            block()
        } finally {
            current.set(previous)
        }
    }

    fun applyTo(launcher: ConfigurableLauncher<*>) {
        current.get()?.let { launcher.withCancellationToken(it.token()) }
    }

    class Scope(
        val source: org.gradle.tooling.CancellationTokenSource,
    ) : ThreadContextElement<org.gradle.tooling.CancellationTokenSource?>,
        AbstractCoroutineContextElement(Scope) {
        companion object Key : CoroutineContext.Key<Scope>

        override fun updateThreadContext(context: CoroutineContext): org.gradle.tooling.CancellationTokenSource? {
            val previous = current.get()
            current.set(source)
            return previous
        }

        override fun restoreThreadContext(
            context: CoroutineContext,
            oldState: org.gradle.tooling.CancellationTokenSource?,
        ) {
            current.set(oldState)
        }
    }
}
