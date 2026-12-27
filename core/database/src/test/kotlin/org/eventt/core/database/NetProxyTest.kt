package org.eventt.core.database

import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.net.Authenticator
import java.net.InetSocketAddress
import java.net.Proxy
import java.util.Base64

class NetProxyTest {
    companion object {
        @BeforeAll
        @JvmStatic
        fun initInMemoryDb() {
            DatabaseManager.close()
            DatabaseManager.initialize(":memory:")
        }
    }

    @TempDir
    lateinit var tempDir: File

    @BeforeEach
    fun setUp() {
        TokenCrypto.keyFile = File(tempDir, "token.key")
        NetProxy.apply(ProxyConfig())
    }

    @AfterEach
    fun tearDown() {
        NetProxy.apply(ProxyConfig())
        Authenticator.setDefault(null)
    }

    private val httpConfig =
        ProxyConfig(enabled = true, type = ProxyType.HTTP, host = "127.0.0.1", port = 8080, username = "user", password = "pass")

    @Test
    fun `http config resolves to an HTTP proxy with a pre-computed Basic auth header`() {
        NetProxy.apply(httpConfig)

        val resolved = NetProxy.current.shouldNotBeNull()
        resolved.javaProxy.type() shouldBe Proxy.Type.HTTP
        val addr = resolved.javaProxy.address() as InetSocketAddress
        addr.hostString shouldBe "127.0.0.1"
        addr.port shouldBe 8080
        resolved.authHeader shouldBe
            "Basic " + Base64.getEncoder().encodeToString("user:pass".toByteArray())
    }

    @Test
    fun `http config without username has no auth header`() {
        NetProxy.apply(httpConfig.copy(username = "", password = ""))

        NetProxy.current
            .shouldNotBeNull()
            .authHeader
            .shouldBeNull()
    }

    @Test
    fun `socks5 config resolves to a SOCKS proxy without an auth header`() {
        NetProxy.apply(httpConfig.copy(type = ProxyType.SOCKS5))

        val resolved = NetProxy.current.shouldNotBeNull()
        resolved.javaProxy.type() shouldBe Proxy.Type.SOCKS
        resolved.authHeader.shouldBeNull()
    }

    @Test
    fun `socks5 config with credentials installs the default Authenticator`() {
        NetProxy.apply(httpConfig.copy(type = ProxyType.SOCKS5))

        Authenticator.getDefault().shouldNotBeNull()
    }

    @Test
    fun `http config and socks without credentials leave no default Authenticator`() {
        NetProxy.apply(httpConfig)
        Authenticator.getDefault().shouldBeNull()

        NetProxy.apply(httpConfig.copy(type = ProxyType.SOCKS5, username = ""))
        Authenticator.getDefault().shouldBeNull()
    }

    @Test
    fun `disabled or unusable config clears the current proxy and the Authenticator`() {
        NetProxy.apply(httpConfig.copy(type = ProxyType.SOCKS5))
        NetProxy.current.shouldNotBeNull()

        NetProxy.apply(httpConfig.copy(type = ProxyType.SOCKS5, enabled = false))

        NetProxy.current.shouldBeNull()
        Authenticator.getDefault().shouldBeNull()
    }

    @Test
    fun `listeners fire only when the resolved config actually changes`() {
        var notified = 0
        NetProxy.addListener { notified++ }

        NetProxy.apply(httpConfig)
        notified shouldBe 1

        NetProxy.apply(httpConfig)
        notified shouldBe 1

        NetProxy.apply(httpConfig.copy(port = 8081))
        notified shouldBe 2

        NetProxy.apply(httpConfig.copy(port = 8081, enabled = false))
        notified shouldBe 3
    }
}
