package org.jellyfin.mobile

import android.content.ComponentName
import android.content.Intent
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.view.ContextThemeWrapper
import android.view.Gravity
import android.view.Menu
import android.view.View
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import androidx.activity.SystemBarStyle
import androidx.activity.addCallback
import androidx.activity.enableEdgeToEdge
import androidx.annotation.RequiresApi
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.PopupMenu
import androidx.core.content.ContextCompat
import androidx.core.net.toUri
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isInvisible
import androidx.core.view.isVisible
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.jellyfin.mobile.app.AppPreferences
import org.jellyfin.mobile.data.dao.ServerDao
import org.jellyfin.mobile.data.entity.ServerEntity
import org.jellyfin.mobile.databinding.ActivityBookshelfBinding
import org.jellyfin.mobile.databinding.ViewBookshelfConnectionErrorBinding
import org.jellyfin.mobile.network.CustomHosts
import org.jellyfin.mobile.network.HostsWebViewProxy
import org.jellyfin.mobile.network.Socks5Proxy
import org.jellyfin.mobile.network.Socks5ProxyConfig
import org.jellyfin.mobile.network.StartupConnectionProbe
import org.jellyfin.mobile.utils.AndroidVersion
import org.jellyfin.mobile.utils.Constants
import org.jellyfin.mobile.utils.applyDefault
import org.jellyfin.mobile.utils.applyWindowInsetsAsMargins
import org.jellyfin.mobile.utils.getWebViewMajorVersion
import org.jellyfin.mobile.utils.isWebViewSupported
import org.jellyfin.mobile.utils.toast
import org.jellyfin.mobile.webapp.StartupWebResource
import org.jellyfin.mobile.webapp.WebViewImageCache
import org.jellyfin.sdk.api.client.ApiClient
import org.json.JSONObject
import org.koin.android.ext.android.inject
import timber.log.Timber
import java.net.InetAddress

class BookshelfActivity : AppCompatActivity() {
    private val preferences: AppPreferences by inject()
    private val serverDao: ServerDao by inject()
    private val customHosts: CustomHosts by inject()
    private val socks5Proxy: Socks5Proxy by inject()
    private val hostsProxy: HostsWebViewProxy by inject()
    private val startupConnectionProbe: StartupConnectionProbe by inject()
    private val webViewImageCache: WebViewImageCache by inject()
    private val apiClient: ApiClient by inject()
    private var loadedNetworkState: Pair<Map<String, InetAddress>, Socks5ProxyConfig?>? = null

    private lateinit var binding: ActivityBookshelfBinding
    private lateinit var container: FrameLayout
    private var webView: WebView? = null
    private var connectionError: ViewBookshelfConnectionErrorBinding? = null
    private var serverLoad: Job? = null
    private var serverId: Long? = null
    private var currentServer: ServerEntity? = null
    private var savedNavigation: Bundle? = null
    private var connectDialog: AlertDialog? = null
    private var isLoadingInitialServer = true

    @Volatile
    private var startupOverlayDismissed = false
    private val latestStartupResource = MutableStateFlow<StartupWebResource?>(null)
    private var startupLoadingServerId: Long? = null
    private var startupAdvancedMenu: PopupMenu? = null
    private var startupElapsedBaseMs: Long = 0L
    private var startupElapsedJob: Job? = null

    private val serverListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == Constants.PREF_SERVER_ID) openSelectedServer()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        val splashScreen = installSplashScreen()
        splashScreen.setKeepOnScreenCondition { isLoadingInitialServer }
        splashScreen.setOnExitAnimationListener { it.remove() }
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
        )
        super.onCreate(savedInstanceState)
        binding = ActivityBookshelfBinding.inflate(layoutInflater)
        container = binding.bookshelfWebContainer
        setContentView(binding.root)
        initStartupOverlay(savedInstanceState)

        if (!isWebViewSupported()) {
            isLoadingInitialServer = false
            dismissStartupOverlayImmediate()
            toast(R.string.dialog_web_view_not_supported_message)
            finish()
            return
        }

        lifecycleScope.launch(Dispatchers.IO) {
            webViewImageCache.warmUp()
        }
        hostsProxy.ensureApplied {}

        lifecycleScope.launch {
            latestStartupResource.collect { resource ->
                if (!startupOverlayDismissed && resource != null && resource.serverId == startupLoadingServerId) {
                    showStartupResource(resource)
                }
            }
        }

        savedNavigation = savedInstanceState?.getBundle(NAVIGATION_STATE)
        onBackPressedDispatcher.addCallback(this) {
            val view = webView
            if (view != null && view.canGoBack()) view.goBack() else finish()
        }
    }

    override fun onStart() {
        super.onStart()
        if (isFinishing) return
        preferences.registerListener(serverListener)
        openSelectedServer()
    }

    override fun onResume() {
        super.onResume()
        val view = webView ?: return
        if (loadedNetworkState != null && loadedNetworkState != currentNetworkState()) {
            if (view.url == null) {
                openSelectedServer(forceReload = true)
            } else {
                hostsProxy.ensureApplied { success ->
                    if (webView !== view) return@ensureApplied
                    if (!success) {
                        toast(networkProxyErrorRes())
                        finish()
                        return@ensureApplied
                    }
                    loadedNetworkState = currentNetworkState()
                    view.reload()
                }
            }
        }
    }

    private fun currentNetworkState(): Pair<Map<String, InetAddress>, Socks5ProxyConfig?> =
        customHosts.entries to socks5Proxy.config

    private fun networkProxyErrorRes(): Int = if (socks5Proxy.config != null) {
        R.string.socks5_proxy_failed
    } else {
        R.string.custom_hosts_proxy_failed
    }

    private fun openSelectedServer(forceReload: Boolean = false) {
        val selected = preferences.currentServerId
        if (!forceReload && selected != null && selected == serverId) return
        serverLoad?.cancel()
        serverId = selected
        releaseWebView()
        if (selected == null) {
            isLoadingInitialServer = false
            currentServer = null
            dismissStartupOverlayImmediate()
            showConnectDialog()
            return
        }
        connectDialog?.dismiss()
        serverLoad = lifecycleScope.launch {
            val server = withContext(Dispatchers.IO) { serverDao.getServer(selected) }
            if (selected != serverId || isFinishing) return@launch
            isLoadingInitialServer = false
            if (server == null) {
                serverId = null
                currentServer = null
                dismissStartupOverlayImmediate()
                showConnectDialog()
                return@launch
            }
            currentServer = server
            val webRoot = "${server.hostname.trimEnd('/')}/web/"
            val routeResult = if (socks5Proxy.automaticRouteEnabled) {
                updateStartupOverlayStatus(server, isConnected = false, selectingRoute = true)
                startupConnectionProbe.selectAutomaticRoute(server.hostname)
            } else {
                null
            }
            if (selected != serverId || isFinishing) return@launch
            if (routeResult != null && routeResult != StartupConnectionProbe.Result.Success) {
                val view = WebView(this@BookshelfActivity)
                webView = view
                container.addView(view)
                val useNativeWebViewInsets = view.configureBookshelf(webRoot, server)
                loadedNetworkState = currentNetworkState()
                dismissStartupOverlayImmediate()
                showConnectionError(view, useNativeWebViewInsets)
                return@launch
            }
            updateStartupOverlayStatus(
                server = server,
                isConnected = routeResult == StartupConnectionProbe.Result.Success,
            )
            val view = WebView(this@BookshelfActivity)
            webView = view
            container.addView(view)
            view.configureBookshelf(webRoot, server)
            hostsProxy.ensureApplied { success ->
                if (webView !== view) return@ensureApplied
                if (!success) {
                    toast(networkProxyErrorRes())
                    finish()
                    return@ensureApplied
                }
                loadedNetworkState = currentNetworkState()
                startupLoadingServerId = server.id
                val history = savedNavigation?.takeIf { it.getLong(SERVER_ID) == selected }
                savedNavigation = null
                if (history == null || view.restoreState(history) == null) {
                    view.loadUrl("${webRoot}jf-bookshelf/index.html")
                }
            }
        }
    }

    private fun WebView.configureBookshelf(webRoot: String, server: ServerEntity): Boolean {
        isHorizontalScrollBarEnabled = false
        isVerticalScrollBarEnabled = false
        setBackgroundColor(ContextCompat.getColor(context, R.color.bookshelf_surface))
        // Newer WebViews pass the system bars and cutout to CSS with viewport-fit=cover.
        val useNativeWebViewInsets = getWebViewMajorVersion() < Constants.WEB_VIEW_SAFE_AREA_VERSION
        if (useNativeWebViewInsets) {
            ViewCompat.setOnApplyWindowInsetsListener(container) { frame, insets ->
                val safe = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
                frame.setPadding(safe.left, safe.top, safe.right, safe.bottom)
                insets.inset(safe.left, safe.top, safe.right, safe.bottom)
            }
            ViewCompat.requestApplyInsets(container)
        }
        settings.applyDefault()
        if (AndroidVersion.isAtLeastO) {
            setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_BOUND, false)
        }
        val origin = webRoot.toHttpUrl().newBuilder().encodedPath("/").build().toString().removeSuffix("/")
        val initializeDeviceId = """
            (() => {
                if (window !== window.top || location.origin !== ${JSONObject.quote(origin)}) return false;
                if (localStorage.getItem('_deviceId2')) return false;
                localStorage.setItem('_deviceId2', ${JSONObject.quote(apiClient.deviceInfo.id.toString())});
                return true;
            })()
        """.trimIndent()
        // Android supplies the main Web client's device ID natively. The standalone bookshelf
        // looks for the Web client's stored ID before it will validate the shared login.
        val atDocumentStart = WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)
        if (atDocumentStart) WebViewCompat.addDocumentStartJavaScript(this, initializeDeviceId, setOf(origin))
        webViewClient = object : WebViewClient() {
            private var pageLoadFailed = false

            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
                reportStartupWebRequest(server.id, request)
                return webViewImageCache.intercept(request, server)
            }

            override fun onPageStarted(view: WebView, url: String, favicon: Bitmap?) {
                if (webView !== view) return
                pageLoadFailed = false
                connectionError?.retry?.isEnabled = false
            }

            override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                if (webView !== view || !request.isForMainFrame) return
                pageLoadFailed = true
                dismissStartupOverlayImmediate()
                showConnectionError(view, useNativeWebViewInsets)
            }

            override fun onPageFinished(view: WebView, url: String) {
                if (webView !== view || pageLoadFailed) return
                removeConnectionError()
                view.isInvisible = false
                if (!atDocumentStart) {
                    val script = "(() => { if ($initializeDeviceId) { location.reload(); return true; } return false; })()"
                    view.evaluateJavascript(script) { result ->
                        if (webView === view && result != "true") {
                            dismissStartupOverlay(animate = true)
                        }
                    }
                } else {
                    dismissStartupOverlay(animate = true)
                }
            }

            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                // The bookshelf links back to the Jellyfin home page for sign-in.
                val url = request.url.buildUpon().clearQuery().fragment(null).build()
                if (!request.isForMainFrame || url != webRoot.toUri()) return false
                openJellyfin()
                return true
            }

            @RequiresApi(Build.VERSION_CODES.O)
            override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                if (webView !== view) return true
                Timber.w(
                    "Bookshelf WebView render process gone (didCrash=%s, priority=%d)",
                    detail.didCrash(),
                    detail.rendererPriorityAtExit(),
                )
                releaseWebView()
                serverId = null
                if (!isFinishing && !isDestroyed && lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
                    openSelectedServer()
                }
                return true
            }
        }
        return useNativeWebViewInsets
    }

    private fun initStartupOverlay(savedInstanceState: Bundle?) {
        startupElapsedBaseMs = savedInstanceState
            ?.getLong(STATE_STARTUP_ELAPSED_BASE_MS, 0L)
            ?.takeIf { it > 0L }
            ?: SystemClock.elapsedRealtime()
        binding.startupSplashFooter.applyWindowInsetsAsMargins()
        binding.startupSplashAdvancedButton.setOnClickListener {
            showStartupAdvancedMenu(it)
        }
        if (savedInstanceState?.getBoolean(STATE_STARTUP_OVERLAY_DISMISSED) == true) {
            dismissStartupOverlayImmediate()
        } else {
            startStartupElapsedTimer()
        }
    }

    private fun startStartupElapsedTimer() {
        startupElapsedJob?.cancel()
        startupElapsedJob = null
        if (startupOverlayDismissed) return
        startupElapsedJob = lifecycleScope.launch {
            while (!startupOverlayDismissed) {
                val elapsedSeconds =
                    (SystemClock.elapsedRealtime() - startupElapsedBaseMs).coerceAtLeast(0L) / MILLIS_PER_SECOND
                binding.startupSplashElapsedText.text = getString(R.string.startup_elapsed_time, elapsedSeconds)
                delay(STARTUP_ELAPSED_UPDATE_INTERVAL_MS)
            }
        }
    }

    private fun showStartupAdvancedMenu(anchor: View) {
        startupAdvancedMenu?.dismiss()
        val popupMenu = PopupMenu(
            ContextThemeWrapper(this, R.style.AppTheme_Settings),
            anchor,
            Gravity.TOP or Gravity.CENTER_HORIZONTAL,
        )
        popupMenu.menu.add(Menu.NONE, MENU_ID_ENTER_DIRECTLY, Menu.NONE, R.string.startup_enter_directly)
        if (WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE)) {
            val socks5TitleRes = when {
                socks5Proxy.config != null -> R.string.startup_disable_socks5
                socks5Proxy.savedConfig != null -> R.string.startup_enable_socks5
                else -> R.string.startup_configure_socks5
            }
            popupMenu.menu.add(Menu.NONE, MENU_ID_TOGGLE_SOCKS5, Menu.NONE, socks5TitleRes)
        }
        popupMenu.menu.add(Menu.NONE, MENU_ID_OPEN_SETTINGS, Menu.NONE, R.string.shortcut_settings_short)
        popupMenu.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                MENU_ID_ENTER_DIRECTLY -> {
                    dismissStartupOverlay(animate = true)
                    true
                }
                MENU_ID_TOGGLE_SOCKS5 -> {
                    toggleSocks5FromStartupOverlay()
                    true
                }
                MENU_ID_OPEN_SETTINGS -> {
                    openSettings()
                    true
                }
                else -> false
            }
        }
        popupMenu.setOnDismissListener {
            if (startupAdvancedMenu === it) startupAdvancedMenu = null
        }
        startupAdvancedMenu = popupMenu
        popupMenu.show()
    }

    private fun toggleSocks5FromStartupOverlay() {
        when {
            socks5Proxy.config != null -> preferences.setSocks5ProxyEnabled(false)
            socks5Proxy.savedConfig != null -> {
                if (!preferences.socks5ProxyEnabled) {
                    preferences.setSocks5ProxyEnabled(true)
                } else {
                    socks5Proxy.restoreSavedRoute()
                }
            }
            else -> {
                openSettings()
                return
            }
        }
        startupElapsedBaseMs = SystemClock.elapsedRealtime()
        startStartupElapsedTimer()
        latestStartupResource.value = null
        startupLoadingServerId = null
        currentServer?.let { updateStartupOverlayStatus(it, isConnected = false) }
        openSelectedServer(forceReload = true)
    }

    private fun updateStartupOverlayStatus(server: ServerEntity, isConnected: Boolean, selectingRoute: Boolean = false) {
        if (startupOverlayDismissed) return
        val statusContainer = binding.startupSplashStatusContainer
        val statusRes = when {
            isConnected -> R.string.startup_probe_connected
            selectingRoute -> R.string.startup_probe_selecting_route
            socks5Proxy.config != null -> R.string.startup_probe_connecting_via_proxy
            else -> R.string.startup_probe_connecting
        }
        startupLoadingServerId = server.id.takeIf { isConnected }
        val resource = latestStartupResource.value?.takeIf { it.serverId == startupLoadingServerId }
        if (resource != null) {
            showStartupResource(resource)
        } else {
            binding.startupSplashStatusText.setText(statusRes)
            binding.startupSplashResourceText.isVisible = false
        }
        binding.startupSplashServerText.text = server.hostname
        if (!statusContainer.isVisible) {
            statusContainer.alpha = 0f
            statusContainer.isVisible = true
            statusContainer.animate()
                .alpha(1f)
                .setDuration(STARTUP_STATUS_FADE_DURATION_MS)
                .start()
        }
    }

    private fun reportStartupWebRequest(serverId: Long, request: WebResourceRequest) {
        if (startupOverlayDismissed) return
        if (currentServer?.id != serverId) return
        StartupWebResource.fromRequest(serverId, request)?.let { latestStartupResource.value = it }
    }

    private fun showStartupResource(resource: StartupWebResource) {
        binding.startupSplashStatusText.setText(resource.statusRes)
        binding.startupSplashResourceText.apply {
            text = resource.name
            isVisible = resource.name != null
        }
    }

    private fun dismissStartupOverlayImmediate() {
        dismissStartupOverlay(animate = false)
    }

    private fun dismissStartupOverlay(animate: Boolean) {
        if (startupOverlayDismissed) return
        startupOverlayDismissed = true
        startupAdvancedMenu?.dismiss()
        startupAdvancedMenu = null
        startupElapsedJob?.cancel()
        startupElapsedJob = null
        val overlay = binding.startupSplashOverlay
        if (!overlay.isVisible) return
        if (animate) {
            overlay.animate()
                .alpha(0f)
                .setDuration(STARTUP_OVERLAY_FADE_DURATION_MS)
                .withEndAction {
                    overlay.isVisible = false
                }
                .start()
        } else {
            overlay.animate().cancel()
            overlay.alpha = 0f
            overlay.isVisible = false
        }
    }

    private fun showConnectionError(view: WebView, containerHandlesInsets: Boolean) {
        view.isInvisible = true
        val errorBinding = connectionError ?: ViewBookshelfConnectionErrorBinding.inflate(layoutInflater, container, false).also {
            connectionError = it
            ViewCompat.setAccessibilityPaneTitle(it.root, getString(R.string.connection_error_unable_to_reach_sever))
            if (!containerHandlesInsets) {
                ViewCompat.setOnApplyWindowInsetsListener(it.root) { errorView, insets ->
                    val safe = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
                    errorView.setPadding(safe.left, safe.top, safe.right, safe.bottom)
                    insets
                }
            }
            it.retry.setOnClickListener { button ->
                button.isEnabled = false
                if (view.url != null) {
                    view.reload()
                } else {
                    openSelectedServer(forceReload = true)
                }
            }
            container.addView(it.root)
            ViewCompat.requestApplyInsets(it.root)
        }
        errorBinding.retry.isEnabled = true
    }

    private fun removeConnectionError() {
        connectionError?.let { container.removeView(it.root) }
        connectionError = null
    }

    private fun showConnectDialog() {
        if (connectDialog?.isShowing == true) return
        connectDialog = AlertDialog.Builder(this)
            .setTitle(R.string.connect_to_server_title)
            .setPositiveButton(R.string.app_name) { _, _ -> openJellyfin() }
            .setNegativeButton(android.R.string.cancel) { _, _ -> finish() }
            .setOnCancelListener { finish() }
            .show()
    }

    private fun openJellyfin() {
        startActivity(Intent.makeMainActivity(ComponentName(this, MainActivity::class.java)))
    }

    private fun openSettings() {
        val intent = Intent.makeMainActivity(ComponentName(this, MainActivity::class.java)).apply {
            action = Constants.ACTION_OPEN_SETTINGS
        }
        startActivity(intent)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(STATE_STARTUP_OVERLAY_DISMISSED, startupOverlayDismissed)
        outState.putLong(STATE_STARTUP_ELAPSED_BASE_MS, startupElapsedBaseMs)
        val navigation = Bundle()
        if (webView?.saveState(navigation) != null) {
            navigation.putLong(SERVER_ID, requireNotNull(serverId))
            outState.putBundle(NAVIGATION_STATE, navigation)
        } else {
            outState.putBundle(NAVIGATION_STATE, savedNavigation)
        }
    }

    override fun onStop() {
        preferences.unregisterListener(serverListener)
        super.onStop()
    }

    private fun releaseWebView() {
        removeConnectionError()
        loadedNetworkState = null
        startupLoadingServerId = null
        webView?.let {
            container.removeView(it)
            it.destroy()
        }
        webView = null
    }

    override fun onDestroy() {
        startupAdvancedMenu?.dismiss()
        startupAdvancedMenu = null
        startupElapsedJob?.cancel()
        startupElapsedJob = null
        if (::binding.isInitialized) {
            binding.startupSplashStatusContainer.animate().cancel()
        }
        connectDialog?.dismiss()
        releaseWebView()
        super.onDestroy()
    }

    private companion object {
        const val NAVIGATION_STATE = "bookshelfNavigation"
        const val SERVER_ID = "serverId"
        const val STATE_STARTUP_OVERLAY_DISMISSED = "startup_overlay_dismissed"
        const val STATE_STARTUP_ELAPSED_BASE_MS = "startup_elapsed_base_ms"
        const val STARTUP_OVERLAY_FADE_DURATION_MS = 150L
        const val STARTUP_STATUS_FADE_DURATION_MS = 120L
        const val STARTUP_ELAPSED_UPDATE_INTERVAL_MS = 100L
        const val MILLIS_PER_SECOND = 1000.0
        const val MENU_ID_ENTER_DIRECTLY = 1
        const val MENU_ID_TOGGLE_SOCKS5 = 2
        const val MENU_ID_OPEN_SETTINGS = 3
    }
}
