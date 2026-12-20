package com.example.gradle.mcp.dependency

import java.lang.reflect.Method
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean

internal object MmapCleaner {
    private val unavailableWarningLogged = AtomicBoolean()
    private val invocationWarningLogged = AtomicBoolean()

    private val invokeCleaner: ((ByteBuffer) -> Unit)? =
        try {
            val unsafeClass = Class.forName("sun.misc.Unsafe")
            val field = unsafeClass.getDeclaredField("theUnsafe").apply { isAccessible = true }
            val unsafe = field.get(null)
            val method: Method = unsafeClass.getMethod("invokeCleaner", ByteBuffer::class.java)
            val handle: (ByteBuffer) -> Unit = { buffer: ByteBuffer ->
                if (buffer.isDirect) {
                    method.invoke(unsafe, buffer)
                }
            }
            handle
        } catch (error: Exception) {
            warnOnce(
                unavailableWarningLogged,
                "direct-buffer cleanup is unavailable on this JVM; mmap-backed index files may remain locked until process exit",
            )
            null
        }

    fun clean(buffer: ByteBuffer?) {
        if (buffer == null || !buffer.isDirect) return
        val cleaner = invokeCleaner ?: return
        try {
            cleaner.invoke(buffer)
        } catch (error: Exception) {
            warnOnce(
                invocationWarningLogged,
                "direct-buffer cleanup failed; mmap-backed index files may remain locked until process exit",
            )
        }
    }

    private fun warnOnce(flag: AtomicBoolean, message: String) {
        if (flag.compareAndSet(false, true)) {
            System.err.println("MmapCleaner: $message")
        }
    }
}
