package org.eventt.core.http

import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import okhttp3.Request
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.eventt.core.database.NetProxy
import org.eventt.core.database.ProxyConfig
import org.eventt.core.database.ProxyType
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.net.InetSocketAddress
import java.net.Proxy
import java.util.Base64

class EveHttpClientProxyTest {
    @AfterEach
    fun tearDown() {
        NetProxy.apply(ProxyConfig())
        EveHttpClient.close()
    }

    @Test
    fun `client uses the configured HTTP proxy`() {
        NetProxy.apply(ProxyConfig(enabled = true, type = ProxyType.HTTP, host = "127.0.0.1", port = 8888))
        EveHttpClient.rebuild()

        val proxy = EveHttpClient.getClient().proxy.shouldNotBeNull()
        proxy.type() shouldBe Proxy.Type.HTTP
        val addr = proxy.address() as InetSocketAddress
        addr.hostString shouldBe "127.0.0.1"
        addr.port shouldBe 8888
    }

    @Test
    fun `client is explicitly direct when no proxy is configured`() {
        NetProxy.apply(ProxyConfig())
        EveHttpClient.rebuild()

        EveHttpClient.getClient().proxy shouldBe Proxy.NO_PROXY
    }

    @Test
    fun `requests go through the configured HTTP proxy and answer the auth challenge with credentials`() {
        val server = MockWebServer()
        server.start()
        try {
            server.enqueue(MockResponse().setResponseCode(407).setHeader("Proxy-Authenticate", "Basic realm=\"test\""))
            server.enqueue(MockResponse().setResponseCode(200).setBody("ok"))
            NetProxy.apply(
                ProxyConfig(
                    enabled = true,
                    type = ProxyType.HTTP,
                    host = "127.0.0.1",
                    port = server.port,
                    username = "user",
                    password = "pass",
                ),
            )
            EveHttpClient.rebuild()

            EveHttpClient
                .getClient()
                .newCall(Request.Builder().url("http://example.invalid/ping").build())
                .execute()
                .use { response ->
                    response.code shouldBe 200
                    response.body.string() shouldBe "ok"
                }

            val first = server.takeRequest()
            first.requestLine shouldBe "GET http://example.invalid/ping HTTP/1.1"
            first.headers["Proxy-Authorization"] shouldBe null

            val retried = server.takeRequest()
            retried.headers["Proxy-Authorization"] shouldBe
                "Basic " + Base64.getEncoder().encodeToString("user:pass".toByteArray())
        } finally {
            server.shutdown()
        }
    }
}
