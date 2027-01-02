package org.jellyfin.mobile.settings

import android.Manifest
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.InputType
import android.text.format.Formatter
import android.util.Size
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
import android.widget.ArrayAdapter
import android.widget.LinearLayout
import android.widget.Spinner
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import androidx.core.os.bundleOf
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.core.view.updatePadding
import androidx.annotation.StringRes
import androidx.core.widget.NestedScrollView
import androidx.fragment.app.Fragment
import androidx.fragment.app.add
import androidx.lifecycle.lifecycleScope
import androidx.webkit.WebViewFeature
import com.google.android.material.color.MaterialColors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.jellyfin.mobile.BuildConfig
import org.jellyfin.mobile.MainActivity
import org.jellyfin.mobile.R
import org.jellyfin.mobile.app.AppPreferences
import org.jellyfin.mobile.app.StorageManager
import org.jellyfin.mobile.databinding.FragmentSettingsBinding
import org.jellyfin.mobile.downloads.DownloadMethod
import org.jellyfin.mobile.imagesync.ImageStores
import org.jellyfin.mobile.network.HostsParser
import org.jellyfin.mobile.network.Socks5Proxy
import org.jellyfin.mobile.network.webdav.WebDavMountStore
import org.jellyfin.mobile.player.VideoDecodingMode
import org.jellyfin.mobile.player.videoproxy.GpuBenchmark
import org.jellyfin.mobile.player.videoproxy.NpuBenchmarkPreset
import org.jellyfin.mobile.player.videoproxy.NpuBenchmarkTier
import org.jellyfin.mobile.player.videoproxy.NpuRuntime
import org.jellyfin.mobile.player.videoproxy.OverlayTrial
import org.jellyfin.mobile.settings.SettingsList.Option
import org.jellyfin.mobile.utils.Constants
import org.jellyfin.mobile.utils.extensions.addFragment
import org.jellyfin.mobile.utils.isPackageInstalled
import org.jellyfin.mobile.utils.toast
import org.jellyfin.mobile.webapp.WebViewFragment
import org.jellyfin.mobile.webapp.WebViewImageCache
import org.jellyfin.mobile.webapp.WebappFunctionChannel
import org.koin.android.ext.android.inject
import com.google.android.material.R as MaterialR

private const val PAGE_ARG = "settingsPage"
private const val MOUNT_ARG = "webDavMount"

class SettingsFragment : Fragment() {
    private enum class Page(@StringRes val title: Int) {
        HOME(R.string.activity_name_settings),
        NETWORK(R.string.pref_category_network),
        WEBDAV(R.string.webdav_mounts),
        WEBDAV_EDIT(R.string.webdav_edit),
        VIDEO(R.string.pref_category_video_player),
        STORAGE(R.string.pref_downloads_and_cache),
    }

    private val page by lazy { arguments?.getString(PAGE_ARG)?.let { Page.valueOf(it) } ?: Page.HOME }
    private val appPreferences: AppPreferences by inject()
    private val socks5Proxy: Socks5Proxy by inject()
    private val webDavStore: WebDavMountStore by inject()
    private val storageManager: StorageManager by inject()
    private val imageStores: ImageStores by inject()
    private val webViewImageCache: WebViewImageCache by inject()
    private val webappFunctionChannel: WebappFunctionChannel by inject()
    private var settingsList: SettingsList? = null
    private var storageLocationName: CharSequence? = null
    private val pageCache get() = parentFragmentManager.fragments.filterIsInstance<WebViewFragment>()
        .firstOrNull { it.isAdded && it.pageCache?.ready == true }?.pageCache
    private var pageCacheSizeBytes: Long? = null
    private var clearingCache = false
    private var imageCacheSizeBytes: Long? = null
    private val socks5PreferenceKeys = setOf(
        Constants.PREF_SOCKS5_PROXY_ENABLED,
        Constants.PREF_SOCKS5_PROXY_HOST,
        Constants.PREF_SOCKS5_PROXY_PORT,
        Constants.PREF_SOCKS5_PROXY_USERNAME,
        Constants.PREF_SOCKS5_PROXY_PASSWORD,
        Constants.PREF_SOCKS5_PROXY_IP_RULES,
    )
    private val socks5PreferenceListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key in socks5PreferenceKeys) {
            settingsList?.refresh()
        }
    }

    private var pendingImageSync: (() -> Unit)? = null
    private val imageSyncNotificationPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) {
            val start = pendingImageSync
            pendingImageSync = null
            start?.invoke()
        }

    private fun withImageSyncNotificationPermission(start: () -> Unit) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(requireContext(), Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            if (pendingImageSync != null) return
            pendingImageSync = start
            imageSyncNotificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            start()
        }
    }

    private val storageLocationPicker = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) {
            storageManager.changeStorageLocation(uri)
            refreshStorageLocation()
        }
    }

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        val localInflater = inflater.cloneInContext(requireContext().withSettingsTheme(arguments?.getString(WEB_SETTINGS_COLORS_ARG)))
        val binding = FragmentSettingsBinding.inflate(localInflater, container, false)
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { _, windowInsets ->
            val insets = windowInsets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            val bottom = if (page == Page.WEBDAV_EDIT) {
                maxOf(insets.bottom, windowInsets.getInsets(WindowInsetsCompat.Type.ime()).bottom)
            } else insets.bottom
            binding.root.updatePadding(left = insets.left, right = insets.right, bottom = bottom)
            binding.appBar.updatePadding(top = insets.top)
            windowInsets
        }

        binding.toolbar.setTitle(
            if (page == Page.WEBDAV_EDIT && arguments?.getString(MOUNT_ARG) == null) R.string.webdav_add else page.title,
        )
        binding.toolbar.setNavigationOnClickListener { requireActivity().onBackPressedDispatcher.onBackPressed() }
        binding.scrollView.setOnScrollChangeListener(NestedScrollView.OnScrollChangeListener { _, _, y, _, oldY ->
            if ((y > 0) != (oldY > 0)) {
                val color = if (y > 0) MaterialR.attr.colorSurfaceContainer else MaterialR.attr.colorSurface
                binding.appBar.setBackgroundColor(MaterialColors.getColor(binding.appBar, color))
            }
        })

        settingsList = SettingsList(binding.sections, appPreferences.sharedPreferences)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        with(checkNotNull(settingsList)) {
            when (page) {
                Page.HOME -> buildHome()
                Page.NETWORK -> {
                    buildNetwork()
                    viewLifecycleOwner.lifecycleScope.launch { webDavStore.changes.collect { refresh() } }
                }
                Page.WEBDAV -> WebDavSettings(this@SettingsFragment, this, webDavStore).list { id ->
                    openPage(Page.WEBDAV_EDIT, id)
                }
                Page.WEBDAV_EDIT -> WebDavSettings(this@SettingsFragment, this, webDavStore).edit(arguments?.getString(MOUNT_ARG))
                Page.VIDEO -> buildVideo()
                Page.STORAGE -> buildStorage()
            }
            refresh()
        }
        if (page == Page.NETWORK) appPreferences.registerListener(socks5PreferenceListener)
    }

    override fun onResume() {
        super.onResume()
        if (page == Page.STORAGE) {
            refreshStorageLocation()
            refreshImageCacheSize()
            viewLifecycleOwner.lifecycleScope.launch {
                pageCacheSizeBytes = pageCache?.request("usage")
                settingsList?.refresh()
            }
        }
    }

    override fun onDestroyView() {
        pendingImageSync = null
        if (page == Page.NETWORK) appPreferences.unregisterListener(socks5PreferenceListener)
        settingsList?.dismissDialogs()
        settingsList = null
        super.onDestroyView()
    }

    private fun refreshStorageLocation() {
        storageLocationName = storageManager.getStorageLocation()?.name
        settingsList?.refresh()
    }

    private fun refreshImageCacheSize() {
        viewLifecycleOwner.lifecycleScope.launch {
            imageCacheSizeBytes = withContext(Dispatchers.IO) {
                webViewImageCache.getCacheSizeBytes()
            }
            settingsList?.refresh()
        }
    }

    private fun SettingsList.buildHome() {
        section(R.string.pref_settings_categories)
        pageLink(Page.NETWORK, R.string.pref_network_summary)
        pageLink(Page.VIDEO, R.string.pref_video_summary)
        pageLink(Page.STORAGE, R.string.pref_storage_summary)

        section(R.string.pref_category_interface)
        toggle(
            Constants.PREF_NATIVE_MATERIAL_UI,
            R.string.pref_native_material_ui,
            summaryRes = R.string.pref_native_material_ui_summary,
            default = true,
        )

        section(R.string.pref_category_music_player)
        toggle(
            Constants.PREF_MUSIC_NOTIFICATION_ALWAYS_DISMISSIBLE,
            R.string.pref_music_notification_always_dismissible_title,
            summaryRes = R.string.pref_music_notification_always_dismissible_summary_off,
            summaryOnRes = R.string.pref_music_notification_always_dismissible_summary_on,
        )

        if (BuildConfig.DEBUG) {
            section(R.string.pref_category_developer)
            toggle(
                Constants.PREF_END_PROCESS_ON_EXIT,
                R.string.pref_end_process_on_exit_title,
                summaryRes = R.string.pref_end_process_on_exit_summary,
                default = true,
            )
            toggle(
                Constants.PREF_CLEAR_CACHE_ON_STARTUP,
                R.string.pref_clear_cache_on_startup_title,
                summaryRes = R.string.pref_clear_cache_on_startup_summary,
                default = true,
                enabled = { !appPreferences.clearOnlyImageCacheOnStartup },
                summaryDisabledRes = R.string.pref_clear_cache_on_startup_disabled,
            )
            toggle(
                Constants.PREF_CLEAR_ONLY_IMAGE_CACHE_ON_STARTUP,
                R.string.pref_clear_only_image_cache_on_startup_title,
                summaryRes = R.string.pref_clear_only_image_cache_on_startup_summary,
            )
        }
    }

    private fun SettingsList.pageLink(destination: Page, @StringRes summaryRes: Int) {
        action(destination.title, summary = { getText(summaryRes) }, opensPage = true) { openPage(destination) }
    }

    private fun openPage(destination: Page, mountId: String? = null) {
        val args = bundleOf(
            PAGE_ARG to destination.name,
            MOUNT_ARG to mountId,
            WEB_SETTINGS_COLORS_ARG to arguments?.getString(WEB_SETTINGS_COLORS_ARG),
        )
        parentFragmentManager.beginTransaction()
            .hide(this)
            .add<SettingsFragment>(R.id.fragment_container, args = args)
            .addToBackStack(null)
            .commit()
    }

    private fun SettingsList.buildNetwork() {
        section(R.string.pref_hosts_section)
        val proxyOverrideSupported = WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE)
        toggle(
            Constants.PREF_CUSTOM_HOSTS_ENABLED,
            R.string.pref_custom_hosts_enabled,
            summaryRes = if (proxyOverrideSupported) R.string.pref_custom_hosts_summary else R.string.custom_hosts_webview_unsupported,
            enabled = { proxyOverrideSupported },
        )
        action(
            R.string.pref_custom_hosts_entries,
            summary = { getText(R.string.pref_custom_hosts_entries_summary) },
            onClick = { showHostsInputDialog() },
        )

        section(R.string.pref_proxy_section)
        toggle(
            Constants.PREF_SOCKS5_PROXY_ENABLED,
            R.string.pref_socks5_proxy_enabled,
            summaryRes = if (proxyOverrideSupported) R.string.pref_socks5_proxy_summary else R.string.socks5_proxy_webview_unsupported,
            enabled = { proxyOverrideSupported },
            onChange = { checked ->
                if (checked && !appPreferences.hasSocks5ProxyConfig) {
                    openSocks5ProxySettings(autoEnable = true)
                } else if (appPreferences.hasSocks5ProxyConfig) {
                    showSocks5RestartDialog()
                }
            },
        )
        action(
            R.string.pref_socks5_proxy_config,
            summary = {
                val config = socks5Proxy.savedConfig
                when {
                    config == null -> getText(R.string.pref_socks5_proxy_not_configured)
                    config.ipRules.isNotEmpty() -> getString(
                        R.string.pref_socks5_proxy_summary_with_rules,
                        config.toDisplaySummary(),
                        config.ipRules.size,
                    )
                    else -> config.toDisplaySummary()
                }
            },
            opensPage = true,
            onClick = { openSocks5ProxySettings(autoEnable = false) },
        )

        section(R.string.webdav_section)
        action(
            R.string.webdav_mounts,
            summary = { getString(R.string.webdav_summary, webDavStore.mounts.count { it.enabled }) },
            opensPage = true,
        ) { openPage(Page.WEBDAV) }
    }

    private fun SettingsList.buildVideo() {
        section(R.string.pref_category_video_player)
        choice(
            R.string.pref_video_player_type_title,
            options = listOf(
                Option(VideoPlayerType.WEB_PLAYER, R.string.video_player_web, R.string.video_player_web_description),
                Option(VideoPlayerType.EXO_PLAYER, R.string.video_player_integrated, R.string.video_player_native_description),
                Option(VideoPlayerType.EXTERNAL_PLAYER, R.string.video_player_external, R.string.video_player_external_description),
            ),
            selected = { appPreferences.videoPlayerType },
            onSelect = { appPreferences.videoPlayerType = it },
        )
        toggle(
            Constants.PREF_WEB_MEDIA_SESSION,
            R.string.pref_web_media_session_title,
            summaryRes = R.string.pref_web_media_session_summary,
            onChange = { webappFunctionChannel.refreshMediaSession() },
        )
        toggle(
            Constants.PREF_HIDE_VIDEO_MEDIA_CONTROLS,
            R.string.pref_hide_video_media_controls_title,
            summaryRes = R.string.pref_hide_video_media_controls_summary,
            default = true,
            onChange = { webappFunctionChannel.refreshMediaSession() },
        )
        addIntegratedPlayerSettings()
        addVideoProxySettings()
        addExternalPlayerSetting()

        section(R.string.pref_category_playback_reporting)
        toggle(
            Constants.PREF_PERIODIC_PLAYBACK_REPORTING,
            R.string.pref_periodic_playback_reporting,
            summaryRes = R.string.pref_periodic_playback_reporting_summary,
            default = true,
        )
        slider(
            Constants.PREF_PLAYBACK_REPORT_INTERVAL,
            R.string.pref_playback_report_interval,
            range = Constants.PLAYBACK_REPORT_INTERVAL_SECONDS,
            default = Constants.DEFAULT_PLAYBACK_REPORT_INTERVAL_SECONDS,
            unit = getString(R.string.pref_playback_report_interval_unit),
            visible = { appPreferences.periodicPlaybackReporting },
        )
        toggle(
            Constants.PREF_PAUSE_RESUME_PLAYBACK_REPORTING,
            R.string.pref_pause_resume_playback_reporting,
            summaryRes = R.string.pref_pause_resume_playback_reporting_summary,
            default = true,
        )
    }

    private fun SettingsList.buildStorage() {
        section(R.string.pref_category_downloads)
        choice(
            R.string.network_title,
            options = listOf(
                Option(DownloadMethod.WIFI_ONLY, R.string.wifi_only, R.string.wifi_only_summary),
                Option(DownloadMethod.MOBILE_DATA, R.string.mobile_data, R.string.mobile_data_summary),
                Option(DownloadMethod.MOBILE_AND_ROAMING, R.string.mobile_data_and_roaming, R.string.mobile_data_and_roaming_summary),
            ),
            selected = { appPreferences.downloadMethod },
            onSelect = { appPreferences.downloadMethod = it },
        )
        action(R.string.pref_download_location, summary = { storageLocationName ?: getText(R.string.menu_item_none) }) {
            val currentUri = storageManager.getStorageLocation()?.uri
            storageLocationPicker.launch(currentUri ?: storageManager.defaultStorageLocation)
        }

        section(R.string.pref_image_cache)
        addImageCacheSettings()
        ImageSyncSettings(
            this@SettingsFragment, this, imageStores, ::withImageSyncNotificationPermission,
        ).bind()
    }

    @Suppress("MagicNumber")
    private fun SettingsList.addImageCacheSettings() {
        choice(
            R.string.pref_webview_image_cache_max_size_title,
            options = listOf(
                Option(
                    AppPreferences.WEBVIEW_IMAGE_CACHE_DISABLED_MB,
                    R.string.webview_image_cache_disabled,
                    R.string.webview_image_cache_disabled_summary,
                ),
                Option(128, R.string.webview_image_cache_128mb),
                Option(256, R.string.webview_image_cache_256mb),
                Option(512, R.string.webview_image_cache_512mb),
                Option(1024, R.string.webview_image_cache_1gb),
                Option(2048, R.string.webview_image_cache_2gb),
            ),
            selected = { appPreferences.webViewImageCacheMaxSizeMb },
            onSelect = { sizeMb ->
                appPreferences.webViewImageCacheMaxSizeMb = sizeMb
                refreshImageCacheSize()
            },
        )
        action(
            R.string.pref_webview_image_cache_clear_title,
            summary = {
                imageCacheSizeBytes?.let { bytes ->
                    getString(
                        R.string.pref_webview_image_cache_clear_summary,
                        Formatter.formatShortFileSize(requireContext(), bytes),
                    )
                } ?: getText(R.string.pref_webview_image_cache_clear_summary_calculating)
            },
            enabled = { !clearingCache },
            visible = { pageCache != null || webViewImageCache.enabled || (imageCacheSizeBytes ?: 0L) > 0L },
            onClick = {
                showDialog(
                    newDialog(R.string.pref_webview_image_cache_clear_title)
                        .setMessage(R.string.image_cache_clear_confirmation)
                        .setNegativeButton(android.R.string.cancel, null)
                        .setPositiveButton(R.string.image_cache_clear_action) { _, _ -> clearCache("clearImages") },
                )
            },
        )
        addCacheAction(R.string.clear_page_cache, R.string.clear_page_cache_confirm, "clearPages")
        addCacheAction(R.string.clear_browsing_cache, R.string.clear_browsing_cache_confirm, "clearAll")
    }

    private fun SettingsList.addCacheAction(@StringRes title: Int, @StringRes message: Int, actionName: String) {
        action(
            title,
            summary = {
                if (actionName == "clearPages") pageCacheSizeBytes?.let {
                    getString(R.string.pref_webview_image_cache_clear_summary, Formatter.formatShortFileSize(requireContext(), it))
                } else null
            },
            enabled = { !clearingCache && pageCache != null },
            onClick = {
                showDialog(
                    newDialog(title).setMessage(message)
                        .setNegativeButton(android.R.string.cancel, null)
                        .setPositiveButton(R.string.image_cache_clear_action) { _, _ -> clearCache(actionName) },
                )
            },
        )
    }

    private fun clearCache(action: String) {
        viewLifecycleOwner.lifecycleScope.launch {
            clearingCache = true
            settingsList?.refresh()
            val bridge = pageCache
            val bytes = bridge?.request(action)
            val nativeOnly = bridge == null && action == "clearImages"
            if (nativeOnly) withContext(Dispatchers.IO) { webViewImageCache.clear() }
            pageCacheSizeBytes = bytes ?: pageCacheSizeBytes
            clearingCache = false
            refreshImageCacheSize()
            settingsList?.refresh()
            context?.toast(
                when {
                    !nativeOnly && bytes == null -> R.string.clear_cache_failed
                    action == "clearImages" -> R.string.toast_webview_image_cache_cleared
                    else -> R.string.browsing_cache_cleared
                },
            )
        }
    }

    private fun SettingsList.addIntegratedPlayerSettings() {
        val integratedPlayerSelected = { appPreferences.videoPlayerType == VideoPlayerType.EXO_PLAYER }
        toggle(
            Constants.PREF_EXOPLAYER_START_LANDSCAPE_VIDEO_IN_LANDSCAPE,
            R.string.pref_exoplayer_start_landscape_video_in_landscape,
            visible = integratedPlayerSelected,
        )
        toggle(
            Constants.PREF_EXOPLAYER_ALLOW_SWIPE_GESTURES,
            R.string.pref_exoplayer_allow_brightness_volume_gesture,
            default = true,
            visible = integratedPlayerSelected,
        )
        toggle(
            Constants.PREF_EXOPLAYER_REMEMBER_BRIGHTNESS,
            R.string.pref_exoplayer_remember_brightness,
            visible = { integratedPlayerSelected() && appPreferences.exoPlayerAllowSwipeGestures },
            onChange = { if (!it) appPreferences.exoPlayerBrightness = BRIGHTNESS_OVERRIDE_NONE },
        )
        toggle(
            Constants.PREF_EXOPLAYER_ALLOW_PRESS_SPEED_UP,
            R.string.pref_exoplayer_allow_press_speed_up,
            summaryRes = R.string.pref_exoplayer_allow_press_speed_up_summary,
            default = true,
            visible = integratedPlayerSelected,
        )
        toggle(
            Constants.PREF_EXOPLAYER_ALLOW_BACKGROUND_AUDIO,
            R.string.pref_exoplayer_allow_background_audio,
            summaryRes = R.string.pref_exoplayer_allow_background_audio_summary,
            visible = integratedPlayerSelected,
        )
        toggle(
            Constants.PREF_EXOPLAYER_ALLOW_HORIZONTAL_GESTURE,
            R.string.pref_exoplayer_allow_horizontal_gesture,
            summaryRes = R.string.pref_exoplayer_allow_horizontal_gesture_summary,
            default = true,
            visible = integratedPlayerSelected,
        )
        toggle(
            Constants.PREF_EXOPLAYER_DIRECT_PLAY_ASS,
            R.string.pref_exoplayer_direct_play_ass,
            summaryRes = R.string.pref_exoplayer_direct_play_ass_summary,
            visible = integratedPlayerSelected,
        )
        stringChoice(
            Constants.PREF_EXOPLAYER_NETWORK_BUFFER,
            R.string.pref_exoplayer_network_buffer,
            options = listOf(
                Option(Constants.NETWORK_BUFFER_AUTO, R.string.network_buffer_auto, R.string.network_buffer_auto_description),
                Option(Constants.NETWORK_BUFFER_LARGE, R.string.network_buffer_large, R.string.network_buffer_large_description),
                Option(
                    Constants.NETWORK_BUFFER_EXTRA_LARGE,
                    R.string.network_buffer_extra_large,
                    R.string.network_buffer_extra_large_description,
                ),
            ),
            default = Constants.NETWORK_BUFFER_AUTO,
            visible = {
                integratedPlayerSelected() ||
                    (appPreferences.videoPlayerType == VideoPlayerType.WEB_PLAYER && appPreferences.videoProxyEnabled)
            },
        )
        val subtitleSettingsIntent = Intent(Settings.ACTION_CAPTIONING_SETTINGS)
        if (subtitleSettingsIntent.resolveActivity(requireContext().packageManager) != null) {
            action(
                R.string.pref_subtitle_style,
                summary = { getText(R.string.pref_subtitle_style_summary) },
                visible = integratedPlayerSelected,
            ) { startActivity(subtitleSettingsIntent) }
        }
    }

    @Suppress("LongMethod", "MagicNumber")
    private fun SettingsList.addVideoProxySettings() {
        val webPlayerSelected = { appPreferences.videoPlayerType == VideoPlayerType.WEB_PLAYER }
        val videoProxyEnabled = { webPlayerSelected() && appPreferences.videoProxyEnabled }
        toggle(
            Constants.PREF_VIDEO_PROXY_ENABLED,
            R.string.pref_video_proxy_enabled_title,
            summaryRes = R.string.pref_video_proxy_enabled_summary,
            visible = webPlayerSelected,
        )
        choice(
            R.string.pref_video_proxy_decoding_mode,
            options = VideoDecodingMode.entries.map { Option(it, it.titleRes, it.summaryRes) },
            selected = { appPreferences.videoProxyDecodingMode },
            visible = videoProxyEnabled,
            onSelect = { appPreferences.videoProxyDecodingMode = it },
        )
        toggle(
            Constants.PREF_VIDEO_PROXY_FORCE_HW_WEB_FALLBACK,
            R.string.pref_video_proxy_force_hw_web_fallback_title,
            summaryRes = R.string.pref_video_proxy_force_hw_web_fallback_summary,
            default = AppPreferences.DEFAULT_VIDEO_PROXY_FORCE_HW_WEB_FALLBACK,
            visible = {
                videoProxyEnabled() &&
                    appPreferences.videoProxyDecodingMode == VideoDecodingMode.FORCE_HARDWARE
            },
        )
        addEnhancementSettings(videoProxyEnabled)

        slider(
            Constants.PREF_VIDEO_PROXY_VOLUME,
            R.string.pref_video_proxy_volume_title,
            range = 0..AppPreferences.MAX_VIDEO_PROXY_VOLUME,
            default = AppPreferences.DEFAULT_VIDEO_PROXY_VOLUME,
            unit = "%",
            summaryRes = R.string.pref_video_proxy_volume_summary,
            updateWhileDragging = true,
            visible = videoProxyEnabled,
        )
        slider(
            Constants.PREF_SUBTITLE_OFFSET,
            R.string.pref_subtitle_offset_title,
            range = 0..200,
            default = AppPreferences.DEFAULT_SUBTITLE_OFFSET,
            unit = "dp",
            step = 2,
            visible = videoProxyEnabled,
        )
        stringChoice(
            Constants.PREF_SUBTITLE_FONT,
            R.string.pref_subtitle_font_title,
            options = listOf(
                Option("default", R.string.pref_subtitle_font_default),
                Option("sans_serif", R.string.pref_subtitle_font_sans_serif),
                Option("serif", R.string.pref_subtitle_font_serif),
                Option("monospace", R.string.pref_subtitle_font_monospace),
            ),
            default = "default",
            visible = videoProxyEnabled,
        )
        slider(
            Constants.PREF_SUBTITLE_TEXT_SIZE,
            R.string.pref_subtitle_text_size_title,
            range = 8..50,
            default = AppPreferences.DEFAULT_SUBTITLE_TEXT_SIZE,
            unit = "sp",
            visible = videoProxyEnabled,
        )
        stringChoice(
            Constants.PREF_SUBTITLE_BACKGROUND,
            R.string.pref_subtitle_background_title,
            options = listOf(
                Option("transparent", R.string.pref_subtitle_background_transparent),
                Option("semi", R.string.pref_subtitle_background_semi),
                Option("opaque", R.string.pref_subtitle_background_opaque),
            ),
            default = "transparent",
            visible = videoProxyEnabled,
        )
    }

    private fun SettingsList.addEnhancementSettings(videoProxyEnabled: () -> Boolean) {
        val npuAvailable by lazy { NpuRuntime.available }
        val enhancementSettingsVisible = { videoProxyEnabled() && OverlayTrial.available }
        val npuSettingsVisible = { enhancementSettingsVisible() && npuAvailable }
        toggle(
            Constants.PREF_NPU_ENHANCEMENT,
            R.string.pref_npu_enhancement_title,
            summaryRes = R.string.pref_npu_enhancement_summary,
            visible = enhancementSettingsVisible,
            enabled = { npuAvailable },
            summaryDisabledRes = R.string.pref_npu_enhancement_unavailable,
        )
        toggle(
            Constants.PREF_NPU_IGNORE_FRAME_BUDGET,
            R.string.pref_npu_ignore_budget_title,
            summaryRes = R.string.pref_npu_ignore_budget_summary,
            visible = { npuSettingsVisible() && appPreferences.npuEnhancementEnabled },
        )

        val deviceSummary by lazy { NpuRuntime.summary(requireContext()) }
        var runningTest: Int? = null
        var benchmarkCancelling = false
        var model = "anime4k/Upscale/CNNx2S"
        var preset = NpuBenchmarkPreset("A", NpuBenchmarkTier.FAST)
        var outputChoice = 0
        var size = Size(960, 540)
        var fps = 24f
        val sizes = listOf(Size(128, 72), Size(640, 360), Size(960, 540), Size(1280, 720), Size(1920, 1080))
        val frameRates = listOf(23.976f, 24f, 25f, 30f, 50f, 60f)
        fun resolutionLabel(value: Size) = "${value.width}×${value.height}"
        fun addBenchmark(@StringRes title: Int, isPreset: Boolean, gpu: Boolean = false) = action(
            title,
            summary = {
                when {
                    runningTest == title && benchmarkCancelling -> getText(R.string.npu_bench_cancelling)
                    runningTest == title -> getText(R.string.npu_bench_running)
                    gpu -> getText(if (isPreset) R.string.pref_gpu_bench_preset_summary else R.string.pref_gpu_bench_single_summary)
                    isPreset -> getText(R.string.pref_npu_bench_preset_summary)
                    else -> deviceSummary
                }
            },
            visible = { if (gpu) videoProxyEnabled() && GpuBenchmark.available else npuSettingsVisible() },
            enabled = { runningTest == null },
        ) {
            val context = requireContext().applicationContext
            val models = when {
                isPreset -> emptyList()
                gpu -> GpuBenchmark.modelIds(context)
                else -> NpuRuntime.modelIds(context)
            }
            val modes = if (isPreset) GpuBenchmark.presets(context).map { it.mode }.distinct() else emptyList()
            if (models.isEmpty() && modes.isEmpty()) return@action
            val dialog = newDialog(title)
            val dialogContext = dialog.context
            val content = LinearLayout(dialogContext).apply {
                orientation = LinearLayout.VERTICAL
                val padding = (24 * resources.displayMetrics.density).toInt()
                setPaddingRelative(padding, padding / 2, padding, 0)
            }
            fun picker(@StringRes label: Int, items: List<String>, selection: Int): Spinner {
                val spinner = Spinner(dialogContext, Spinner.MODE_DROPDOWN).apply {
                    id = View.generateViewId()
                    adapter = ArrayAdapter(dialogContext, android.R.layout.simple_spinner_dropdown_item, items)
                    setSelection(selection.coerceAtLeast(0))
                }
                content.addView(TextView(dialogContext).apply {
                    setText(label)
                    setLabelFor(spinner.id)
                })
                content.addView(spinner, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                return spinner
            }
            val targetPicker = if (isPreset) {
                picker(R.string.npu_bench_preset, modes.map { getString(R.string.npu_bench_mode_name, it) }, modes.indexOf(preset.mode))
            } else {
                picker(R.string.npu_bench_model, models, models.indexOf(model))
            }
            val tiers = NpuBenchmarkTier.entries
            val tierPicker = if (isPreset) picker(R.string.npu_bench_tier, tiers.map { getString(it.label) }, preset.tier.ordinal) else null
            val sizePicker = picker(R.string.npu_bench_resolution, sizes.map(::resolutionLabel), sizes.indexOf(size))
            val outputs: List<Pair<String, (Size) -> Size?>> = listOf(
                getString(R.string.npu_bench_double_input) to { _: Size -> null },
                getString(R.string.npu_bench_same_input) to { input: Size -> input },
            ) + listOf(Size(1280, 720), Size(1920, 1080), Size(2560, 1440), Size(3840, 2160)).map { output ->
                resolutionLabel(output) to { _: Size -> output }
            }
            val outputPicker = if (isPreset) picker(R.string.npu_bench_output_resolution, outputs.map { it.first }, outputChoice) else null
            val fpsPicker = picker(R.string.npu_bench_fps, frameRates.map { it.toString().removeSuffix(".0") }, frameRates.indexOf(fps))
            showDialog(dialog.setView(scrollable(content))
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(R.string.npu_bench_run) { _, _ ->
                    val selectedIndex = targetPicker.selectedItemPosition
                    if (tierPicker != null) {
                        preset = NpuBenchmarkPreset(modes[selectedIndex], tiers[tierPicker.selectedItemPosition])
                    } else {
                        model = models[selectedIndex]
                    }
                    size = sizes[sizePicker.selectedItemPosition]
                    fps = frameRates[fpsPicker.selectedItemPosition]
                    val presetOutput = outputPicker?.let {
                        outputChoice = it.selectedItemPosition
                        outputs[outputChoice].second(size)
                    }
                    runningTest = title
                    refresh()
                    viewLifecycleOwner.lifecycleScope.launch {
                        try {
                            val report = runWithNpuProgress(
                                newDialog(title),
                                show = ::showDialog,
                                onCancel = {
                                    benchmarkCancelling = true
                                    refresh()
                                },
                                initialPhase = if (gpu) R.string.gpu_bench_preparing else R.string.npu_bench_compiling,
                            ) { onProgress ->
                                val benchmark = if (gpu) GpuBenchmark::benchmark else NpuRuntime::benchmark
                                benchmark(context, model, size.width, size.height, 3, fps, preset.takeIf { isPreset },
                                    presetOutput, onProgress)
                            }
                            showDialog(
                                newDialog(title)
                                    .setMessage(report)
                                    .setPositiveButton(android.R.string.ok, null),
                            )
                        } finally {
                            runningTest = null
                            benchmarkCancelling = false
                            if (settingsList === this@addEnhancementSettings) refresh()
                        }
                    }
                }
            )
        }
        addBenchmark(R.string.pref_npu_bench_single_title, isPreset = false)
        addBenchmark(R.string.pref_npu_bench_preset_title, isPreset = true)
        addBenchmark(R.string.pref_gpu_bench_single_title, isPreset = false, gpu = true)
        addBenchmark(R.string.pref_gpu_bench_preset_title, isPreset = true, gpu = true)
    }

    private fun SettingsList.addExternalPlayerSetting() {
        val packageManager = requireContext().packageManager
        val systemDefault = ExternalPlayerPackage.SYSTEM_DEFAULT
        val options = listOf(
            Option(systemDefault, R.string.external_player_system_default, R.string.external_player_system_default_description),
            Option(ExternalPlayerPackage.MPV_PLAYER, R.string.external_player_mpv, R.string.external_player_mpv_description),
            Option(
                ExternalPlayerPackage.MX_PLAYER_FREE,
                R.string.external_player_mx_player_free,
                R.string.external_player_mx_player_free_description,
            ),
            Option(
                ExternalPlayerPackage.MX_PLAYER_PRO,
                R.string.external_player_mx_player_pro,
                R.string.external_player_mx_player_pro_description,
            ),
            Option(
                ExternalPlayerPackage.VLC_PLAYER,
                R.string.external_player_vlc_player,
                R.string.external_player_vlc_player_description,
            ),
            Option(
                ExternalPlayerPackage.MPVKT_PLAYER,
                R.string.external_player_mpvkt,
                R.string.external_player_mpvkt_description,
            ),
        ).filter { it.value == systemDefault || packageManager.isPackageInstalled(it.value) }
        if (options.none { it.value == appPreferences.externalPlayerApp }) {
            appPreferences.externalPlayerApp = systemDefault
        }
        choice(
            R.string.external_player_app,
            options,
            selected = { appPreferences.externalPlayerApp },
            visible = { appPreferences.videoPlayerType == VideoPlayerType.EXTERNAL_PLAYER },
            onSelect = { appPreferences.externalPlayerApp = it },
        )
    }

    private fun openSocks5ProxySettings(autoEnable: Boolean) {
        parentFragmentManager.addFragment<Socks5ProxySettingsFragment>(
            bundleOf(
                WEB_SETTINGS_COLORS_ARG to arguments?.getString(WEB_SETTINGS_COLORS_ARG),
                Socks5ProxySettingsFragment.AUTO_ENABLE_ARG to autoEnable,
            ),
        )
    }

    private fun SettingsList.showSocks5RestartDialog() {
        showDialog(
            newDialog(R.string.socks5_proxy_restart_dialog_title)
                .setMessage(R.string.socks5_proxy_restart_dialog_message)
                .setPositiveButton(R.string.socks5_proxy_restart_now) { _, _ ->
                    (activity as? MainActivity)?.restartApp()
                }
                .setNegativeButton(R.string.socks5_proxy_restart_later, null),
        )
    }

    @Suppress("MagicNumber")
    private fun SettingsList.showHostsInputDialog() {
        val binding = input()
        binding.message.setText(R.string.custom_hosts_format)
        binding.message.isVisible = true
        binding.inputLayout.hint = "192.168.1.10 jellyfin.example.com"
        binding.input.apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            gravity = Gravity.TOP or Gravity.START
            minLines = 6
            maxLines = 12
            setText(appPreferences.customHostsEntries)
        }
        val dialog = showDialog(
            newDialog(R.string.pref_custom_hosts_entries)
                .setView(scrollable(binding.root))
                .setPositiveButton(android.R.string.ok, null)
                .setNegativeButton(android.R.string.cancel, null),
        )
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val text = binding.input.text.toString()
            try {
                HostsParser.parse(text)
                appPreferences.customHostsEntries = text
                dialog.dismiss()
            } catch (exception: IllegalArgumentException) {
                binding.inputLayout.error = getString(R.string.custom_hosts_invalid_line, exception.message)
            }
        }
    }
}
