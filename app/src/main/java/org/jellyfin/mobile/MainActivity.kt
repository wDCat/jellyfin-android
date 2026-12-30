package org.jellyfin.mobile

import android.app.ActivityManager
import android.app.Service
import android.content.ComponentName
import android.content.Intent
import android.content.ServiceConnection
import android.graphics.Color
import android.os.Bundle
import android.os.IBinder
import android.os.Process
import android.provider.Settings
import android.view.OrientationEventListener
import android.view.View
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.SystemBarStyle
import androidx.activity.addCallback
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.splashscreen.SplashScreen
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import androidx.core.view.isVisible
import androidx.fragment.app.Fragment
import androidx.fragment.app.FragmentManager
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.withStarted
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import org.jellyfin.mobile.app.AppPreferences
import org.jellyfin.mobile.data.entity.ServerEntity
import org.jellyfin.mobile.events.ActivityEventHandler
import org.jellyfin.mobile.network.HostsWebViewProxy
import org.jellyfin.mobile.network.Socks5Proxy
import org.jellyfin.mobile.player.cast.Chromecast
import org.jellyfin.mobile.player.cast.IChromecast
import org.jellyfin.mobile.player.ui.PlayerFragment
import org.jellyfin.mobile.settings.SettingsFragment
import org.jellyfin.mobile.settings.Socks5ProxySettingsFragment
import org.jellyfin.mobile.setup.ConnectFragment
import org.jellyfin.mobile.setup.StartupProbeFragment
import org.jellyfin.mobile.utils.AndroidVersion
import org.jellyfin.mobile.utils.BackPressInterceptor
import org.jellyfin.mobile.utils.BluetoothPermissionHelper
import org.jellyfin.mobile.utils.Constants
import org.jellyfin.mobile.utils.PermissionRequestHelper
import org.jellyfin.mobile.utils.SmartOrientationListener
import org.jellyfin.mobile.utils.extensions.addFragment
import org.jellyfin.mobile.utils.extensions.replaceFragment
import org.jellyfin.mobile.utils.isWebViewSupported
import org.jellyfin.mobile.webapp.RemotePlayerService
import org.jellyfin.mobile.webapp.WebViewFragment
import org.koin.android.ext.android.get
import org.koin.android.ext.android.inject
import org.koin.androidx.fragment.android.setupKoinFragmentFactory
import org.koin.androidx.viewmodel.ext.android.viewModel
import timber.log.Timber

class MainActivity : AppCompatActivity() {
    private val appPreferences: AppPreferences by inject()
    private val hostsWebViewProxy: HostsWebViewProxy by inject()
    private val socks5Proxy: Socks5Proxy by inject()
    private val activityEventHandler: ActivityEventHandler = get()
    val mainViewModel: MainViewModel by viewModel()
    val bluetoothPermissionHelper: BluetoothPermissionHelper = BluetoothPermissionHelper(this, get())
    val chromecast: IChromecast = Chromecast()
    private val permissionRequestHelper: PermissionRequestHelper by inject()

    private var exitProcessOnDestroy = false
    private var startedDirectlyInSettings = false
    private var pendingOpenSettings = false
    private var startupOverlayDismissed = false
    private var startupSplashOverlay: View? = null
    private var startupSplashStatusContainer: View? = null
    private var startupSplashStatusText: TextView? = null
    private var startupSplashServerText: TextView? = null
    private val startupOverlayTimeoutRunnable = Runnable {
        Timber.w("Startup overlay safety timeout reached (%dms)", STARTUP_OVERLAY_TIMEOUT_MS)
        dismissStartupOverlay(animate = true)
    }

    var serviceBinder: RemotePlayerService.ServiceBinder? = null
        private set
    private val serviceConnection: ServiceConnection = object : ServiceConnection {
        override fun onServiceConnected(componentName: ComponentName, binder: IBinder) {
            serviceBinder = binder as? RemotePlayerService.ServiceBinder
        }

        override fun onServiceDisconnected(componentName: ComponentName) {
            serviceBinder = null
        }
    }

    private val orientationListener: OrientationEventListener by lazy { SmartOrientationListener(this) }

    /**
     * Passes back press events onto the currently visible [Fragment] if it implements the [BackPressInterceptor] interface.
     *
     * If the current fragment does not implement [BackPressInterceptor] or has decided not to intercept the event
     * (see result of [BackPressInterceptor.onInterceptBackPressed]), the topmost backstack entry will be popped.
     *
     * At the root, use the dispatcher's fallback handler unless ending the process on exit is enabled.
     */
    private val onBackPressedCallback: OnBackPressedCallback.() -> Unit = callback@{
        val currentFragment = supportFragmentManager.findFragmentById(R.id.fragment_container)
        if (currentFragment is BackPressInterceptor && currentFragment.onInterceptBackPressed()) {
            // Top fragment handled back press
            return@callback
        }

        // This is the same default action as in Activity.onBackPressed
        if (!supportFragmentManager.isStateSaved && supportFragmentManager.popBackStackImmediate()) {
            // Removed fragment from back stack
            return@callback
        }

        if (startedDirectlyInSettings && !supportFragmentManager.isStateSaved) {
            startedDirectlyInSettings = false
            handleServerState(
                mainViewModel.serverState.value,
                mainViewModel.verifiedServerId.value,
                mainViewModel.probeFailedServerId.value,
            )
            return@callback
        }

        if (shouldEndProcessOnExit) {
            exitApp()
            return@callback
        }

        // Let the system handle the back press
        isEnabled = false
        // Make sure that we *really* call the fallback handler
        assert(!onBackPressedDispatcher.hasEnabledCallbacks()) {
            "MainActivity should be the lowest onBackPressCallback"
        }
        onBackPressedDispatcher.onBackPressed()
        isEnabled = true // re-enable callback in case activity isn't finished
    }

    private val shouldEndProcessOnExit: Boolean
        get() = BuildConfig.DEBUG && appPreferences.endProcessOnExit

    internal fun exitApp() {
        if (shouldEndProcessOnExit) {
            exitProcessOnDestroy = true
            finishAndRemoveTask()
        } else if (serviceBinder?.isPlaying == true) {
            moveTaskToBack(false)
        } else {
            finish()
        }
    }

    internal fun restartApp() {
        appPreferences.flush()
        stopService(Intent(this, RemotePlayerService::class.java))
        val intent = Intent(this, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
        }
        startActivity(intent)
        Process.killProcess(Process.myPid())
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        val splashScreen = installSplashScreen()
        splashScreen.setKeepOnScreenCondition {
            !startedDirectlyInSettings && mainViewModel.serverState.value is ServerState.Pending
        }
        setupSplashExitListener(splashScreen)
        setupKoinFragmentFactory()
        // The app uses a dark background regardless of the system theme.
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
        )
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        initStartupOverlay(savedInstanceState)

        // Check WebView support
        if (!isWebViewSupported()) {
            dismissStartupOverlayImmediate()
            AlertDialog.Builder(this).apply {
                setTitle(R.string.dialog_web_view_not_supported)
                setMessage(R.string.dialog_web_view_not_supported_message)
                setCancelable(false)
                if (AndroidVersion.isAtLeastN) {
                    setNeutralButton(R.string.dialog_button_open_settings) { _, _ ->
                        startActivity(Intent(Settings.ACTION_WEBVIEW_SETTINGS))
                        Toast.makeText(context, R.string.toast_reopen_after_change, Toast.LENGTH_LONG).show()
                        finishAfterTransition()
                    }
                }
                setNegativeButton(R.string.dialog_button_close_app) { _, _ ->
                    finishAfterTransition()
                }
            }.show()
            return
        }

        // Pre-warm process-wide WebView proxy rules as early as possible.
        hostsWebViewProxy.ensureApplied {}

        // Bind player service
        bindService(Intent(this, RemotePlayerService::class.java), serviceConnection, Service.BIND_AUTO_CREATE)

        // Subscribe to activity events
        with(activityEventHandler) { subscribe() }

        startedDirectlyInSettings = savedInstanceState?.getBoolean(STATE_STARTED_DIRECTLY_IN_SETTINGS) == true
        if (savedInstanceState == null && intent?.action == Constants.ACTION_OPEN_SETTINGS) {
            startedDirectlyInSettings = true
            intent.action = null
            dismissStartupOverlayImmediate()
            supportFragmentManager.replaceFragment<SettingsFragment>()
        } else if (startedDirectlyInSettings) {
            dismissStartupOverlayImmediate()
        }

        // Load UI
        lifecycleScope.launch {
            combine(
                mainViewModel.serverState,
                mainViewModel.verifiedServerId,
                mainViewModel.probeFailedServerId,
            ) { state, verifiedId, probeFailedId ->
                Triple(state, verifiedId, probeFailedId)
            }.collectLatest { (state, verifiedId, probeFailedId) ->
                lifecycle.withStarted {
                    handleServerState(state, verifiedId, probeFailedId)
                }
            }
        }

        // Handle back presses
        onBackPressedDispatcher.addCallback(this, onBackPressed = onBackPressedCallback)

        // Setup Chromecast
        chromecast.initializePlugin(this)
    }

    override fun onStart() {
        super.onStart()
        orientationListener.enable()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent.action == Constants.ACTION_OPEN_SETTINGS) {
            intent.action = null
            if (!supportFragmentManager.isStateSaved) {
                openSettingsFromShortcut()
            } else {
                pendingOpenSettings = true
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(STATE_STARTED_DIRECTLY_IN_SETTINGS, startedDirectlyInSettings)
        outState.putBoolean(STATE_STARTUP_OVERLAY_DISMISSED, startupOverlayDismissed)
    }

    override fun onPostResume() {
        super.onPostResume()
        if (pendingOpenSettings && !supportFragmentManager.isStateSaved) {
            pendingOpenSettings = false
            openSettingsFromShortcut()
        }
        if (BuildConfig.DEBUG) {
            (application as JellyfinApplication).showStartupCacheToast()
        }
    }

    private fun openSettingsFromShortcut() {
        dismissStartupOverlayImmediate()
        val currentFragment = supportFragmentManager.findFragmentById(R.id.fragment_container)
        if (currentFragment is SettingsFragment || currentFragment is Socks5ProxySettingsFragment) {
            return
        }
        if (currentFragment == null) {
            startedDirectlyInSettings = true
            supportFragmentManager.replaceFragment<SettingsFragment>()
        } else {
            supportFragmentManager.addFragment<SettingsFragment>()
        }
    }

    private fun setupSplashExitListener(splashScreen: SplashScreen) {
        splashScreen.setOnExitAnimationListener { splashScreenView ->
            // Keep the overlay icon at the spec 288dp size from activity_main.xml;
            // splashScreenView.iconView can report 192dp on Android 12+ with an internal scale.
            splashScreenView.remove()
        }
    }

    private fun initStartupOverlay(savedInstanceState: Bundle?) {
        startupSplashOverlay = findViewById(R.id.startup_splash_overlay)
        startupSplashStatusContainer = findViewById(R.id.startup_splash_status_container)
        startupSplashStatusText = findViewById(R.id.startup_splash_status_text)
        startupSplashServerText = findViewById(R.id.startup_splash_server_text)
        if (savedInstanceState?.getBoolean(STATE_STARTUP_OVERLAY_DISMISSED) == true) {
            dismissStartupOverlayImmediate()
        }
    }

    private fun updateStartupOverlayStatus(server: ServerEntity, isConnected: Boolean) {
        if (startupOverlayDismissed) return
        val statusContainer = startupSplashStatusContainer ?: return
        val statusRes = when {
            isConnected -> R.string.startup_probe_connected
            socks5Proxy.config != null -> R.string.startup_probe_connecting_via_proxy
            else -> R.string.startup_probe_connecting
        }
        startupSplashStatusText?.setText(statusRes)
        startupSplashServerText?.text = server.hostname
        if (!statusContainer.isVisible) {
            statusContainer.alpha = 0f
            statusContainer.isVisible = true
            statusContainer.animate()
                .alpha(1f)
                .setDuration(STARTUP_STATUS_FADE_DURATION_MS)
                .start()
        }
    }

    internal fun onWebappFirstScreenReady() {
        (mainViewModel.serverState.value as? ServerState.Available)?.let { available ->
            mainViewModel.markWebappReady(available.server.id)
        }
        dismissStartupOverlay(animate = true)
    }

    internal fun dismissStartupOverlayImmediate() {
        dismissStartupOverlay(animate = false)
    }

    private fun dismissStartupOverlay(animate: Boolean) {
        if (startupOverlayDismissed) return
        startupOverlayDismissed = true
        val overlay = startupSplashOverlay ?: return
        overlay.removeCallbacks(startupOverlayTimeoutRunnable)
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

    private fun scheduleStartupOverlayTimeout() {
        if (startupOverlayDismissed) return
        val overlay = startupSplashOverlay ?: return
        overlay.removeCallbacks(startupOverlayTimeoutRunnable)
        overlay.postDelayed(startupOverlayTimeoutRunnable, STARTUP_OVERLAY_TIMEOUT_MS)
    }

    private fun handleServerState(state: ServerState, verifiedServerId: Long?, probeFailedServerId: Long?) {
        if (startedDirectlyInSettings) return
        val currentFragment = supportFragmentManager.findFragmentById(R.id.fragment_container)
        if (currentFragment is SettingsFragment || currentFragment is Socks5ProxySettingsFragment) return
        when (state) {
            ServerState.Pending -> {
                // System splash screen stays visible while loading the saved server.
            }
            is ServerState.Unset -> {
                dismissStartupOverlayImmediate()
                if (currentFragment !is ConnectFragment) {
                    supportFragmentManager.replaceFragment<ConnectFragment>()
                }
            }
            is ServerState.Available -> {
                if (probeFailedServerId == state.server.id) {
                    dismissStartupOverlayImmediate()
                } else {
                    updateStartupOverlayStatus(
                        server = state.server,
                        isConnected = verifiedServerId == state.server.id,
                    )
                    scheduleStartupOverlayTimeout()
                }
                supportFragmentManager.showServerFragment(
                    server = state.server,
                    probeFailedServerId = probeFailedServerId,
                    currentFragment = currentFragment,
                )
            }
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray,
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)

        permissionRequestHelper.handleRequestPermissionsResult(requestCode, permissions, grantResults)
    }

    override fun onSupportNavigateUp(): Boolean {
        onBackPressedDispatcher.onBackPressed()
        return true
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        for (fragment in supportFragmentManager.fragments) {
            if (fragment is PlayerFragment && fragment.isVisible) {
                fragment.onUserLeaveHint()
            }
        }
    }

    override fun onStop() {
        super.onStop()
        orientationListener.disable()
    }

    override fun onDestroy() {
        startupSplashOverlay?.removeCallbacks(startupOverlayTimeoutRunnable)
        startupSplashStatusContainer?.animate()?.cancel()
        startupSplashOverlay = null
        startupSplashStatusContainer = null
        startupSplashStatusText = null
        startupSplashServerText = null
        unbindService(serviceConnection)
        chromecast.destroy()
        super.onDestroy()

        if (exitProcessOnDestroy && !hasBookshelfTask()) {
            stopService(Intent(this, RemotePlayerService::class.java))
            Process.killProcess(Process.myPid())
        }
    }

    private fun hasBookshelfTask(): Boolean {
        val manager = getSystemService(ACTIVITY_SERVICE) as ActivityManager
        return manager.appTasks.any { it.taskInfo.baseActivity?.className == BookshelfActivity::class.java.name }
    }

    private companion object {
        const val STATE_STARTED_DIRECTLY_IN_SETTINGS = "started_directly_in_settings"
        const val STATE_STARTUP_OVERLAY_DISMISSED = "startup_overlay_dismissed"
        const val STARTUP_OVERLAY_TIMEOUT_MS = 20000L
        const val STARTUP_OVERLAY_FADE_DURATION_MS = 150L
        const val STARTUP_STATUS_FADE_DURATION_MS = 120L
    }
}

private fun FragmentManager.showServerFragment(
    server: ServerEntity,
    probeFailedServerId: Long?,
    currentFragment: Fragment?,
) {
    val args = Bundle().apply {
        putParcelable(Constants.FRAGMENT_WEB_VIEW_EXTRA_SERVER, server)
    }
    if (probeFailedServerId == server.id) {
        if (currentFragment !is StartupProbeFragment || currentFragment.server != server) {
            replaceFragment<StartupProbeFragment>(args)
        }
    } else if (currentFragment !is WebViewFragment || currentFragment.server != server) {
        replaceFragment<WebViewFragment>(args)
    }
}
