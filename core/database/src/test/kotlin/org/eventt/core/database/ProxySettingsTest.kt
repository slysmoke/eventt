package org.eventt.core.database

import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

class ProxySettingsTest {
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
    }

    @AfterEach
    fun cleanUp() {
        DatabaseManager.transaction {
            createStatement().use { it.execute("DELETE FROM settings") }
        }
    }

    @Test
    fun `defaults when nothing is stored`() {
        ProxySettings.get() shouldBe ProxyConfig()
    }

    @Test
    fun `round-trips every field`() {
        ProxySettings.setEnabled(true)
        ProxySettings.setType(ProxyType.SOCKS5)
        ProxySettings.setHost("127.0.0.1")
        ProxySettings.setPort(1080)
        ProxySettings.setUsername("user")
        ProxySettings.setPassword("pass")

        ProxySettings.get() shouldBe
            ProxyConfig(
                enabled = true,
                type = ProxyType.SOCKS5,
                host = "127.0.0.1",
                port = 1080,
                username = "user",
                password = "pass",
            )
    }

    @Test
    fun `password is stored encrypted, not as plaintext`() {
        ProxySettings.setPassword("hunter2")

        val stored = StaticDataDao.getSetting("net.proxy.password").shouldNotBeNull()
        stored.contains("hunter2") shouldBe false
        ProxySettings.get().password shouldBe "hunter2"
    }

    @Test
    fun `empty password is stored empty and reads back empty`() {
        ProxySettings.setPassword("")
        StaticDataDao.getSetting("net.proxy.password") shouldBe ""
        ProxySettings.get().password shouldBe ""
    }

    @Test
    fun `unknown type falls back to HTTP and non-numeric port reads as zero`() {
        StaticDataDao.setSetting("net.proxy.type", "ftp")
        StaticDataDao.setSetting("net.proxy.port", "not-a-port")

        val config = ProxySettings.get()
        config.type shouldBe ProxyType.HTTP
        config.port shouldBe 0
    }

    @Test
    fun `isUsable requires enabled flag, host and a valid port`() {
        ProxyConfig(enabled = true, host = "proxy.local", port = 8080).isUsable shouldBe true
        ProxyConfig(enabled = false, host = "proxy.local", port = 8080).isUsable shouldBe false
        ProxyConfig(enabled = true, host = " ", port = 8080).isUsable shouldBe false
        ProxyConfig(enabled = true, host = "proxy.local", port = 0).isUsable shouldBe false
        ProxyConfig(enabled = true, host = "proxy.local", port = 70000).isUsable shouldBe false
    }
}
