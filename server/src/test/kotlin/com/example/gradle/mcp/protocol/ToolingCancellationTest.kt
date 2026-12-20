package com.example.gradle.mcp.protocol

import io.kotest.matchers.shouldBe
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.gradle.tooling.CancellationToken
import org.gradle.tooling.ConfigurableLauncher
import org.gradle.tooling.GradleConnector
import org.junit.jupiter.api.Test
import java.lang.reflect.Proxy
import java.util.concurrent.atomic.AtomicReference

class ToolingCancellationTest {
    @Test
    fun `scope propagates the token source onto the coroutine thread`(): Unit = runBlocking<Unit> {
        val source = GradleConnector.newCancellationTokenSource()
        val applied = AtomicReference<CancellationToken?>()

        withContext(Dispatchers.IO + ToolingCancellation.Scope(source)) {
            applyToRecordingLauncher(applied)
        }
        // Outside the scope the thread-local is restored: nothing applied.
        applyToRecordingLauncher(null)

        applied.get() shouldBe source.token()
    }

    private fun applyToRecordingLauncher(applied: AtomicReference<CancellationToken?>?) {
        val launcher = Proxy.newProxyInstance(
            javaClass.classLoader,
            arrayOf(ConfigurableLauncher::class.java),
        ) { _, method, args ->
            if (method.name == "withCancellationToken" && args != null) {
                applied?.set(args[0] as CancellationToken)
            }
            if (method.returnType.isInstance(null)) null else null
        } as ConfigurableLauncher<*>
        ToolingCancellation.applyTo(launcher)
    }
}
