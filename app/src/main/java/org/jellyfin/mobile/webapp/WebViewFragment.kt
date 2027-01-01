package org.jellyfin.mobile.webapp

import android.content.Intent
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.webkit.ValueCallback
import android.webkit.WebChromeClient.FileChooserParams
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.widget.Toast
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.core.view.isVisible
import androidx.fragment.app.Fragment
import androidx.fragment.app.FragmentManager
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.media3.exoplayer.source.MediaSource
import androidx.webkit.WebViewAssetLoader.AssetsPathHandler
import androidx.webkit.WebViewCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.jellyfin.mobile.MainActivity
import org.jellyfin.mobile.MainViewModel
import okhttp3.OkHttpClient
import org.jellyfin.mobile.R
import org.jellyfin.mobile.app.AppPreferences
import org.jellyfin.mobile.app.VIDEO_PROXY_EVENT_CHANNEL
import org.jellyfin.mobile.bridge.ExternalPlayer
import org.jellyfin.mobile.bridge.MediaSegments
import org.jellyfin.mobile.bridge.NativeInterface
import org.jellyfin.mobile.bridge.NativePlayer
import org.jellyfin.mobile.data.entity.ServerEntity
import org.jellyfin.mobile.databinding.FragmentWebviewBinding
import org.jellyfin.mobile.network.CustomHosts
import org.jellyfin.mobile.imagesync.ImageStores
import org.jellyfin.mobile.imagesync.hex
import org.jellyfin.mobile.imagesync.readArtworkProfile
import org.jellyfin.mobile.imagesync.registerArtworkProfile
import org.jellyfin.mobile.network.HostsWebViewProxy
import org.jellyfin.mobile.network.Socks5Proxy
import org.jellyfin.mobile.network.Socks5ProxyConfig
import org.jellyfin.mobile.player.deviceprofile.DeviceProfileBuilder
import org.jellyfin.mobile.player.source.MediaSourceResolver
import org.jellyfin.mobile.player.videoproxy.VideoOverlayManager
import org.jellyfin.mobile.player.videoproxy.VideoProxyBridge
import org.jellyfin.mobile.player.videoproxy.VideoProxyEvent
import org.jellyfin.mobile.setup.ConnectFragment
import org.jellyfin.mobile.utils.AndroidVersion
import org.jellyfin.mobile.utils.BackPressInterceptor
import org.jellyfin.mobile.utils.Constants
import org.jellyfin.mobile.utils.Constants.FRAGMENT_WEB_VIEW_EXTRA_SERVER
import org.jellyfin.mobile.utils.applyDefault
import org.jellyfin.mobile.utils.applyWindowInsetsAsMargins
import org.jellyfin.mobile.utils.extensions.getParcelableCompat
import org.jellyfin.mobile.utils.extensions.replaceFragment
import org.jellyfin.mobile.utils.getWebViewMajorVersion
import org.jellyfin.mobile.utils.requestNoBatteryOptimizations
import org.jellyfin.mobile.utils.runOnUiThread
import org.jellyfin.mobile.webapp.nativeui.NativeMaterialUi
import org.jellyfin.sdk.api.client.ApiClient
import org.jellyfin.sdk.api.client.util.AuthorizationHeaderBuilder
import org.json.JSONObject
import org.koin.android.ext.android.inject
import org.koin.androidx.viewmodel.ext.android.activityViewModel
import org.koin.core.qualifier.named
import timber.log.Timber
import java.net.InetAddress

class WebViewFragment : Fragment(), BackPressInterceptor, JellyfinWebChromeClient.FileChooserListener {
    val appPreferences: AppPreferences by inject()
    private val customHosts: CustomHosts by inject()
    private val socks5Proxy: Socks5Proxy by inject()
    private val hostsWebViewProxy: HostsWebViewProxy by inject()
    private val webViewImageCache: WebViewImageCache by inject()
    private val startupApiPrefetcher: StartupApiPrefetcher by inject()
    private val httpClient: OkHttpClient by inject()
    private val imageStores: ImageStores by inject()
    private var reportedArtworkProfile: Pair<String, String>? = null
    private val mediaSourceFactory: MediaSource.Factory by inject()
    private var loadedNetworkState: WebViewNetworkState? = null
    private val mainViewModel: MainViewModel by activityViewModel()
    private val webappFunctionChannel: WebappFunctionChannel by inject()
    private lateinit var assetsPathHandler: AssetsPathHandler
    private lateinit var jellyfinWebViewClient: JellyfinWebViewClient
    private val nativePlayer: NativePlayer by inject()
    private val videoProxyBridge: VideoProxyBridge by inject()
    private val videoProxyEventChannel: Channel<VideoProxyEvent> by inject(named(VIDEO_PROXY_EVENT_CHANNEL))
    private val mediaSourceResolver: MediaSourceResolver by inject()
    private val apiClient: ApiClient by inject()
    private val deviceProfileBuilder: DeviceProfileBuilder by inject()
    private lateinit var externalPlayer: ExternalPlayer
    private val mediaSegments: MediaSegments by inject()
    private var videoOverlayManager: VideoOverlayManager? = null
    internal var pageCache: PageCacheBridge? = null
        private set
    private var nativeUi: NativeMaterialUi? = null
    private var compositorRecovery: WebViewCompositorRecovery? = null
    private var pendingRenderProcessRecoveryUrl: String? = null
    private var pendingConnectionError = false
    private var initialUrl: String? = null

    // Settings overlays this fragment, so closing it does not necessarily call onResume.
    private val nativeUiPreference = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == Constants.PREF_WEBVIEW_IMAGE_CACHE_MAX_SIZE_MB) pageCache?.updatePolicy()
        if (key == Constants.PREF_NATIVE_MATERIAL_UI) nativeUi?.setEnabled(appPreferences.nativeMaterialUi)
    }
    private val backStackListener = FragmentManager.OnBackStackChangedListener {
        if (parentFragmentManager.findFragmentById(R.id.fragment_container) === this) {
            webViewBinding?.webView?.let(::reloadIfNetworkChanged)
        }
    }
    private var previousWindowFormat: Int? = null
    private var appliedWebViewBackground: Int? = null

    lateinit var server: ServerEntity
        private set
    private var connected = false
    private val timeoutRunnable = Runnable {
        handleError()
    }
    private val showLoadingContainerRunnable = Runnable {
        webViewBinding?.loadingContainer?.isVisible = true
    }

    // UI
    private var webViewBinding: FragmentWebviewBinding? = null

    // External file access
    private var fileChooserActivityLauncher: ActivityResultLauncher<Intent> = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        fileChooserCallback?.onReceiveValue(FileChooserParams.parseResult(result.resultCode, result.data))
    }
    private var fileChooserCallback: ValueCallback<Array<Uri>>? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        server = requireNotNull(requireArguments().getParcelableCompat(FRAGMENT_WEB_VIEW_EXTRA_SERVER)) {
            "Server entity has not been supplied!"
        }
        initialUrl = requireArguments().getString(EXTRA_INITIAL_URL)

        val mainActivity = activity as? MainActivity
        assetsPathHandler = AssetsPathHandler(requireContext())
        jellyfinWebViewClient = object : JellyfinWebViewClient(
            lifecycleScope,
            server,
            assetsPathHandler,
            mainViewModel,
            webViewImageCache,
            startupApiPrefetcher,
        ) {
            override fun shouldInterceptRequest(webView: WebView, request: WebResourceRequest): WebResourceResponse? {
                mainActivity?.reportStartupWebRequest(server.id, request)
                return super.shouldInterceptRequest(webView, request)
            }

            override fun onPageStarted(view: WebView, url: String, favicon: Bitmap?) {
                super.onPageStarted(view, url, favicon)
                pageCache?.reset()
                nativeUi?.reset()
            }

            override fun onConnectedToWebapp() {
                val webViewBinding = webViewBinding ?: return
                val webView = webViewBinding.webView
                webView.removeCallbacks(timeoutRunnable)
                webView.removeCallbacks(showLoadingContainerRunnable)
                connected = true
                mainViewModel.markServerVerified(server.id)
                runOnUiThread {
                    webViewBinding.loadingContainer.isVisible = false
                }
                requestNoBatteryOptimizations(webViewBinding.root)
            }

            override fun onErrorReceived() {
                handleError()
            }

            override fun onRenderProcessGone(didCrash: Boolean): Boolean {
                handleRenderProcessGone(didCrash)
                return true
            }
        }
        externalPlayer = ExternalPlayer(requireContext(), this, requireActivity().activityResultRegistry)
    }

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        return FragmentWebviewBinding.inflate(inflater, container, false).also { binding ->
            webViewBinding = binding
        }.root
    }

    @Suppress("LongMethod")
    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        val binding = webViewBinding!!
        val webView = binding.webView

        // Initialize video overlay manager if video proxy is enabled
        if (appPreferences.videoProxyEnabled) {
            previousWindowFormat = activity?.window?.attributes?.format
            updateVideoOverlayCompositing(webView, false)

            videoOverlayManager = VideoOverlayManager(
                context = requireContext(),
                appPreferences = appPreferences,
                webappFunctionChannel = webappFunctionChannel,
                coroutineScope = viewLifecycleOwner.lifecycleScope,
                mediaSourceResolver = mediaSourceResolver,
                apiClient = apiClient,
                deviceProfileBuilder = deviceProfileBuilder,
                mediaSourceFactory = mediaSourceFactory,
                httpClient = httpClient,
                playbackAnimationEnd = { nativeUi?.playbackAnimationEnd ?: 0L },
                onOverlayVisibilityChanged = { visible -> updateVideoOverlayCompositing(webView, visible) },
            ).also { manager ->
                manager.initialize(binding.videoOverlayContainer, binding.videoSubtitleContainer, webView)

                // Forward events from bridge to manager
                viewLifecycleOwner.lifecycleScope.launch {
                    for (event in videoProxyEventChannel) {
                        manager.eventChannel.trySend(event)
                    }
                }
            }
        }

        // Setup WebView
        webView.initialize()
        parentFragmentManager.addOnBackStackChangedListener(backStackListener)
        compositorRecovery = WebViewCompositorRecovery(
            webView = webView,
            videoProxyEnabled = appPreferences.videoProxyEnabled,
            isOverlayCompositingActive = { videoOverlayManager?.isOverlayCompositingActive() == true },
            applyCompositing = { visible, forceWindowFormat ->
                updateVideoOverlayCompositing(webView, visible, forceWindowFormat)
            },
        ).also(viewLifecycleOwner.lifecycle::addObserver)

        webViewBinding!!.useDifferentServerButton.setOnClickListener {
            webView.removeCallbacks(timeoutRunnable)
            webView.stopLoading()
            webViewBinding!!.loadingContainer.isVisible = false
            onSelectServer(error = false)
        }

        // Process JS functions called from other components (e.g. the PlayerActivity)
        viewLifecycleOwner.lifecycleScope.launch {
            for (function in webappFunctionChannel) {
                webView.evaluateJavascript(function, null)
            }
        }
    }

    override fun onInterceptBackPressed(): Boolean {
        return connected && webappFunctionChannel.goBack()
    }

    override fun onResume() {
        super.onResume()
        val recoveryUrl = pendingRenderProcessRecoveryUrl
        if (recoveryUrl != null && isAdded && !parentFragmentManager.isStateSaved) {
            pendingRenderProcessRecoveryUrl = null
            parentFragmentManager.replaceFragment<WebViewFragment>(
                Bundle().apply {
                    putParcelable(FRAGMENT_WEB_VIEW_EXTRA_SERVER, server)
                    putString(EXTRA_INITIAL_URL, recoveryUrl)
                },
            )
            return
        }
        videoOverlayManager?.resumePlaybackInfo()
        val webView = webViewBinding?.webView ?: return
        reloadIfNetworkChanged(webView)
    }

    override fun onPause() {
        super.onPause()
        videoOverlayManager?.pauseAll()
    }

    override fun onDestroyView() {
        parentFragmentManager.removeOnBackStackChangedListener(backStackListener)
        appPreferences.unregisterListener(nativeUiPreference)
        compositorRecovery?.cancel()
        compositorRecovery = null
        pageCache?.release()
        pageCache = null
        nativeUi?.release()
        nativeUi = null
        super.onDestroyView()
        videoOverlayManager?.release()
        videoOverlayManager = null
        previousWindowFormat?.let { format -> activity?.window?.setFormat(format) }
        previousWindowFormat = null
        appliedWebViewBackground = null
        webViewBinding = null
    }

    private fun updateVideoOverlayCompositing(
        webView: WebView,
        visible: Boolean,
        forceWindowFormat: Boolean = false,
    ) {
        webViewBinding?.videoOverlayContainer?.isVisible = visible
        // Keep per-pixel alpha while a native video (including a paused frame) is visible,
        // so the window composites translucent subtitle backgrounds over its SurfaceView.
        val format = if (visible) PixelFormat.TRANSLUCENT else PixelFormat.OPAQUE
        activity?.window?.let { window ->
            if (forceWindowFormat || window.attributes.format != format) {
                window.setFormat(format)
            }
        }
        // Color.TRANSPARENT (0) lets Chromium drop the WebView layer after the GPU context
        // is lost in the background. Alpha 1 is invisible, but keeps the layer so the page
        // can composite over the SurfaceView again instead of showing the black underlay.
        val background = if (visible) {
            OVERLAY_WEB_VIEW_BACKGROUND
        } else {
            webView.context.getColor(R.color.theme_background)
        }
        if (appliedWebViewBackground != background) {
            appliedWebViewBackground = background
            webView.setBackgroundColor(background)
        }
    }

    private fun WebView.initialize() {
        val webViewVersion = getWebViewMajorVersion()
        // M144 forwards system bar and cutout insets to CSS while the page draws behind the bars.
        if (webViewVersion < Constants.WEB_VIEW_SAFE_AREA_VERSION) {
            applyWindowInsetsAsMargins()
        }
        if (!appPreferences.ignoreWebViewChecks && webViewVersion < Constants.MINIMUM_WEB_VIEW_VERSION) {
            showOutdatedWebViewDialog(this)
            return
        }

        webViewClient = jellyfinWebViewClient
        webChromeClient = JellyfinWebChromeClient(
            this@WebViewFragment,
            videoProxyEnabled = appPreferences.videoProxyEnabled,
        )
        if (AndroidVersion.isAtLeastO) {
            // Keep the renderer bound to the host process priority when hidden so vendor
            // freezers and LMK do not prematurely freeze or kill it ahead of the app.
            setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_BOUND, false)
        }
        settings.applyDefault()
        // Native-to-web fallback finishes after the original play gesture has expired.
        settings.mediaPlaybackRequiresUserGesture = false
        addJavascriptInterface(NativeInterface(requireContext()), "NativeInterface")
        addJavascriptInterface(nativePlayer, "NativePlayer")
        addJavascriptInterface(externalPlayer, "ExternalPlayer")
        addJavascriptInterface(mediaSegments, "MediaSegments")
        addJavascriptInterface(videoProxyBridge, "VideoProxyBridge")

        pageCache = PageCacheBridge(
            this, jellyfinWebViewClient, webViewImageCache, viewLifecycleOwner.lifecycleScope, ::reportArtworkProfile,
        ).also { it.install(server.hostname) }
        nativeUi = NativeMaterialUi.install(
            requireActivity(), this, webViewBinding!!.nativeUiOverlay, server.hostname, appPreferences.nativeMaterialUi,
        ) { videoOverlayManager?.visiblePlaybackSurface() }
        appPreferences.registerListener(nativeUiPreference)
        val webView = this
        viewLifecycleOwner.lifecycleScope.launch {
            if (mainViewModel.awaitServerStartup(server.id) && mainViewModel.probeFailedServerId.value != server.id) {
                loadWithHosts(webView)
            }
        }
    }

    private fun currentNetworkState(): WebViewNetworkState {
        val socks5Config = socks5Proxy.config
        return WebViewNetworkState(
            customHosts = customHosts.entries,
            socks5Config = socks5Config,
            autoImageDataSaver = socks5Config != null && appPreferences.socks5ProxyAutoDataSaver,
            autoPreferStrm = socks5Config != null && appPreferences.socks5ProxyAutoPreferStrm,
        )
    }

    internal fun artworkProfile(user: String, result: (String?) -> Unit) {
        val web = webViewBinding?.webView
        val current = jellyfinWebViewClient.artworkUser
        if (web == null || (current != null && current != user)) {
            result(null)
            return
        }
        web.readArtworkProfile(user, socks5Proxy.config != null && appPreferences.socks5ProxyAutoDataSaver, result)
    }

    private fun reportArtworkProfile(user: String) {
        artworkProfile(user) { profile ->
            if (profile == null || jellyfinWebViewClient.artworkUser != user || webViewBinding == null) return@artworkProfile
            if (reportedArtworkProfile == (user to profile)) return@artworkProfile
            viewLifecycleOwner.lifecycleScope.launch {
                val account = withContext(Dispatchers.IO) { imageStores.account() } ?: return@launch
                if (account.server.id != server.id || account.hex != user || jellyfinWebViewClient.artworkUser != user) {
                    return@launch
                }
                reportedArtworkProfile = user to profile
                val authorization = AuthorizationHeaderBuilder.buildHeader(
                    clientName = apiClient.clientInfo.name,
                    clientVersion = apiClient.clientInfo.version,
                    deviceId = apiClient.deviceInfo.id,
                    deviceName = apiClient.deviceInfo.name,
                    accessToken = account.user.accessToken,
                )
                httpClient.registerArtworkProfile(server.hostname, authorization, JSONObject(profile))
            }
        }
    }

    internal fun reloadForNetworkChange() {
        webViewBinding?.webView?.let(::reloadIfNetworkChanged)
    }

    private fun reloadIfNetworkChanged(webView: WebView) {
        if (loadedNetworkState != null && loadedNetworkState != currentNetworkState()) {
            loadWithHosts(webView)
        } else if (pendingConnectionError) {
            pendingConnectionError = false
            onSelectServer(error = true)
        }
    }

    private fun loadWithHosts(webView: WebView) {
        pendingConnectionError = false
        webView.removeCallbacks(timeoutRunnable)
        webView.removeCallbacks(showLoadingContainerRunnable)
        webView.stopLoading()
        hostsWebViewProxy.ensureApplied { success ->
            if (webViewBinding?.webView !== webView) return@ensureApplied
            if (!success) {
                val errorRes = if (socks5Proxy.config != null) {
                    R.string.socks5_proxy_failed
                } else {
                    R.string.custom_hosts_proxy_failed
                }
                Toast.makeText(requireContext(), errorRes, Toast.LENGTH_LONG).show()
                handleError()
                return@ensureApplied
            }
            loadedNetworkState = currentNetworkState()
            val targetUrl = initialUrl?.also { initialUrl = null } ?: "${server.hostname.trimEnd('/')}/"
            webView.loadUrl(targetUrl)
            webView.postDelayed(timeoutRunnable, Constants.INITIAL_CONNECTION_TIMEOUT)
            webView.postDelayed(showLoadingContainerRunnable, Constants.SHOW_PROGRESS_BAR_DELAY)
        }
    }

    private fun showOutdatedWebViewDialog(webView: WebView) {
        (activity as? MainActivity)?.dismissStartupOverlayImmediate()
        AlertDialog.Builder(requireContext()).apply {
            setTitle(R.string.dialog_web_view_outdated)
            setMessage(R.string.dialog_web_view_outdated_message)
            setCancelable(false)

            val webViewPackage = WebViewCompat.getCurrentWebViewPackage(context)
            if (webViewPackage != null) {
                val marketUri = Uri.Builder().apply {
                    scheme("market")
                    authority("details")
                    appendQueryParameter("id", webViewPackage.packageName)
                }.build()
                val referrerUri = Uri.Builder().apply {
                    scheme("android-app")
                    authority(context.packageName)
                }.build()

                val marketIntent = Intent(Intent.ACTION_VIEW).apply {
                    data = marketUri
                    putExtra(Intent.EXTRA_REFERRER, referrerUri)
                }

                // Only show button if the intent can be resolved
                if (marketIntent.resolveActivity(context.packageManager) != null) {
                    setNegativeButton(R.string.dialog_button_check_for_updates) { _, _ ->
                        startActivity(marketIntent)
                        requireActivity().finishAfterTransition()
                    }
                }
            }
            if (AndroidVersion.isAtLeastN) {
                setPositiveButton(R.string.dialog_button_open_settings) { _, _ ->
                    startActivity(Intent(Settings.ACTION_WEBVIEW_SETTINGS))
                    Toast.makeText(context, R.string.toast_reopen_after_change, Toast.LENGTH_LONG).show()
                    requireActivity().finishAfterTransition()
                }
            }
            setNeutralButton(R.string.dialog_button_ignore) { _, _ ->
                appPreferences.ignoreWebViewChecks = true
                // Re-initialize
                webView.initialize()
            }
        }.show()
    }

    private fun onSelectServer(error: Boolean = false) = runOnUiThread {
        val activity = activity
        (activity as? MainActivity)?.dismissStartupOverlayImmediate()
        if (activity != null && activity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
            if (parentFragmentManager.findFragmentById(R.id.fragment_container) !== this) {
                if (error) pendingConnectionError = true
                return@runOnUiThread
            }
            val extras = when {
                error -> Bundle().apply {
                    putBoolean(Constants.FRAGMENT_CONNECT_EXTRA_ERROR, true)
                }
                else -> null
            }
            parentFragmentManager.replaceFragment<ConnectFragment>(extras)
        }
    }

    private fun handleRenderProcessGone(didCrash: Boolean) {
        val binding = webViewBinding ?: return
        val webView = binding.webView
        val baseUrl = "${server.hostname.trimEnd('/')}/"
        val currentUrl = webView.url
        val recoveryUrl = if (!currentUrl.isNullOrBlank() && currentUrl.startsWith(baseUrl)) {
            currentUrl
        } else {
            baseUrl
        }
        Timber.w("Recovering WebView after render process gone (didCrash=%s, url=%s)", didCrash, recoveryUrl)
        connected = false
        webView.removeCallbacks(timeoutRunnable)
        webView.removeCallbacks(showLoadingContainerRunnable)
        compositorRecovery?.cancel()
        compositorRecovery = null
        nativeUi?.release()
        nativeUi = null
        videoOverlayManager?.release()
        videoOverlayManager = null
        (webView.parent as? ViewGroup)?.removeView(webView)
        webView.destroy()

        if (isAdded && !parentFragmentManager.isStateSaved) {
            parentFragmentManager.replaceFragment<WebViewFragment>(
                Bundle().apply {
                    putParcelable(FRAGMENT_WEB_VIEW_EXTRA_SERVER, server)
                    putString(EXTRA_INITIAL_URL, recoveryUrl)
                },
            )
        } else {
            pendingRenderProcessRecoveryUrl = recoveryUrl
        }
    }

    private fun handleError() {
        connected = false
        onSelectServer(error = true)
    }

    override fun onShowFileChooser(intent: Intent, filePathCallback: ValueCallback<Array<Uri>>) {
        fileChooserCallback = filePathCallback
        fileChooserActivityLauncher.launch(intent)
    }

    private data class WebViewNetworkState(
        val customHosts: Map<String, InetAddress>,
        val socks5Config: Socks5ProxyConfig?,
        val autoImageDataSaver: Boolean,
        val autoPreferStrm: Boolean,
    )

    private companion object {
        const val OVERLAY_WEB_VIEW_BACKGROUND = 0x01000000
        const val EXTRA_INITIAL_URL = "org.jellyfin.mobile.intent.extra.INITIAL_URL"
    }
}
