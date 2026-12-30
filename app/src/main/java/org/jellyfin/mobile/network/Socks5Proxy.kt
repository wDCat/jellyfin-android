package org.jellyfin.mobile.network

import android.content.SharedPreferences
import org.jellyfin.mobile.app.AppPreferences
import org.jellyfin.mobile.utils.Constants
import timber.log.Timber
import java.util.concurrent.CopyOnWriteArrayList

/** Shared SOCKS5 proxy configuration observed by OkHttp, WebView, ExoPlayer, and fallback HTTP clients. */
class Socks5Proxy(private val preferences: AppPreferences) {
    @Volatile
    var config: Socks5ProxyConfig? = readActiveConfig()
        private set

    val savedConfig: Socks5ProxyConfig?
        get() = readSavedConfig()

    val automaticRouteEnabled: Boolean
        get() = preferences.socks5ProxyEnabled && preferences.socks5ProxyAutoRoute

    private val listeners = CopyOnWriteArrayList<() -> Unit>()
    private val trackedKeys = setOf(
        Constants.PREF_SOCKS5_PROXY_ENABLED,
        Constants.PREF_SOCKS5_PROXY_AUTO_ROUTE,
        Constants.PREF_SOCKS5_PROXY_HOST,
        Constants.PREF_SOCKS5_PROXY_PORT,
        Constants.PREF_SOCKS5_PROXY_USERNAME,
        Constants.PREF_SOCKS5_PROXY_PASSWORD,
        Constants.PREF_SOCKS5_PROXY_IP_RULES,
    )
    private val preferenceListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key in trackedKeys) {
            updateConfig(readActiveConfig())
        }
    }

    init {
        preferences.registerListener(preferenceListener)
    }

    fun addListener(listener: () -> Unit) {
        listeners.add(listener)
    }

    fun prepareAutomaticRoute(): Socks5ProxyConfig? {
        if (!automaticRouteEnabled) return null
        return readActiveConfig()?.also(::updateConfig)
    }

    fun preferDirectForStartup(expectedConfig: Socks5ProxyConfig): Boolean {
        if (!automaticRouteEnabled || config != expectedConfig) return false
        updateConfig(null)
        return true
    }

    fun restoreSavedRoute() {
        updateConfig(readActiveConfig())
    }

    private fun updateConfig(updated: Socks5ProxyConfig?) {
        if (updated == config) return
        Socks5Connector.clearCapabilities()
        config = updated
        listeners.forEach { it() }
    }

    private fun readActiveConfig(): Socks5ProxyConfig? =
        if (preferences.socks5ProxyEnabled) readSavedConfig() else null

    private fun readSavedConfig(): Socks5ProxyConfig? {
        if (!preferences.hasSocks5ProxyConfig) return null
        val ipRules = try {
            Socks5IpRuleParser.parse(preferences.socks5ProxyIpRules)
        } catch (exception: IllegalArgumentException) {
            Timber.e(exception, "Invalid saved SOCKS5 proxy IP/CIDR rules")
            emptyList()
        }
        return try {
            Socks5ProxyParser.parseFields(
                host = preferences.socks5ProxyHost,
                port = preferences.socks5ProxyPort.toString(),
                username = preferences.socks5ProxyUsername,
                password = preferences.socks5ProxyPassword,
                ipRules = ipRules,
            )
        } catch (exception: IllegalArgumentException) {
            Timber.e(exception, "Invalid saved SOCKS5 proxy configuration")
            null
        }
    }
}
