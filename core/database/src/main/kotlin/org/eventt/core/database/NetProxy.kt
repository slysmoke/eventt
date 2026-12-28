package org.eventt.core.database

import java.net.Authenticator
import java.net.InetSocketAddress
import java.net.PasswordAuthentication
import java.net.Proxy
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Resolved runtime proxy state shared by every HTTP client in the app.
 *
 * OkHttp clients read [current] when they are built and register a rebuild callback via
 * [addListener] (wired in Main.kt), so a settings change takes effect without a restart.
 * SOCKS5 username/password auth (RFC 1929) goes through the JVM-wide [Authenticator], installed
 * while a SOCKS5 proxy with credentials is active and cleared otherwise — without one the JDK
 * sends `user.name` with an empty password instead.
 */
object NetProxy {
    class Resolved(
        val javaProxy: Proxy,
        /** Pre-computed `Proxy-Authorization` value for HTTP proxies with credentials; null otherwise. */
        val authHeader: String?,
        val snapshot: ProxyConfig,
    )

    /** Currently applied proxy, or null for a direct connection. */
    @Volatile
    var current: Resolved? = null
        private set

    private val listeners = CopyOnWriteArrayList<() -> Unit>()

    /** Call once at startup, after the database is initialized. Does not notify listeners. */
    fun initFromSettings() = apply(ProxySettings.get(), notify = false)

    fun addListener(listener: () -> Unit) {
        listeners.add(listener)
    }

    @Synchronized
    fun apply(config: ProxyConfig) = apply(config, notify = true)

    @Synchronized
    private fun apply(
        config: ProxyConfig,
        notify: Boolean,
    ) {
        val resolved = resolve(config)
        if (resolved?.snapshot == current?.snapshot) return
        installAuthenticator(resolved)
        current = resolved
        if (notify) listeners.forEach { it() }
    }

    private fun resolve(config: ProxyConfig): Resolved? {
        if (!config.isUsable) return null
        val type = if (config.type == ProxyType.SOCKS5) Proxy.Type.SOCKS else Proxy.Type.HTTP
        val authHeader =
            if (config.type == ProxyType.HTTP && config.username.isNotBlank()) {
                val raw = "${config.username}:${config.password}".toByteArray(Charsets.UTF_8)
                "Basic " + Base64.getEncoder().encodeToString(raw)
            } else {
                null
            }
        return Resolved(Proxy(type, InetSocketAddress(config.host, config.port)), authHeader, config)
    }

    private fun installAuthenticator(resolved: Resolved?) {
        val config = resolved?.snapshot
        if (config != null && config.type == ProxyType.SOCKS5 && config.username.isNotBlank()) {
            val port = config.port
            Authenticator.setDefault(
                object : Authenticator() {
                    override fun getPasswordAuthentication(): PasswordAuthentication? =
                        if (requestingProtocol == "SOCKS5" && requestingPort == port) {
                            PasswordAuthentication(config.username, config.password.toCharArray())
                        } else {
                            null
                        }
                },
            )
        } else {
            Authenticator.setDefault(null)
        }
    }
}
