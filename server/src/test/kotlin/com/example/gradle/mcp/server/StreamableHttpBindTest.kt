package com.example.gradle.mcp.server

import io.kotest.assertions.throwables.shouldNotThrow
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import org.junit.jupiter.api.Test

class StreamableHttpBindTest {
    @Test
    fun `validation rejects non-loopback bind without opt-in`() {
        val error = shouldThrow<IllegalArgumentException> {
            validateStreamableHttpBind(HttpEndpoint(host = "0.0.0.0"))
        }

        error.message shouldContain "--allow-unauthenticated-remote"
    }

    @Test
    fun `validation accepts non-loopback bind with explicit opt-in`() {
        shouldNotThrow<IllegalArgumentException> {
            validateStreamableHttpBind(
                HttpEndpoint(host = "0.0.0.0", allowUnauthenticatedRemote = true),
            )
        }
    }

    @Test
    fun `validation accepts non-loopback bind with bearer authentication`() {
        shouldNotThrow<IllegalArgumentException> {
            validateStreamableHttpBind(
                HttpEndpoint(host = "0.0.0.0", bearerToken = "0123456789abcdef"),
            )
        }
    }

    @Test
    fun `validation accepts loopback bind without opt-in`() {
        shouldNotThrow<IllegalArgumentException> {
            validateStreamableHttpBind(HttpEndpoint(host = "127.0.0.1"))
        }
    }

    @Test
    fun `ipv4 loopback literals are loopback`() {
        isLoopbackBindHost("127.0.0.1") shouldBe true
        isLoopbackBindHost("127.0.1.1") shouldBe true
    }

    @Test
    fun `localhost is loopback`() {
        isLoopbackBindHost("localhost") shouldBe true
    }

    @Test
    fun `ipv6 loopback is loopback`() {
        isLoopbackBindHost("::1") shouldBe true
    }

    @Test
    fun `wildcard binds are not loopback`() {
        isLoopbackBindHost("0.0.0.0") shouldBe false
        isLoopbackBindHost("::") shouldBe false
    }

    @Test
    fun `lan and public addresses are not loopback`() {
        isLoopbackBindHost("192.168.1.10") shouldBe false
        isLoopbackBindHost("10.0.0.5") shouldBe false
    }

    @Test
    fun `unresolvable hosts are not loopback`() {
        isLoopbackBindHost("no-such-host.invalid") shouldBe false
    }
}
