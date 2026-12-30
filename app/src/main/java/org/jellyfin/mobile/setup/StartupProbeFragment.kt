package org.jellyfin.mobile.setup

import android.os.Bundle
import android.view.ContextThemeWrapper
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.core.view.updatePadding
import androidx.fragment.app.Fragment
import androidx.fragment.app.FragmentManager
import androidx.lifecycle.lifecycleScope
import androidx.webkit.WebViewFeature
import com.google.android.material.color.MaterialColors
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import org.jellyfin.mobile.MainViewModel
import org.jellyfin.mobile.R
import org.jellyfin.mobile.app.AppPreferences
import org.jellyfin.mobile.data.entity.ServerEntity
import org.jellyfin.mobile.databinding.FragmentStartupProbeBinding
import org.jellyfin.mobile.events.ActivityEvent
import org.jellyfin.mobile.events.ActivityEventHandler
import org.jellyfin.mobile.network.CustomHosts
import org.jellyfin.mobile.network.Socks5Proxy
import org.jellyfin.mobile.network.Socks5ProxyConfig
import org.jellyfin.mobile.network.StartupConnectionProbe
import org.jellyfin.mobile.utils.Constants
import org.jellyfin.mobile.utils.extensions.getParcelableCompat
import org.koin.android.ext.android.inject
import org.koin.androidx.viewmodel.ext.android.activityViewModel
import timber.log.Timber
import java.io.InterruptedIOException
import java.net.ConnectException
import java.net.InetAddress
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLException
import com.google.android.material.R as MaterialR

class StartupProbeFragment : Fragment() {
    private val mainViewModel: MainViewModel by activityViewModel()
    private val appPreferences: AppPreferences by inject()
    private val startupConnectionProbe: StartupConnectionProbe by inject()
    private val customHosts: CustomHosts by inject()
    private val socks5Proxy: Socks5Proxy by inject()
    private val activityEventHandler: ActivityEventHandler by inject()

    lateinit var server: ServerEntity
        private set

    private var _binding: FragmentStartupProbeBinding? = null
    private val binding get() = _binding!!

    private var probeJob: Job? = null
    private var probedNetworkState: Pair<Map<String, InetAddress>, Socks5ProxyConfig?>? = null
    private var lastProbeFailed = false

    private val backStackListener = FragmentManager.OnBackStackChangedListener {
        if (parentFragmentManager.findFragmentById(R.id.fragment_container) === this) {
            if (probedNetworkState != currentNetworkState() || lastProbeFailed) {
                startProbe()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        server = requireNotNull(requireArguments().getParcelableCompat(Constants.FRAGMENT_WEB_VIEW_EXTRA_SERVER)) {
            "Server entity has not been supplied!"
        }
    }

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        val localInflater = inflater.cloneInContext(ContextThemeWrapper(requireContext(), R.style.AppTheme_Settings))
        return FragmentStartupProbeBinding.inflate(localInflater, container, false).also {
            _binding = it
        }.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        ViewCompat.setOnApplyWindowInsetsListener(binding.startupScrollView) { target, windowInsets ->
            val insets = windowInsets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout(),
            )
            target.updatePadding(
                left = insets.left,
                top = insets.top,
                right = insets.right,
                bottom = insets.bottom,
            )
            windowInsets
        }
        binding.startupRetryButton.setOnClickListener { startProbe() }
        binding.startupToggleSocks5Button.setOnClickListener {
            appPreferences.setSocks5ProxyEnabled(!appPreferences.socks5ProxyEnabled)
            startProbe()
        }
        binding.startupSwitchServerButton.setOnClickListener {
            probeJob?.cancel()
            mainViewModel.resetServer()
        }
        binding.startupSettingsButton.setOnClickListener {
            activityEventHandler.emit(ActivityEvent.OpenSettings())
        }
        parentFragmentManager.addOnBackStackChangedListener(backStackListener)
        startProbe(useStartupFailure = true)
    }

    override fun onDestroyView() {
        probeJob?.cancel()
        probeJob = null
        parentFragmentManager.removeOnBackStackChangedListener(backStackListener)
        _binding = null
        super.onDestroyView()
    }

    private fun currentNetworkState(): Pair<Map<String, InetAddress>, Socks5ProxyConfig?> =
        customHosts.entries to socks5Proxy.config

    private fun startProbe(useStartupFailure: Boolean = false) {
        val currentBinding = _binding ?: return
        probeJob?.cancel()

        val networkState = currentNetworkState()
        probedNetworkState = networkState
        lastProbeFailed = false

        val statusRes = when {
            socks5Proxy.automaticRouteEnabled -> R.string.startup_probe_selecting_route
            networkState.second != null -> R.string.startup_probe_connecting_via_proxy
            else -> R.string.startup_probe_connecting
        }
        currentBinding.startupProgress.isVisible = true
        currentBinding.startupErrorCard.isVisible = false
        currentBinding.startupActionsContainer.isVisible = false
        currentBinding.startupStatusText.setTextAppearance(MaterialR.style.TextAppearance_Material3_TitleMedium)
        currentBinding.startupStatusText.setTextColor(
            MaterialColors.getColor(currentBinding.startupStatusText, MaterialR.attr.colorOnSurface),
        )
        currentBinding.startupStatusText.setText(statusRes)
        currentBinding.startupServerText.text = server.hostname

        probeJob = viewLifecycleOwner.lifecycleScope.launch {
            if (!mainViewModel.awaitServerStartup(server.id)) return@launch
            if (useStartupFailure && mainViewModel.verifiedServerId.value == server.id) return@launch
            val startupFailure = if (useStartupFailure) mainViewModel.takeStartupRouteFailure(server.id) else null
            val result = startupFailure
                ?: startupConnectionProbe.selectAutomaticRoute(server.hostname)
                ?: startupConnectionProbe.probeConfiguredRoute(server.hostname)
            if (!isAdded || _binding == null) return@launch
            probedNetworkState = currentNetworkState()
            handleProbeResult(result)
        }
    }

    private fun handleProbeResult(result: StartupConnectionProbe.Result) {
        val currentBinding = _binding ?: return
        when (result) {
            StartupConnectionProbe.Result.Success -> {
                lastProbeFailed = false
                currentBinding.startupStatusText.setText(R.string.startup_probe_connected)
                mainViewModel.markServerVerified(server.id)
            }
            is StartupConnectionProbe.Result.HttpError -> {
                Timber.w("Startup probe failed for %s with HTTP %d", server.hostname, result.code)
                showFailure(currentBinding, getString(R.string.startup_probe_error_http, result.code))
            }
            is StartupConnectionProbe.Result.Failure -> {
                Timber.w(result.error, "Startup probe failed for %s", server.hostname)
                showFailure(currentBinding, formatProbeError(result.error))
            }
        }
    }

    private fun showFailure(currentBinding: FragmentStartupProbeBinding, detail: String) {
        lastProbeFailed = true
        currentBinding.startupProgress.isVisible = false
        currentBinding.startupErrorCard.isVisible = true
        currentBinding.startupActionsContainer.isVisible = true
        currentBinding.startupStatusText.setTextAppearance(MaterialR.style.TextAppearance_Material3_HeadlineSmall)
        currentBinding.startupStatusText.setTextColor(
            MaterialColors.getColor(currentBinding.startupStatusText, MaterialR.attr.colorOnSurface),
        )
        currentBinding.startupStatusText.setText(R.string.startup_probe_failed)
        currentBinding.startupServerText.text = server.hostname
        currentBinding.startupDetailText.text = detail

        val proxyOverrideSupported = WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE)
        val socks5Enabled = appPreferences.socks5ProxyEnabled
        val canToggleSocks5 = proxyOverrideSupported && (socks5Enabled || socks5Proxy.savedConfig != null)
        currentBinding.startupToggleSocks5Button.isVisible = canToggleSocks5
        if (canToggleSocks5) {
            currentBinding.startupToggleSocks5Button.setText(
                if (socks5Enabled) {
                    R.string.startup_probe_disable_socks5_retry
                } else {
                    R.string.startup_probe_enable_socks5_retry
                },
            )
        }
    }

    private fun formatProbeError(error: Throwable): String = when (error) {
        is SocketTimeoutException -> getString(R.string.startup_probe_error_timeout)
        is InterruptedIOException -> {
            if (error.message?.contains("timeout", ignoreCase = true) == true) {
                getString(R.string.startup_probe_error_timeout)
            } else {
                getString(R.string.startup_probe_error_network, error.message ?: error.javaClass.simpleName)
            }
        }
        is UnknownHostException -> getString(R.string.startup_probe_error_dns)
        is ConnectException -> getString(R.string.startup_probe_error_refused)
        is SSLException -> getString(R.string.startup_probe_error_ssl)
        is IllegalArgumentException -> getString(R.string.startup_probe_error_invalid_url)
        else -> getString(R.string.startup_probe_error_network, error.message ?: error.javaClass.simpleName)
    }
}
