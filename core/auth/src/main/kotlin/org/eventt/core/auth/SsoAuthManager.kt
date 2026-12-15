package org.eventt.core.auth

import com.sun.net.httpserver.HttpServer
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.eventt.auth.generated.resources.*
import org.eventt.core.database.CharacterDao
import org.eventt.core.database.DatabaseManager
import org.eventt.core.http.EveHttpClient
import org.eventt.core.model.CharacterModel
import org.eventt.core.model.stringBlocking
import java.awt.Desktop
import java.net.BindException
import java.net.InetSocketAddress
import java.net.URI
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

private const val ESI_SSO_URL = "https://login.eveonline.com/v2/oauth"
private const val ESI_VERIFY_URL = "https://login.eveonline.com/oauth/verify"

@Serializable
data class TokenResponse(
    val access_token: String,
    val token_type: String = "Bearer",
    val expires_in: Int,
    val refresh_token: String,
)

object SsoAuthManager {
    // Public/native client (PKCE) — no client secret. An app registered as a "confidential"
    // client on developers.eveonline.com must be switched to PKCE/native for this to work.
    private const val CLIENT_ID = "9bacf8234c4b41888f00b084413868c0"
    private const val CALLBACK_URL = "http://localhost:8000/callback"

    // Kept in sync with what EsiClient.kt actually calls — the SSO authorize request is a GET
    // with the scope list in the query string, and CCP's front end rejects it with a plain
    // "400: request headers too long" once the encoded scope string plus the browser's
    // accumulated login.eveonline.com session cookies push the request over its header-size
    // limit. Requesting every ESI scope in existence (69 of them, ~2.4KB encoded) tipped that
    // over; only request scopes an endpoint below actually uses.
    private val SCOPES =
        listOf(
            "esi-location.read_location.v1",
            "esi-universe.read_structures.v1",
            "esi-markets.structure_markets.v1",
            "esi-assets.read_assets.v1",
            "esi-assets.read_corporation_assets.v1",
            "esi-markets.read_character_orders.v1",
            "esi-markets.read_corporation_orders.v1",
            "esi-wallet.read_character_wallet.v1",
            "esi-wallet.read_corporation_wallet.v1",
            "esi-wallet.read_corporation_wallets.v1",
            "esi-contracts.read_character_contracts.v1",
            "esi-contracts.read_corporation_contracts.v1",
            "esi-fittings.write_fittings.v1",
            "esi-ui.open_window.v1",
        ).joinToString(" ")

    private var server: HttpServer? = null
    private var serverExecutor: ExecutorService? = null

    // One refresh at a time per character: parallel ESI calls hitting an expiring token would each
    // POST /token, and SSO rotates the refresh token -- an older one written last could log the
    // character out.
    private val refreshLocks = ConcurrentHashMap<Int, Any>()

    @Volatile
    private var authResult: AuthResult? = null

    @Volatile
    private var codeVerifier: String? = null

    // The CSRF nonce sent in the authorize request — a callback whose state doesn't match this
    // (wrong value, or none at all) is rejected before the code is ever exchanged. The callback
    // server listens on localhost:8000 for the whole auth window, so without this check any local
    // process (or a stale/duplicate callback from an abandoned prior attempt) hitting that port
    // with a code param would get it exchanged and bound to the app.
    @Volatile
    private var expectedState: String? = null
    private val lock = Any()

    data class AuthResult(
        val success: Boolean,
        val character: CharacterModel? = null,
        val error: String? = null,
    )

    fun startAuth(): AuthResult {
        val state =
            java.util.UUID
                .randomUUID()
                .toString()
        val verifier = generateCodeVerifier()
        codeVerifier = verifier
        expectedState = state
        authResult = null

        try {
            startCallbackServer()
        } catch (e: BindException) {
            println("[Auth] Port 8000 busy: ${e.message}")
            codeVerifier = null
            expectedState = null
            return AuthResult(success = false, error = stringBlocking(Res.string.auth_port_busy))
        }

        // Properly encode for OAuth2: scope uses space-separated, redirect uses percent-encoding
        val encodedScopes = java.net.URLEncoder.encode(SCOPES, "UTF-8")
        val encodedRedirect = java.net.URLEncoder.encode(CALLBACK_URL, "UTF-8")
        val challenge = codeChallenge(verifier)
        val authUrl =
            "$ESI_SSO_URL/authorize?response_type=code&redirect_uri=$encodedRedirect&client_id=$CLIENT_ID" +
                "&scope=$encodedScopes&state=$state&code_challenge=$challenge&code_challenge_method=S256"

        println("[Auth] SSO URL: $ESI_SSO_URL/authorize")
        println("[Auth] Client ID: $CLIENT_ID")
        println("[Auth] Redirect URI: $CALLBACK_URL")
        println("[Auth] State: $state")
        println("[Auth] Scopes: ${SCOPES.split(" ").size} scopes")

        try {
            if (Desktop.isDesktopSupported()) {
                println("[Auth] Opening browser...")
                Desktop.getDesktop().browse(URI(authUrl))
            } else {
                println("[Auth] Desktop not supported. Open this URL in your browser:")
                println("[Auth] $authUrl")
            }
        } catch (e: Exception) {
            println("[Auth] Could not open browser: ${e.message}")
            println("[Auth] Open this URL manually: $authUrl")
        }

        // Wait for callback (max 5 minutes)
        var waited = 0L
        while (authResult == null && waited < 300_000) {
            Thread.sleep(500)
            waited += 500
            if (waited % 10000L == 0L) {
                println("[Auth] Waiting for browser callback... (${waited / 1000}s)")
            }
        }

        stopServer()

        return authResult ?: run {
            println("[Auth] Auth timed out after 5 minutes")
            AuthResult(success = false, error = stringBlocking(Res.string.auth_timeout))
        }
    }

    /** The dialog's Cancel: ends the wait in [startAuth] and closes port 8000, so a late callback adds nothing. */
    fun cancelAuth() {
        synchronized(lock) {
            expectedState = null
            if (authResult == null) authResult = AuthResult(success = false)
        }
        stopServer()
    }

    fun refreshToken(refreshToken: String): TokenResponse? {
        val client = EveHttpClient.getClient()

        val encodedRefreshToken = java.net.URLEncoder.encode(refreshToken, "UTF-8")
        val body = "grant_type=refresh_token&refresh_token=$encodedRefreshToken&client_id=$CLIENT_ID"
        val requestBody = body.toRequestBody("application/x-www-form-urlencoded".toMediaType())

        val request =
            Request
                .Builder()
                .url("$ESI_SSO_URL/token")
                .post(requestBody)
                .header("Host", "login.eveonline.com")
                .build()

        return client.newCall(request).execute().use { response ->
            if (response.isSuccessful) {
                val json = Json { ignoreUnknownKeys = true }
                json.decodeFromString<TokenResponse>(response.body.string())
            } else {
                val errorBody = response.body.string()
                println("[Auth] Token refresh failed: ${response.code} — $errorBody")
                null
            }
        }
    }

    fun verifyToken(accessToken: String): CharacterInfo? {
        val client = EveHttpClient.getClient()

        val request =
            Request
                .Builder()
                .url(ESI_VERIFY_URL)
                .header("Authorization", "Bearer $accessToken")
                .build()

        return client.newCall(request).execute().use { response ->
            if (response.isSuccessful) {
                val json = Json { ignoreUnknownKeys = true }
                val body = response.body.string()
                runCatching {
                    json.decodeFromString<CharacterInfo>(body)
                }.getOrNull()
            } else {
                println("[Auth] Token verification failed: ${response.code}")
                null
            }
        }
    }

    /**
     * A usable access token, refreshed when it's within a minute of expiry. [rejected] = the token
     * ESI just answered 401 to: refresh even though the stored expiry says it's still good (revoked
     * server-side) -- unless another call already replaced it, then that newer token is returned.
     */
    fun ensureTokenFresh(
        characterId: Int,
        rejected: String? = null,
    ): String? =
        synchronized(refreshLocks.getOrPut(characterId) { Any() }) {
            // Read inside the lock: a caller that waited here usually finds the token a parallel call just refreshed.
            val now = System.currentTimeMillis()
            val stored = CharacterDao.getAccessToken(characterId)
            val stillValid = CharacterDao.getTokenExpiry(characterId) - now > 60_000
            if (stillValid && (rejected == null || stored != rejected)) return stored

            val refreshToken = runCatching { CharacterDao.getById(characterId)?.refreshToken }.getOrNull() ?: return null
            val tokenResponse = refreshToken(refreshToken) ?: return null

            // Both tokens in one transaction: a new access token next to an old, already-rotated
            // refresh token would fail the next refresh and force a fresh login.
            DatabaseManager.transaction {
                CharacterDao.updateToken(characterId, tokenResponse.access_token, now + (tokenResponse.expires_in * 1000L))
                CharacterDao.updateRefreshToken(characterId, tokenResponse.refresh_token)
            }
            tokenResponse.access_token
        }

    @Serializable
    data class CharacterInfo(
        val CharacterID: Int,
        val CharacterName: String,
        val ExpiresOn: String,
        val Scopes: String,
        val TokenType: String,
        val CharacterOwnerHash: String,
        val IntellectualProperty: String,
    )

    private fun startCallbackServer() {
        // Stop any existing server first
        stopServer()

        val srv = HttpServer.create(InetSocketAddress("127.0.0.1", 8000), 0)
        server = srv

        println("[Auth] Callback server started on http://127.0.0.1:8000")

        srv.createContext("/callback") { exchange ->
            val responseHeaders = mapOf("Content-Type" to "text/html; charset=utf-8")
            // Anything thrown here (network, bad JSON, SQLite) is dropped by HttpServer: without this
            // the browser gets a reset and startAuth waits out its 5 minutes, then blames the browser.
            try {
                handleCallback(exchange, responseHeaders)
            } catch (e: Exception) {
                println("[Auth] Callback failed: ${e.message}")
                synchronized(lock) {
                    if (authResult == null) authResult = AuthResult(success = false, error = e.message ?: e.javaClass.simpleName)
                }
                runCatching { sendResponse(exchange, 500, stringBlocking(Res.string.html_auth_failed, e.message ?: ""), responseHeaders) }
            }
        }

        // Daemon, and shut down with the server: a leftover non-daemon worker kept the JVM alive after the window closed.
        val executor = Executors.newSingleThreadExecutor { r -> Thread(r, "sso-callback").apply { isDaemon = true } }
        serverExecutor = executor
        srv.setExecutor(executor)
        srv.start()
    }

    private fun handleCallback(
        exchange: com.sun.net.httpserver.HttpExchange,
        responseHeaders: Map<String, String>,
    ) {
        run {
            // rawQuery: getQuery() has already decoded %XX, and decoding twice corrupts a '+' or '&' in the code.
            val query = exchange.requestURI.rawQuery ?: ""
            val params = parseQueryString(query)

            println("[Auth] Callback received: $query")

            val error = params["error"]
            val code = params["code"]
            val state = params["state"]

            // The state is spent by the first callback that carries it: a reload or duplicate navigation
            // would otherwise re-exchange a used code and overwrite a success with a failure.
            val accepted =
                synchronized(lock) {
                    (state != null && state == expectedState).also { if (it) expectedState = null }
                }
            if (!accepted) {
                sendResponse(exchange, 400, stringBlocking(Res.string.html_invalid_state), responseHeaders)
                println("[Auth] State mismatch or already used — got ${state?.take(8)} — rejecting callback")
                return
            }

            if (error != null) {
                val html = stringBlocking(Res.string.html_auth_failed, error)
                sendResponse(exchange, 200, html, responseHeaders)
                synchronized(lock) {
                    authResult = AuthResult(success = false, error = stringBlocking(Res.string.sso_error, error))
                }
                println("[Auth] SSO error: $error")
                return
            }

            if (code != null) {
                println("[Auth] Received authorization code: ${code.take(10)}...")
                val character = exchangeCodeForToken(code)
                if (character != null) {
                    CharacterDao.insert(character)
                    val html =
                        stringBlocking(Res.string.html_auth_ok, character.name)
                    sendResponse(exchange, 200, html, responseHeaders)
                    synchronized(lock) {
                        authResult = AuthResult(success = true, character = character)
                    }
                    println("[Auth] Auth successful: ${character.name} (ID: ${character.id})")
                } else {
                    val html =
                        stringBlocking(Res.string.html_exchange_failed)
                    sendResponse(exchange, 200, html, responseHeaders)
                    synchronized(lock) {
                        authResult = AuthResult(success = false, error = stringBlocking(Res.string.token_exchange_failed))
                    }
                    println("[Auth] Token exchange failed for code: ${code.take(10)}...")
                }
            } else {
                val html =
                    stringBlocking(Res.string.html_no_code)
                sendResponse(exchange, 200, html, responseHeaders)
                synchronized(lock) {
                    authResult = AuthResult(success = false, error = stringBlocking(Res.string.no_auth_code))
                }
                println("[Auth] No authorization code in callback")
            }
        }
    }

    private fun stopServer() {
        server?.stop(1)
        server = null
        serverExecutor?.shutdown()
        serverExecutor = null
    }

    private fun exchangeCodeForToken(code: String): CharacterModel? {
        val client = EveHttpClient.getClient()
        val verifier = codeVerifier

        if (verifier == null) {
            println("[Auth] No code_verifier for this session — was startAuth() called?")
            return null
        }

        val encodedRedirect = java.net.URLEncoder.encode(CALLBACK_URL, "UTF-8")
        val encodedCode = java.net.URLEncoder.encode(code, "UTF-8")
        val body =
            "grant_type=authorization_code&code=$encodedCode&redirect_uri=$encodedRedirect" +
                "&client_id=$CLIENT_ID&code_verifier=$verifier"

        println("[Auth] Exchanging code for token...")
        println("[Auth] Redirect URI (encoded): $encodedRedirect")

        val request =
            Request
                .Builder()
                .url("$ESI_SSO_URL/token")
                .post(body.toRequestBody("application/x-www-form-urlencoded".toMediaType()))
                .header("Host", "login.eveonline.com")
                .header("Content-Type", "application/x-www-form-urlencoded")
                .build()

        return client.newCall(request).execute().use { response ->
            val responseBody = response.body.string()
            if (response.isSuccessful) {
                println("[Auth] Token exchange successful")
                val json = Json { ignoreUnknownKeys = true }
                val tokenResponse = json.decodeFromString<TokenResponse>(responseBody)

                val charInfo = verifyToken(tokenResponse.access_token)
                if (charInfo != null) {
                    val expiresAt = System.currentTimeMillis() + (tokenResponse.expires_in * 1000L)
                    println("[Auth] Character: ${charInfo.CharacterName} (ID: ${charInfo.CharacterID})")
                    CharacterModel(
                        id = charInfo.CharacterID,
                        name = charInfo.CharacterName,
                        refreshToken = tokenResponse.refresh_token,
                        accessToken = tokenResponse.access_token,
                        tokenExpiry = expiresAt,
                    )
                } else {
                    println("[Auth] Token verify failed after successful exchange")
                    null
                }
            } else {
                println("[Auth] Token exchange FAILED: HTTP ${response.code}")
                println("[Auth] Response: $responseBody")
                null
            }
        }
    }

    // PKCE (RFC 7636): a fresh, high-entropy verifier per auth attempt, sent to the token
    // endpoint in place of a client secret; only its SHA-256 hash is exposed in the browser URL.
    internal fun generateCodeVerifier(): String {
        val bytes = ByteArray(32)
        java.security.SecureRandom().nextBytes(bytes)
        return java.util.Base64
            .getUrlEncoder()
            .withoutPadding()
            .encodeToString(bytes)
    }

    internal fun codeChallenge(verifier: String): String {
        val digest =
            java.security.MessageDigest
                .getInstance("SHA-256")
                .digest(verifier.toByteArray(Charsets.US_ASCII))
        return java.util.Base64
            .getUrlEncoder()
            .withoutPadding()
            .encodeToString(digest)
    }

    internal fun parseQueryString(query: String): Map<String, String> =
        query
            .split("&")
            .mapNotNull { pair ->
                val idx = pair.indexOf('=')
                if (idx > 0) {
                    java.net.URLDecoder.decode(pair.substring(0, idx), "UTF-8") to
                        java.net.URLDecoder.decode(pair.substring(idx + 1), "UTF-8")
                } else {
                    null
                }
            }.toMap()

    private fun sendResponse(
        exchange: com.sun.net.httpserver.HttpExchange,
        code: Int,
        body: String,
        headers: Map<String, String>,
    ) {
        val bytes = body.toByteArray()
        headers.forEach { (key, value) -> exchange.responseHeaders.add(key, value) }
        exchange.sendResponseHeaders(code, bytes.size.toLong())
        exchange.responseBody.write(bytes)
        exchange.close()
    }
}
