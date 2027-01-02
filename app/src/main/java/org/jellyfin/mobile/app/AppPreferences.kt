package org.jellyfin.mobile.app

import android.content.Context
import android.content.SharedPreferences
import android.view.WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
import androidx.core.content.edit
import org.jellyfin.mobile.downloads.DownloadMethod
import org.jellyfin.mobile.network.Socks5ProxyConfig
import org.jellyfin.mobile.player.VideoDecodingMode
import org.jellyfin.mobile.player.mediasegments.MediaSegmentAction
import org.jellyfin.mobile.player.mediasegments.toMediaSegmentActionsString
import org.jellyfin.mobile.settings.ExternalPlayerPackage
import org.jellyfin.mobile.settings.VideoPlayerType
import org.jellyfin.mobile.utils.Constants
import org.jellyfin.sdk.model.api.MediaSegmentType

class AppPreferences(context: Context) {
    internal val sharedPreferences: SharedPreferences =
        context.getSharedPreferences("${context.packageName}_preferences", Context.MODE_PRIVATE)

    init {
        migrateSubtitlePreferences()
    }

    @Suppress("SwallowedException")
    private fun migrateSubtitlePreferences() {
        try {
            sharedPreferences.getInt(Constants.PREF_SUBTITLE_OFFSET, 0)
        } catch (_: ClassCastException) {
            val old = sharedPreferences.getString(Constants.PREF_SUBTITLE_OFFSET, null)
            sharedPreferences.edit {
                remove(Constants.PREF_SUBTITLE_OFFSET)
                putInt(Constants.PREF_SUBTITLE_OFFSET, old?.toIntOrNull() ?: DEFAULT_SUBTITLE_OFFSET)
            }
        }
        try {
            sharedPreferences.getInt(Constants.PREF_SUBTITLE_TEXT_SIZE, 0)
        } catch (_: ClassCastException) {
            val old = sharedPreferences.getString(Constants.PREF_SUBTITLE_TEXT_SIZE, null)
            val migrated = when (old) {
                "smaller" -> 13
                "small" -> 15
                "large" -> 22
                "larger" -> 25
                "extra_large" -> 31
                else -> DEFAULT_SUBTITLE_TEXT_SIZE
            }
            sharedPreferences.edit {
                remove(Constants.PREF_SUBTITLE_TEXT_SIZE)
                putInt(Constants.PREF_SUBTITLE_TEXT_SIZE, migrated)
            }
        }
    }

    val endProcessOnExit: Boolean
        get() = sharedPreferences.getBoolean(Constants.PREF_END_PROCESS_ON_EXIT, true)

    val clearCacheOnStartup: Boolean
        get() = sharedPreferences.getBoolean(Constants.PREF_CLEAR_CACHE_ON_STARTUP, true)

    val clearOnlyImageCacheOnStartup: Boolean
        get() = sharedPreferences.getBoolean(Constants.PREF_CLEAR_ONLY_IMAGE_CACHE_ON_STARTUP, false)

    val nativeMaterialUi: Boolean
        get() = sharedPreferences.getBoolean(Constants.PREF_NATIVE_MATERIAL_UI, true)

    val customHostsEnabled: Boolean
        get() = sharedPreferences.getBoolean(Constants.PREF_CUSTOM_HOSTS_ENABLED, false)

    var customHostsEntries: String
        get() = sharedPreferences.getString(Constants.PREF_CUSTOM_HOSTS_ENTRIES, "").orEmpty()
        set(value) = sharedPreferences.edit { putString(Constants.PREF_CUSTOM_HOSTS_ENTRIES, value) }

    val socks5ProxyEnabled: Boolean
        get() = sharedPreferences.getBoolean(Constants.PREF_SOCKS5_PROXY_ENABLED, false)

    val socks5ProxyAutoRoute: Boolean
        get() = sharedPreferences.getBoolean(Constants.PREF_SOCKS5_PROXY_AUTO_ROUTE, false)

    val socks5ProxyHost: String
        get() = sharedPreferences.getString(Constants.PREF_SOCKS5_PROXY_HOST, "").orEmpty()

    val socks5ProxyPort: Int
        get() = sharedPreferences.getInt(Constants.PREF_SOCKS5_PROXY_PORT, 0)

    val socks5ProxyUsername: String
        get() = sharedPreferences.getString(Constants.PREF_SOCKS5_PROXY_USERNAME, "").orEmpty()

    val socks5ProxyPassword: String
        get() = sharedPreferences.getString(Constants.PREF_SOCKS5_PROXY_PASSWORD, "").orEmpty()

    val socks5ProxyIpRules: String
        get() = sharedPreferences.getString(Constants.PREF_SOCKS5_PROXY_IP_RULES, "").orEmpty()

    var socks5ProxyAutoDataSaver: Boolean
        get() = sharedPreferences.getBoolean(Constants.PREF_SOCKS5_PROXY_AUTO_DATA_SAVER, false)
        set(value) = sharedPreferences.edit { putBoolean(Constants.PREF_SOCKS5_PROXY_AUTO_DATA_SAVER, value) }

    var socks5ProxyAutoPreferStrm: Boolean
        get() = sharedPreferences.getBoolean(Constants.PREF_SOCKS5_PROXY_AUTO_PREFER_STRM, false)
        set(value) = sharedPreferences.edit { putBoolean(Constants.PREF_SOCKS5_PROXY_AUTO_PREFER_STRM, value) }

    val hasSocks5ProxyConfig: Boolean
        get() = socks5ProxyHost.isNotBlank() && socks5ProxyPort in 1..MAX_PORT

    fun setSocks5ProxyEnabled(enabled: Boolean) {
        sharedPreferences.edit { putBoolean(Constants.PREF_SOCKS5_PROXY_ENABLED, enabled) }
    }

    fun flush() {
        sharedPreferences.edit(commit = true) {}
    }

    fun saveSocks5Proxy(
        enabled: Boolean,
        config: Socks5ProxyConfig?,
        autoDataSaver: Boolean? = null,
        autoPreferStrm: Boolean? = null,
        ipRules: String? = null,
        autoRoute: Boolean? = null,
    ) {
        sharedPreferences.edit {
            putBoolean(Constants.PREF_SOCKS5_PROXY_ENABLED, enabled && config != null)
            if (autoRoute != null) {
                putBoolean(Constants.PREF_SOCKS5_PROXY_AUTO_ROUTE, autoRoute)
            }
            if (autoDataSaver != null) {
                putBoolean(Constants.PREF_SOCKS5_PROXY_AUTO_DATA_SAVER, autoDataSaver)
            }
            if (autoPreferStrm != null) {
                putBoolean(Constants.PREF_SOCKS5_PROXY_AUTO_PREFER_STRM, autoPreferStrm)
            }
            if (ipRules != null) {
                if (ipRules.isBlank()) {
                    remove(Constants.PREF_SOCKS5_PROXY_IP_RULES)
                } else {
                    putString(Constants.PREF_SOCKS5_PROXY_IP_RULES, ipRules)
                }
            }
            if (config == null) {
                remove(Constants.PREF_SOCKS5_PROXY_HOST)
                remove(Constants.PREF_SOCKS5_PROXY_PORT)
                remove(Constants.PREF_SOCKS5_PROXY_USERNAME)
                remove(Constants.PREF_SOCKS5_PROXY_PASSWORD)
            } else {
                putString(Constants.PREF_SOCKS5_PROXY_HOST, config.host)
                putInt(Constants.PREF_SOCKS5_PROXY_PORT, config.port)
                putString(Constants.PREF_SOCKS5_PROXY_USERNAME, config.username.orEmpty())
                putString(Constants.PREF_SOCKS5_PROXY_PASSWORD, config.password.orEmpty())
            }
        }
    }

    fun registerListener(listener: SharedPreferences.OnSharedPreferenceChangeListener) {
        sharedPreferences.registerOnSharedPreferenceChangeListener(listener)
    }

    fun unregisterListener(listener: SharedPreferences.OnSharedPreferenceChangeListener) {
        sharedPreferences.unregisterOnSharedPreferenceChangeListener(listener)
    }

    var currentServerId: Long?
        get() = sharedPreferences.getLong(Constants.PREF_SERVER_ID, -1).takeIf { it >= 0 }
        set(value) {
            sharedPreferences.edit {
                if (value != null) putLong(Constants.PREF_SERVER_ID, value) else remove(Constants.PREF_SERVER_ID)
            }
        }

    var currentUserId: Long?
        get() = sharedPreferences.getLong(Constants.PREF_USER_ID, -1).takeIf { it >= 0 }
        set(value) {
            sharedPreferences.edit {
                if (value != null) putLong(Constants.PREF_USER_ID, value) else remove(Constants.PREF_USER_ID)
            }
        }

    var ignoreBatteryOptimizations: Boolean
        get() = sharedPreferences.getBoolean(Constants.PREF_IGNORE_BATTERY_OPTIMIZATIONS, false)
        set(value) {
            sharedPreferences.edit {
                putBoolean(Constants.PREF_IGNORE_BATTERY_OPTIMIZATIONS, value)
            }
        }

    var ignoreWebViewChecks: Boolean
        get() = sharedPreferences.getBoolean(Constants.PREF_IGNORE_WEBVIEW_CHECKS, false)
        set(value) {
            sharedPreferences.edit {
                putBoolean(Constants.PREF_IGNORE_WEBVIEW_CHECKS, value)
            }
        }

    var ignoreBluetoothPermission: Boolean
        get() = sharedPreferences.getBoolean(Constants.PREF_IGNORE_BLUETOOTH_PERMISSION, false)
        set(value) {
            sharedPreferences.edit {
                putBoolean(Constants.PREF_IGNORE_BLUETOOTH_PERMISSION, value)
            }
        }

    var downloadMethod: DownloadMethod
        get() = DownloadMethod.fromInt(sharedPreferences.getInt(Constants.PREF_DOWNLOAD_METHOD, -1)) ?: DownloadMethod.DEFAULT
        set(value) {
            sharedPreferences.edit {
                putInt(Constants.PREF_DOWNLOAD_METHOD, value.intValue)
            }
        }

    var storageLocation: String?
        get() = sharedPreferences.getString(Constants.PREF_STORAGE_LOCATION, null)
        set(value) {
            sharedPreferences.edit {
                if (value == null) {
                    remove(Constants.PREF_STORAGE_LOCATION)
                } else {
                    putString(Constants.PREF_STORAGE_LOCATION, value)
                }
            }
        }

    /**
     * The actions to take for each media segment type. Managed by the MediaSegmentRepository.
     */
    var mediaSegmentActions: String
        get() = sharedPreferences.getString(
            Constants.PREF_MEDIA_SEGMENT_ACTIONS,
            mapOf(
                MediaSegmentType.INTRO to MediaSegmentAction.ASK_TO_SKIP,
                MediaSegmentType.OUTRO to MediaSegmentAction.ASK_TO_SKIP,
            ).toMediaSegmentActionsString(),
        )!!
        set(value) = sharedPreferences.edit { putString(Constants.PREF_MEDIA_SEGMENT_ACTIONS, value) }

    val musicNotificationAlwaysDismissible: Boolean
        get() = sharedPreferences.getBoolean(Constants.PREF_MUSIC_NOTIFICATION_ALWAYS_DISMISSIBLE, false)

    val webMediaSessionEnabled: Boolean
        get() = sharedPreferences.getBoolean(Constants.PREF_WEB_MEDIA_SESSION, false)

    val hideVideoMediaControls: Boolean
        get() = sharedPreferences.getBoolean(Constants.PREF_HIDE_VIDEO_MEDIA_CONTROLS, true)

    @VideoPlayerType
    var videoPlayerType: String
        get() = sharedPreferences.getString(Constants.PREF_VIDEO_PLAYER_TYPE, null) ?: VideoPlayerType.WEB_PLAYER
        set(value) = sharedPreferences.edit { putString(Constants.PREF_VIDEO_PLAYER_TYPE, value) }

    val periodicPlaybackReporting: Boolean
        get() = sharedPreferences.getBoolean(Constants.PREF_PERIODIC_PLAYBACK_REPORTING, true)

    val playbackReportIntervalSeconds: Int
        get() = sharedPreferences.getInt(
            Constants.PREF_PLAYBACK_REPORT_INTERVAL,
            Constants.DEFAULT_PLAYBACK_REPORT_INTERVAL_SECONDS,
        ).coerceIn(Constants.PLAYBACK_REPORT_INTERVAL_SECONDS)

    val pauseResumePlaybackReporting: Boolean
        get() = sharedPreferences.getBoolean(Constants.PREF_PAUSE_RESUME_PLAYBACK_REPORTING, true)

    val exoPlayerStartLandscapeVideoInLandscape: Boolean
        get() = sharedPreferences.getBoolean(Constants.PREF_EXOPLAYER_START_LANDSCAPE_VIDEO_IN_LANDSCAPE, false)

    val exoPlayerAllowSwipeGestures: Boolean
        get() = sharedPreferences.getBoolean(Constants.PREF_EXOPLAYER_ALLOW_SWIPE_GESTURES, true)

    val exoPlayerAllowPressSpeedUp: Boolean
        get() = sharedPreferences.getBoolean(Constants.PREF_EXOPLAYER_ALLOW_PRESS_SPEED_UP, true)

    val exoPlayerRememberBrightness: Boolean
        get() = sharedPreferences.getBoolean(Constants.PREF_EXOPLAYER_REMEMBER_BRIGHTNESS, false)

    var exoPlayerBrightness: Float
        get() = sharedPreferences.getFloat(Constants.PREF_EXOPLAYER_BRIGHTNESS, BRIGHTNESS_OVERRIDE_NONE)
        set(value) {
            sharedPreferences.edit {
                putFloat(Constants.PREF_EXOPLAYER_BRIGHTNESS, value)
            }
        }

    val exoPlayerAllowBackgroundAudio: Boolean
        get() = sharedPreferences.getBoolean(Constants.PREF_EXOPLAYER_ALLOW_BACKGROUND_AUDIO, false)

    val exoPlayerAllowHorizontalGesture: Boolean
        get() = sharedPreferences.getBoolean(Constants.PREF_EXOPLAYER_ALLOW_HORIZONTAL_GESTURE, true)

    val exoPlayerDirectPlayAss: Boolean
        get() = sharedPreferences.getBoolean(Constants.PREF_EXOPLAYER_DIRECT_PLAY_ASS, false)

    val exoPlayerNetworkBuffer: String
        get() = sharedPreferences.getString(Constants.PREF_EXOPLAYER_NETWORK_BUFFER, Constants.NETWORK_BUFFER_AUTO)!!

    @ExternalPlayerPackage
    var externalPlayerApp: String
        get() = sharedPreferences.getString(Constants.PREF_EXTERNAL_PLAYER_APP, ExternalPlayerPackage.SYSTEM_DEFAULT)!!
        set(value) = sharedPreferences.edit { putString(Constants.PREF_EXTERNAL_PLAYER_APP, value) }

    val videoProxyEnabled: Boolean
        get() = sharedPreferences.getBoolean(Constants.PREF_VIDEO_PROXY_ENABLED, false)

    var videoProxyDecodingMode: VideoDecodingMode
        get() {
            val saved = sharedPreferences.getString(Constants.PREF_VIDEO_PROXY_DECODING_MODE, null)
            return VideoDecodingMode.entries.firstOrNull { it.name == saved }
                ?: if (sharedPreferences.getBoolean(Constants.PREF_VIDEO_PROXY_HARDWARE_DECODING, true)) {
                    VideoDecodingMode.PREFER_HARDWARE
                } else {
                    VideoDecodingMode.FORCE_SOFTWARE
                }
        }
        set(value) = sharedPreferences.edit {
            putString(Constants.PREF_VIDEO_PROXY_DECODING_MODE, value.name)
            remove(Constants.PREF_VIDEO_PROXY_HARDWARE_DECODING)
        }

    val npuEnhancementEnabled: Boolean
        get() = sharedPreferences.getBoolean(Constants.PREF_NPU_ENHANCEMENT, false)

    val npuIgnoreFrameBudget: Boolean
        get() = sharedPreferences.getBoolean(Constants.PREF_NPU_IGNORE_FRAME_BUDGET, false)

    val videoProxyForceHwWebFallback: Boolean
        get() = sharedPreferences.getBoolean(
            Constants.PREF_VIDEO_PROXY_FORCE_HW_WEB_FALLBACK,
            DEFAULT_VIDEO_PROXY_FORCE_HW_WEB_FALLBACK,
        )

    var videoProxyVolume: Int
        get() = sharedPreferences.getInt(Constants.PREF_VIDEO_PROXY_VOLUME, DEFAULT_VIDEO_PROXY_VOLUME)
            .coerceIn(0, MAX_VIDEO_PROXY_VOLUME)
        set(value) = sharedPreferences.edit {
            putInt(Constants.PREF_VIDEO_PROXY_VOLUME, value.coerceIn(0, MAX_VIDEO_PROXY_VOLUME))
        }

    val subtitleOffset: Int
        get() = sharedPreferences.getInt(Constants.PREF_SUBTITLE_OFFSET, DEFAULT_SUBTITLE_OFFSET)

    val subtitleFont: String
        get() = sharedPreferences.getString(Constants.PREF_SUBTITLE_FONT, "default") ?: "default"

    val subtitleTextSize: Int
        get() = sharedPreferences.getInt(Constants.PREF_SUBTITLE_TEXT_SIZE, DEFAULT_SUBTITLE_TEXT_SIZE)

    var webViewImageCacheMaxSizeMb: Int
        get() = sharedPreferences.getInt(
            Constants.PREF_WEBVIEW_IMAGE_CACHE_MAX_SIZE_MB,
            DEFAULT_WEBVIEW_IMAGE_CACHE_MAX_SIZE_MB,
        ).coerceAtLeast(WEBVIEW_IMAGE_CACHE_DISABLED_MB)
        set(value) = sharedPreferences.edit {
            putInt(
                Constants.PREF_WEBVIEW_IMAGE_CACHE_MAX_SIZE_MB,
                value.coerceAtLeast(WEBVIEW_IMAGE_CACHE_DISABLED_MB),
            )
        }

    val subtitleBackground: String
        get() = sharedPreferences.getString(Constants.PREF_SUBTITLE_BACKGROUND, "transparent") ?: "transparent"

    companion object {
        const val DEFAULT_VIDEO_PROXY_FORCE_HW_WEB_FALLBACK = true
        const val DEFAULT_VIDEO_PROXY_VOLUME = 100
        const val MAX_VIDEO_PROXY_VOLUME = 200
        const val DEFAULT_SUBTITLE_OFFSET = 24
        const val DEFAULT_SUBTITLE_TEXT_SIZE = 18
        const val DEFAULT_WEBVIEW_IMAGE_CACHE_MAX_SIZE_MB = 512
        const val WEBVIEW_IMAGE_CACHE_DISABLED_MB = 0
        private const val MAX_PORT = 65_535
    }
}
