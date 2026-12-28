package org.eventt.core.database

enum class ProxyType(
    val key: String,
) {
    HTTP("http"),
    SOCKS5("socks5"),
}

data class ProxyConfig(
    val enabled: Boolean = false,
    val type: ProxyType = ProxyType.HTTP,
    val host: String = "",
    val port: Int = 0,
    val username: String = "",
    val password: String = "",
) {
    val isUsable: Boolean
        get() = enabled && host.isNotBlank() && port in 1..65535
}

/** Network proxy settings (Settings → General), stored in the `settings` key/value table. */
object ProxySettings {
    private const val ENABLED_KEY = "net.proxy.enabled"
    private const val TYPE_KEY = "net.proxy.type"
    private const val HOST_KEY = "net.proxy.host"
    private const val PORT_KEY = "net.proxy.port"
    private const val USERNAME_KEY = "net.proxy.username"
    private const val PASSWORD_KEY = "net.proxy.password"

    fun get(): ProxyConfig =
        ProxyConfig(
            enabled = StaticDataDao.getSetting(ENABLED_KEY) == "true",
            type = ProxyType.entries.find { it.key == StaticDataDao.getSetting(TYPE_KEY) } ?: ProxyType.HTTP,
            host = StaticDataDao.getSetting(HOST_KEY).orEmpty(),
            port = StaticDataDao.getSetting(PORT_KEY)?.toIntOrNull() ?: 0,
            username = StaticDataDao.getSetting(USERNAME_KEY).orEmpty(),
            password =
                StaticDataDao
                    .getSetting(PASSWORD_KEY)
                    ?.takeIf { it.isNotEmpty() }
                    ?.let { TokenCrypto.decrypt(it) }
                    .orEmpty(),
        )

    fun setEnabled(enabled: Boolean) = StaticDataDao.setSetting(ENABLED_KEY, enabled.toString())

    fun setType(type: ProxyType) = StaticDataDao.setSetting(TYPE_KEY, type.key)

    fun setHost(host: String) = StaticDataDao.setSetting(HOST_KEY, host)

    fun setPort(port: Int) = StaticDataDao.setSetting(PORT_KEY, port.toString())

    fun setUsername(username: String) = StaticDataDao.setSetting(USERNAME_KEY, username)

    /** Encrypted at rest with [TokenCrypto], same as OAuth tokens. An empty password is stored as "". */
    fun setPassword(password: String) =
        StaticDataDao.setSetting(PASSWORD_KEY, if (password.isEmpty()) "" else TokenCrypto.encrypt(password))
}
