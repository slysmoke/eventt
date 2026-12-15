package org.eventt.core.esi

import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockkObject
import io.mockk.unmockkObject
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.eventt.core.auth.SsoAuthManager
import org.eventt.core.cache.EsiCacheManager
import org.eventt.core.database.DatabaseManager
import org.eventt.core.queue.RequestQueueManager
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

class EsiClientTest {
    companion object {
        @BeforeAll
        @JvmStatic
        fun initInMemoryDb() {
            DatabaseManager.initialize(":memory:")
        }

        @AfterAll
        @JvmStatic
        fun restoreBaseUrl() {
            EsiClient.esiBaseUrl = "https://esi.evetech.net/latest"
        }
    }

    private lateinit var server: MockWebServer

    @BeforeEach
    fun setUp() {
        server = MockWebServer()
        server.start()
        EsiClient.esiBaseUrl = server.url("").toString().removeSuffix("/")
        EsiCacheManager.clearAll()
        RequestQueueManager.clearAll()
        mockkObject(SsoAuthManager)
        // Otherwise the first getRaw() call in the suite triggers a real fetch of the real ESI's
        // /meta/status before hitting the MockWebServer.
        mockkObject(EsiStatusService)
        every { EsiStatusService.isHealthy(any(), any()) } returns true
        EsiStatusService.resetForTest()
    }

    @AfterEach
    fun tearDown() {
        server.shutdown()
        unmockkObject(SsoAuthManager)
        unmockkObject(EsiStatusService)
    }

    @Test
    fun `a fresh response is cached so a second call doesn't hit the server again`() {
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"foo":1}""").setHeader("Cache-Control", "max-age=300"))

        val (first, _) = EsiClient.getRaw("/test-fresh-cache/")
        val (second, _) = EsiClient.getRaw("/test-fresh-cache/")

        first shouldBe """{"foo":1}"""
        second shouldBe first
        server.requestCount shouldBe 1
    }

    @Test
    fun `a stale cache entry sends a conditional request and a 304 refreshes it without a new body`() {
        val endpoint = "/test-conditional/"
        val fullParams = mapOf("datasource" to "tranquility")
        EsiCacheManager.save(
            endpoint,
            fullParams,
            data = """{"cached":true}""",
            expiresAtMs = System.currentTimeMillis() - 1_000,
            etag = "\"the-etag\"",
            lastModified = "Mon, 01 Jan 2024 00:00:00 GMT",
        )
        server.enqueue(MockResponse().setResponseCode(304).setHeader("Cache-Control", "max-age=600"))

        val (body, _) = EsiClient.getRaw(endpoint)

        body shouldBe """{"cached":true}"""
        val sentRequest = server.takeRequest()
        sentRequest.getHeader("If-None-Match") shouldBe "\"the-etag\""
        sentRequest.getHeader("If-Modified-Since") shouldBe "Mon, 01 Jan 2024 00:00:00 GMT"
        (EsiCacheManager.getExpiry(endpoint, fullParams)!! > System.currentTimeMillis()) shouldBe true
    }

    @Test
    fun `a 401 with a character id refreshes the token and retries once`() {
        every { SsoAuthManager.ensureTokenFresh(42, any()) } returns "fresh-token"
        server.enqueue(MockResponse().setResponseCode(401))
        server.enqueue(MockResponse().setResponseCode(200).setBody("ok-body").setHeader("Cache-Control", "max-age=300"))

        val (body, _) = EsiClient.getRaw("/test-401/", accessToken = "stale-token", characterId = 42)

        body shouldBe "ok-body"
        server.requestCount shouldBe 2
        server.takeRequest().getHeader("Authorization") shouldBe "Bearer stale-token"
        server.takeRequest().getHeader("Authorization") shouldBe "Bearer fresh-token"
    }

    @Test
    fun `a failing request falls back to stale cached data instead of throwing`() {
        val endpoint = "/test-fallback/"
        val fullParams = mapOf("datasource" to "tranquility")
        EsiCacheManager.save(
            endpoint,
            fullParams,
            data = """{"stale":true}""",
            expiresAtMs = System.currentTimeMillis() - 1_000,
        )
        // EsiThrottleInterceptor retries 5xx up to 3 times (4 total attempts) before giving up.
        repeat(4) { server.enqueue(MockResponse().setResponseCode(503)) }

        val (body, _) = EsiClient.getRaw(endpoint)

        body shouldBe """{"stale":true}"""
    }

    @Test
    fun `resolveNames bisects a 404 batch so one unresolvable id doesn't sink the whole chunk`() {
        // id 3 stands in for e.g. an NPC faction id — /universe/names/ 404s the entire array the
        // moment one id in it isn't a supported category, even though ids 1, 2 and 4 are fine.
        server.enqueue(MockResponse().setResponseCode(404)) // [1,2,3,4]
        server.enqueue(MockResponse().setResponseCode(200).setBody("""[{"id":1,"name":"One"},{"id":2,"name":"Two"}]""")) // [1,2]
        server.enqueue(MockResponse().setResponseCode(404)) // [3,4]
        server.enqueue(MockResponse().setResponseCode(404)) // [3]
        server.enqueue(MockResponse().setResponseCode(200).setBody("""[{"id":4,"name":"Four"}]""")) // [4]

        val result = EsiClient.resolveNames(listOf(1, 2, 3, 4))

        result shouldBe mapOf(1 to "One", 2 to "Two", 4 to "Four")
        server.requestCount shouldBe 5
    }

    @Test
    fun `getRaw serves stale cache without hitting the server when ESI reports the endpoint degraded`() {
        val endpoint = "/test-degraded-stale/"
        val fullParams = mapOf("datasource" to "tranquility")
        EsiCacheManager.save(endpoint, fullParams, data = """{"stale":true}""", expiresAtMs = System.currentTimeMillis() - 1_000)
        every { EsiStatusService.isHealthy(any(), any()) } returns false

        val (body, _) = EsiClient.getRaw(endpoint)

        body shouldBe """{"stale":true}"""
        server.requestCount shouldBe 0
    }

    @Test
    fun `getRaw throws EsiDegradedException when the endpoint is degraded and there is no cached data`() {
        every { EsiStatusService.isHealthy(any(), any()) } returns false

        org.junit.jupiter.api.Assertions.assertThrows(EsiDegradedException::class.java) {
            EsiClient.getRaw("/test-degraded-miss/")
        }
    }

    @Test
    fun `repeated 504s from the game server pause ESI calls and serve cache instead of failing`() {
        val endpoint = "/test-offline-stale/"
        EsiCacheManager.save(
            endpoint,
            mapOf("datasource" to "tranquility"),
            data = """{"stale":true}""",
            expiresAtMs =
                System.currentTimeMillis() - 1_000,
        )
        val timeout = MockResponse().setResponseCode(504).setBody("""{"error":"Timeout contacting tranquility"}""")
        repeat(EsiStatusService.TRIP_AFTER) { server.enqueue(timeout) }

        val (first, _) = EsiClient.getRaw(endpoint)
        EsiStatusService.serverOffline.value shouldBe false // a lone 504 is routine, not an outage
        repeat(EsiStatusService.TRIP_AFTER - 1) { EsiClient.getRaw(endpoint) }
        val (second, _) = EsiClient.getRaw(endpoint)

        first shouldBe """{"stale":true}"""
        second shouldBe first
        // The last call never left the app, and the 504s aren't left behind as failed requests.
        server.requestCount shouldBe EsiStatusService.TRIP_AFTER
        EsiStatusService.serverOffline.value shouldBe true
        RequestQueueManager.requests.value.none { it.status == org.eventt.core.model.RequestStatus.FAILED } shouldBe true
    }

    @Test
    fun `while the server is offline an uncached call fails fast with EsiOfflineException`() {
        repeat(EsiStatusService.TRIP_AFTER) {
            server.enqueue(MockResponse().setResponseCode(504))
            org.junit.jupiter.api.Assertions
                .assertThrows(EsiOfflineException::class.java) { EsiClient.getRaw("/test-offline-a/") }
        }

        org.junit.jupiter.api.Assertions
            .assertThrows(EsiOfflineException::class.java) { EsiClient.getRaw("/test-offline-b/") }
        server.requestCount shouldBe EsiStatusService.TRIP_AFTER
    }

    @Test
    fun `a successful answer clears the offline state`() {
        repeat(EsiStatusService.TRIP_AFTER) { EsiStatusService.reportServerUnavailable() }
        EsiStatusService.resetOfflinePauseForTest()
        server.enqueue(MockResponse().setResponseCode(200).setBody("[]"))

        EsiClient.getRaw("/test-offline-recovered/")

        EsiStatusService.serverOffline.value shouldBe false
    }

    @Test
    fun `getCharacterOrders fetches every page and merges them into one result`() {
        every { SsoAuthManager.ensureTokenFresh(99, any()) } returns "token-99"
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody("""[{"order_id":1}]""")
                .setHeader("X-Pages", "2")
                .setHeader("Cache-Control", "max-age=300"),
        )
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody("""[{"order_id":2}]""")
                .setHeader("X-Pages", "2")
                .setHeader("Cache-Control", "max-age=300"),
        )

        val orders = EsiClient.getCharacterOrders(99)

        orders.map { (it["order_id"] as Number).toInt() } shouldContainExactlyInAnyOrder listOf(1, 2)
        server.requestCount shouldBe 2
    }

    @Test
    fun `a Last-Modified change mid-pagination is logged once, not on every later page`() {
        every { SsoAuthManager.ensureTokenFresh(99, any()) } returns "token-99"
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody("""[{"order_id":1}]""")
                .setHeader("X-Pages", "3")
                .setHeader("Last-Modified", "Mon, 01 Jan 2024 00:00:00 GMT")
                .setHeader("Cache-Control", "max-age=300"),
        )
        // Snapshot rotates once, here — every later page keeps this same new value.
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody("""[{"order_id":2}]""")
                .setHeader("X-Pages", "3")
                .setHeader("Last-Modified", "Mon, 01 Jan 2024 00:05:00 GMT")
                .setHeader("Cache-Control", "max-age=300"),
        )
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody("""[{"order_id":3}]""")
                .setHeader("X-Pages", "3")
                .setHeader("Last-Modified", "Mon, 01 Jan 2024 00:05:00 GMT")
                .setHeader("Cache-Control", "max-age=300"),
        )

        val originalOut = System.out
        val captured = java.io.ByteArrayOutputStream()
        System.setOut(java.io.PrintStream(captured))
        try {
            EsiClient.getCharacterOrders(99)
        } finally {
            System.setOut(originalOut)
        }

        val occurrences = Regex("changed mid-pagination").findAll(captured.toString()).count()
        occurrences shouldBe 1
    }

    @Test
    fun `a second call for the same paginated resource is served from the merged cache`() {
        every { SsoAuthManager.ensureTokenFresh(99, any()) } returns "token-99"
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody("""[{"order_id":1}]""")
                .setHeader("X-Pages", "1")
                .setHeader("Cache-Control", "max-age=300"),
        )

        EsiClient.getCharacterOrders(99)
        val second = EsiClient.getCharacterOrders(99)

        second.map { (it["order_id"] as Number).toInt() } shouldContainExactlyInAnyOrder listOf(1)
        server.requestCount shouldBe 1
    }

    private fun tripOffline() {
        repeat(EsiStatusService.TRIP_AFTER) {
            server.enqueue(MockResponse().setResponseCode(504))
            runCatching { EsiClient.getRaw("/test-trip-offline/") }
        }
        EsiStatusService.serverOffline.value shouldBe true
    }

    private fun cacheStale(
        endpoint: String,
        page: Int?,
        body: String,
    ) = EsiCacheManager.save(
        endpoint,
        buildMap {
            put("datasource", "tranquility")
            page?.let { put("page", it.toString()) }
        },
        data = body,
        expiresAtMs = System.currentTimeMillis() - 1_000,
    )

    @Test
    fun `offline with only stale per-page caches returns every cached page instead of failing`() {
        every { SsoAuthManager.ensureTokenFresh(99, any()) } returns "token-99"
        cacheStale("/characters/99/orders/", 1, """[{"order_id":1}]""")
        cacheStale("/characters/99/orders/", 2, """[{"order_id":2}]""")
        tripOffline()

        val orders = EsiClient.getCharacterOrders(99)

        orders.map { (it["order_id"] as Number).toInt() } shouldContainExactlyInAnyOrder listOf(1, 2)
    }

    @Test
    fun `a stale page 1 serves the merged snapshot, not a leftover page from an older, longer list`() {
        every { SsoAuthManager.ensureTokenFresh(99, any()) } returns "token-99"
        cacheStale("/characters/99/orders/", null, """[{"order_id":1},{"order_id":2}]""") // last full fetch: 2 pages
        cacheStale("/characters/99/orders/", 1, """[{"order_id":1}]""")
        cacheStale("/characters/99/orders/", 2, """[{"order_id":2}]""")
        cacheStale("/characters/99/orders/", 3, """[{"order_id":3}]""") // from an earlier 3-page fetch
        tripOffline()

        val orders = EsiClient.getCharacterOrders(99)

        orders.map { (it["order_id"] as Number).toInt() } shouldContainExactlyInAnyOrder listOf(1, 2)
    }

    private val sampleFitting =
        EsiClient.FittingRequestDto(
            name = "Split 1 - 1.00B ISK",
            description = "Generated by eventt Cargo Splitter",
            shipTypeId = 20185,
            items = listOf(EsiClient.FittingItemDto(typeId = 34, quantity = 100, flag = "Cargo")),
        )

    @Test
    fun `postCharacterFitting posts the fitting and returns the new fitting id`() {
        every { SsoAuthManager.ensureTokenFresh(7, any()) } returns "token-7"
        server.enqueue(MockResponse().setResponseCode(201).setBody("""{"fitting_id":555}"""))

        val fittingId = EsiClient.postCharacterFitting(7, sampleFitting)

        fittingId shouldBe 555
        val sent = server.takeRequest()
        sent.method shouldBe "POST"
        sent.getHeader("Authorization") shouldBe "Bearer token-7"
        sent.body.readUtf8().contains("\"ship_type_id\":20185") shouldBe true
    }

    @Test
    fun `postCharacterFitting retries once on 401 with a refreshed token`() {
        every { SsoAuthManager.ensureTokenFresh(7, any()) } returns "token-7" andThen "fresh-token-7"
        server.enqueue(MockResponse().setResponseCode(401))
        server.enqueue(MockResponse().setResponseCode(201).setBody("""{"fitting_id":556}"""))

        val fittingId = EsiClient.postCharacterFitting(7, sampleFitting)

        fittingId shouldBe 556
        server.requestCount shouldBe 2
        server.takeRequest().getHeader("Authorization") shouldBe "Bearer token-7"
        server.takeRequest().getHeader("Authorization") shouldBe "Bearer fresh-token-7"
    }

    @Test
    fun `postCharacterFitting throws IOException on a non-2xx response`() {
        // 400 is a plain client error — EsiThrottleInterceptor only retries 429/420/5xx, so this
        // returns as-is on the first attempt (unlike 420, which would trigger a 60s real backoff).
        every { SsoAuthManager.ensureTokenFresh(7, any()) } returns "token-7"
        server.enqueue(MockResponse().setResponseCode(400).setBody("invalid fitting"))

        try {
            EsiClient.postCharacterFitting(7, sampleFitting)
            error("expected postCharacterFitting to throw")
        } catch (e: java.io.IOException) {
            e.message?.contains("400") shouldBe true
        }
    }
}
