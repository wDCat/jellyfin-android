package org.jellyfin.mobile.settings

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.InputMethodManager
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.core.view.updatePadding
import androidx.core.widget.NestedScrollView
import androidx.core.widget.doAfterTextChanged
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import androidx.webkit.WebViewFeature
import com.google.android.material.color.MaterialColors
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.jellyfin.mobile.MainActivity
import org.jellyfin.mobile.R
import org.jellyfin.mobile.app.AppPreferences
import org.jellyfin.mobile.databinding.FragmentSocks5ProxySettingsBinding
import org.jellyfin.mobile.network.AppLocalProxy
import org.jellyfin.mobile.network.CustomHosts
import org.jellyfin.mobile.network.Socks5Connector
import org.jellyfin.mobile.network.Socks5IpRuleParser
import org.jellyfin.mobile.network.Socks5ProxyConfig
import org.jellyfin.mobile.network.Socks5ProxyParser
import org.koin.android.ext.android.inject
import kotlin.math.roundToInt
import androidx.appcompat.R as AppCompatR
import com.google.android.material.R as MaterialR

class Socks5ProxySettingsFragment : Fragment() {
    private val appPreferences: AppPreferences by inject()
    private val customHosts: CustomHosts by inject()
    private val localProxy: AppLocalProxy by inject()

    private var binding: FragmentSocks5ProxySettingsBinding? = null
    private var syncingFields = false
    private var hadSavedConfig = false
    private var initialSocks5Enabled = false
    private var proxyOverrideSupported = false
    private var testJob: Job? = null
    private var restartDialog: AlertDialog? = null

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        val localInflater = inflater.cloneInContext(requireContext().withSettingsTheme(arguments?.getString(WEB_SETTINGS_COLORS_ARG)))
        return FragmentSocks5ProxySettingsBinding.inflate(localInflater, container, false).also {
            binding = it
        }.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        val views = checkNotNull(binding)
        proxyOverrideSupported = WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE)
        hadSavedConfig = appPreferences.hasSocks5ProxyConfig
        initialSocks5Enabled = appPreferences.socks5ProxyEnabled

        setupInsetsAndChrome(views)
        setupInitialValues(views)
        setupListeners(views)
    }

    override fun onDestroyView() {
        testJob?.cancel()
        testJob = null
        restartDialog?.dismiss()
        restartDialog = null
        binding = null
        super.onDestroyView()
    }

    private fun setupInsetsAndChrome(views: FragmentSocks5ProxySettingsBinding) {
        ViewCompat.setOnApplyWindowInsetsListener(views.root) { _, windowInsets ->
            val insets = windowInsets.getInsets(
                WindowInsetsCompat.Type.systemBars() or
                    WindowInsetsCompat.Type.displayCutout() or
                    WindowInsetsCompat.Type.ime(),
            )
            views.root.updatePadding(left = insets.left, right = insets.right, bottom = insets.bottom)
            views.appBar.updatePadding(top = insets.top)
            windowInsets
        }
        views.toolbar.setNavigationOnClickListener {
            hideKeyboard(views.root)
            requireActivity().onBackPressedDispatcher.onBackPressed()
        }
        views.scrollView.setOnScrollChangeListener(NestedScrollView.OnScrollChangeListener { _, _, y, _, oldY ->
            if ((y > 0) != (oldY > 0)) {
                val color = if (y > 0) MaterialR.attr.colorSurfaceContainer else MaterialR.attr.colorSurface
                views.appBar.setBackgroundColor(MaterialColors.getColor(views.appBar, color))
            }
        })

        val cardColor = MaterialColors.getColor(views.root, MaterialR.attr.colorSurfaceContainer)
        val cornerRadius = (CARD_CORNER_DP * resources.displayMetrics.density).roundToInt().toFloat()
        listOf(
            views.enableCard,
            views.autoRouteCard,
            views.autoDataSaverCard,
            views.autoPreferStrmCard,
            views.importCard,
            views.serverCard,
            views.rulesCard,
        ).forEach { card ->
            card.background = GradientDrawable().apply {
                this.cornerRadius = cornerRadius
                setColor(cardColor)
            }
            card.clipToOutline = true
        }
    }

    private fun setupInitialValues(views: FragmentSocks5ProxySettingsBinding) {
        val autoEnable = arguments?.getBoolean(AUTO_ENABLE_ARG) == true
        views.enableSwitch.isChecked = proxyOverrideSupported && (appPreferences.socks5ProxyEnabled || autoEnable)
        views.enableSwitch.isEnabled = proxyOverrideSupported
        views.enableCard.isEnabled = proxyOverrideSupported
        views.enableTitle.isEnabled = proxyOverrideSupported
        views.enableSummary.isEnabled = proxyOverrideSupported
        views.enableSummary.setText(
            if (proxyOverrideSupported) R.string.socks5_proxy_enable_summary else R.string.socks5_proxy_webview_unsupported,
        )
        views.autoRouteSwitch.isChecked = appPreferences.socks5ProxyAutoRoute
        updateAutoRouteAvailability(views)
        views.autoDataSaverSwitch.isChecked = appPreferences.socks5ProxyAutoDataSaver
        views.autoDataSaverSwitch.isEnabled = proxyOverrideSupported
        views.autoDataSaverCard.isEnabled = proxyOverrideSupported
        views.autoDataSaverTitle.isEnabled = proxyOverrideSupported
        views.autoDataSaverSummary.isEnabled = proxyOverrideSupported
        views.autoDataSaverSummary.setText(
            if (proxyOverrideSupported) R.string.socks5_proxy_auto_data_saver_summary else R.string.socks5_proxy_webview_unsupported,
        )
        views.autoPreferStrmSwitch.isChecked = appPreferences.socks5ProxyAutoPreferStrm
        views.autoPreferStrmSwitch.isEnabled = proxyOverrideSupported
        views.autoPreferStrmCard.isEnabled = proxyOverrideSupported
        views.autoPreferStrmTitle.isEnabled = proxyOverrideSupported
        views.autoPreferStrmSummary.isEnabled = proxyOverrideSupported
        views.autoPreferStrmSummary.setText(
            if (proxyOverrideSupported) R.string.socks5_proxy_auto_prefer_strm_summary else R.string.socks5_proxy_webview_unsupported,
        )

        syncingFields = true
        views.hostInput.setText(appPreferences.socks5ProxyHost)
        if (appPreferences.socks5ProxyPort > 0) {
            views.portInput.setText(appPreferences.socks5ProxyPort.toString())
        }
        views.usernameInput.setText(appPreferences.socks5ProxyUsername)
        views.passwordInput.setText(appPreferences.socks5ProxyPassword)
        views.rulesInput.setText(appPreferences.socks5ProxyIpRules)
        syncingFields = false
    }

    private fun updateAutoRouteAvailability(views: FragmentSocks5ProxySettingsBinding) {
        val enabled = proxyOverrideSupported && views.enableSwitch.isChecked
        views.autoRouteCard.isEnabled = enabled
        views.autoRouteSwitch.isEnabled = enabled
        views.autoRouteTitle.isEnabled = enabled
        views.autoRouteSummary.isEnabled = enabled
    }

    private fun setupListeners(views: FragmentSocks5ProxySettingsBinding) {
        views.enableCard.setOnClickListener {
            if (proxyOverrideSupported) {
                views.enableSwitch.isChecked = !views.enableSwitch.isChecked
            }
        }
        views.enableSwitch.setOnCheckedChangeListener { _, _ -> updateAutoRouteAvailability(views) }
        views.autoRouteCard.setOnClickListener {
            views.autoRouteSwitch.isChecked = !views.autoRouteSwitch.isChecked
        }
        views.autoDataSaverCard.setOnClickListener {
            if (proxyOverrideSupported) {
                views.autoDataSaverSwitch.isChecked = !views.autoDataSaverSwitch.isChecked
            }
        }
        views.autoPreferStrmCard.setOnClickListener {
            if (proxyOverrideSupported) {
                views.autoPreferStrmSwitch.isChecked = !views.autoPreferStrmSwitch.isChecked
            }
        }
        views.linkInput.doAfterTextChanged { editable ->
            if (syncingFields) return@doAfterTextChanged
            handleLinkInput(views, editable?.toString().orEmpty())
        }
        views.hostInput.doAfterTextChanged { editable ->
            if (syncingFields) return@doAfterTextChanged
            views.hostLayout.error = null
            val text = editable?.toString().orEmpty()
            if ("://" in text || "@" in text) {
                val parsed = try {
                    Socks5ProxyParser.parse(text)
                } catch (_: IllegalArgumentException) {
                    null
                }
                if (parsed != null) {
                    applyConfigToFields(views, parsed, fromLink = true)
                    views.linkLayout.error = null
                    views.linkLayout.helperText = getString(R.string.socks5_proxy_link_parsed)
                }
            }
        }
        views.portInput.doAfterTextChanged { views.portLayout.error = null }
        views.usernameInput.doAfterTextChanged {
            views.usernameLayout.error = null
            views.passwordLayout.error = null
        }
        views.passwordInput.doAfterTextChanged {
            views.usernameLayout.error = null
            views.passwordLayout.error = null
        }
        views.rulesInput.doAfterTextChanged { views.rulesLayout.error = null }

        views.pasteButton.setOnClickListener { pasteFromClipboard(views) }
        views.copyButton.setOnClickListener { copyToClipboard(views) }
        views.testButton.setOnClickListener { testConnection(views) }
        views.clearButton.setOnClickListener { clearFields(views) }
        views.saveButton.setOnClickListener { saveAndClose(views) }
    }

    private fun handleLinkInput(views: FragmentSocks5ProxySettingsBinding, raw: String) {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) {
            views.linkLayout.error = null
            views.linkLayout.helperText = getString(R.string.socks5_proxy_link_helper)
            return
        }
        try {
            val parsed = Socks5ProxyParser.parse(trimmed)
            applyConfigToFields(views, parsed, fromLink = true)
            views.linkLayout.error = null
            views.linkLayout.helperText = getString(R.string.socks5_proxy_link_parsed)
        } catch (_: IllegalArgumentException) {
            views.linkLayout.error = getString(R.string.socks5_proxy_link_invalid)
        }
    }

    private fun applyConfigToFields(
        views: FragmentSocks5ProxySettingsBinding,
        config: Socks5ProxyConfig,
        fromLink: Boolean,
    ) {
        syncingFields = true
        views.hostInput.setText(config.host)
        views.portInput.setText(config.port.toString())
        views.usernameInput.setText(config.username.orEmpty())
        views.passwordInput.setText(config.password.orEmpty())
        views.hostLayout.error = null
        views.portLayout.error = null
        views.usernameLayout.error = null
        views.passwordLayout.error = null
        if (fromLink && !hadSavedConfig && proxyOverrideSupported) {
            views.enableSwitch.isChecked = true
        }
        syncingFields = false
    }

    private fun pasteFromClipboard(views: FragmentSocks5ProxySettingsBinding) {
        val clipboard = requireContext().getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val text = clipboard.primaryClip
            ?.takeIf { it.itemCount > 0 }
            ?.getItemAt(0)
            ?.coerceToText(requireContext())
            ?.toString()
            ?.trim()
            .orEmpty()
        if (text.isEmpty()) {
            views.linkLayout.error = getString(R.string.socks5_proxy_clipboard_empty)
            return
        }
        views.linkInput.setText(text)
        views.linkInput.setSelection(text.length)
    }

    private fun copyToClipboard(views: FragmentSocks5ProxySettingsBinding) {
        val config = validateFields(views) ?: return
        val clipboard = requireContext().getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("SOCKS5 Proxy", config.toUri(includeCredentials = true)))
        Toast.makeText(requireContext(), R.string.socks5_proxy_copied, Toast.LENGTH_SHORT).show()
    }

    private fun validateFields(views: FragmentSocks5ProxySettingsBinding): Socks5ProxyConfig? {
        val host = views.hostInput.text?.toString().orEmpty()
        val port = views.portInput.text?.toString().orEmpty()
        val username = views.usernameInput.text?.toString().orEmpty()
        val password = views.passwordInput.text?.toString().orEmpty()

        views.hostLayout.error = null
        views.portLayout.error = null
        views.usernameLayout.error = null
        views.passwordLayout.error = null

        return try {
            Socks5ProxyParser.parseFields(host, port, username, password)
        } catch (exception: IllegalArgumentException) {
            val message = exception.message.orEmpty()
            when {
                "Port" in message || "port" in message -> {
                    views.portLayout.error = getString(R.string.socks5_proxy_port_invalid)
                }
                "Username" in message -> {
                    views.usernameLayout.error = getString(R.string.socks5_proxy_auth_too_long)
                }
                "Password" in message -> {
                    views.passwordLayout.error = getString(R.string.socks5_proxy_auth_too_long)
                }
                else -> {
                    views.hostLayout.error = getString(R.string.socks5_proxy_host_invalid)
                }
            }
            null
        }
    }

    @Suppress("TooGenericExceptionCaught")
    private fun testConnection(views: FragmentSocks5ProxySettingsBinding) {
        val config = validateFields(views) ?: return
        testJob?.cancel()
        views.testButton.isEnabled = false
        showStatus(
            views,
            getString(R.string.socks5_proxy_testing),
            MaterialColors.getColor(views.statusText, MaterialR.attr.colorOnSurfaceVariant),
        )
        testJob = viewLifecycleOwner.lifecycleScope.launch {
            try {
                val elapsedMs = withContext(Dispatchers.IO) {
                    Socks5Connector.testHandshake(config, customHosts, localProxy.portOrNull() ?: -1)
                }
                val current = binding ?: return@launch
                showStatus(
                    current,
                    getString(R.string.socks5_proxy_test_success, elapsedMs),
                    MaterialColors.getColor(current.statusText, AppCompatR.attr.colorPrimary),
                )
            } catch (exception: CancellationException) {
                throw exception
            } catch (exception: Exception) {
                val current = binding ?: return@launch
                val reason = exception.message?.takeIf { it.isNotBlank() } ?: exception.javaClass.simpleName
                showStatus(
                    current,
                    getString(R.string.socks5_proxy_test_failed, reason),
                    MaterialColors.getColor(current.statusText, AppCompatR.attr.colorError),
                )
            } finally {
                binding?.testButton?.isEnabled = true
            }
        }
    }

    private fun showStatus(views: FragmentSocks5ProxySettingsBinding, text: String, color: Int) {
        views.statusText.text = text
        views.statusText.setTextColor(color)
        views.statusText.isVisible = true
    }

    private fun clearFields(views: FragmentSocks5ProxySettingsBinding) {
        syncingFields = true
        views.linkInput.setText("")
        views.hostInput.setText("")
        views.portInput.setText("")
        views.usernameInput.setText("")
        views.passwordInput.setText("")
        views.rulesInput.setText("")
        views.enableSwitch.isChecked = false
        views.autoRouteSwitch.isChecked = false
        views.linkLayout.error = null
        views.linkLayout.helperText = getString(R.string.socks5_proxy_link_helper)
        views.hostLayout.error = null
        views.portLayout.error = null
        views.usernameLayout.error = null
        views.passwordLayout.error = null
        views.rulesLayout.error = null
        views.statusText.isVisible = false
        syncingFields = false
    }

    private fun saveAndClose(views: FragmentSocks5ProxySettingsBinding) {
        val hostBlank = views.hostInput.text?.toString().isNullOrBlank()
        val portBlank = views.portInput.text?.toString().isNullOrBlank()
        val enabled = proxyOverrideSupported && views.enableSwitch.isChecked
        val autoRoute = views.autoRouteSwitch.isChecked
        val autoRouteChanged = autoRoute != appPreferences.socks5ProxyAutoRoute
        val autoDataSaver = views.autoDataSaverSwitch.isChecked
        val autoPreferStrm = views.autoPreferStrmSwitch.isChecked
        val rulesText = views.rulesInput.text?.toString().orEmpty()

        views.rulesLayout.error = null
        try {
            Socks5IpRuleParser.parse(rulesText)
        } catch (exception: IllegalArgumentException) {
            views.rulesLayout.error = getString(R.string.socks5_proxy_rules_invalid_line, exception.message)
            return
        }

        if (!enabled && hostBlank && portBlank) {
            appPreferences.saveSocks5Proxy(
                enabled = false,
                config = null,
                autoRoute = autoRoute,
                autoDataSaver = autoDataSaver,
                autoPreferStrm = autoPreferStrm,
                ipRules = rulesText,
            )
        } else {
            val config = validateFields(views) ?: return
            appPreferences.saveSocks5Proxy(
                enabled = enabled,
                config = config,
                autoRoute = autoRoute,
                autoDataSaver = autoDataSaver,
                autoPreferStrm = autoPreferStrm,
                ipRules = rulesText,
            )
        }
        hideKeyboard(views.root)
        val isNowEnabled = appPreferences.socks5ProxyEnabled
        if (isNowEnabled != initialSocks5Enabled || (isNowEnabled && autoRouteChanged)) {
            initialSocks5Enabled = isNowEnabled
            showRestartDialog(views.root)
        } else {
            requireActivity().onBackPressedDispatcher.onBackPressed()
        }
    }

    private fun showRestartDialog(anchor: View) {
        restartDialog?.dismiss()
        restartDialog = MaterialAlertDialogBuilder(anchor.context)
            .setTitle(R.string.socks5_proxy_restart_dialog_title)
            .setMessage(R.string.socks5_proxy_restart_dialog_message)
            .setPositiveButton(R.string.socks5_proxy_restart_now) { _, _ ->
                (activity as? MainActivity)?.restartApp()
            }
            .setNegativeButton(R.string.socks5_proxy_restart_later) { _, _ ->
                requireActivity().onBackPressedDispatcher.onBackPressed()
            }
            .setOnCancelListener {
                requireActivity().onBackPressedDispatcher.onBackPressed()
            }
            .setOnDismissListener { restartDialog = null }
            .show()
    }

    private fun hideKeyboard(view: View) {
        val imm = requireContext().getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
        imm.hideSoftInputFromWindow(view.windowToken, 0)
    }

    companion object {
        const val AUTO_ENABLE_ARG = "auto_enable"
        private const val CARD_CORNER_DP = 20
    }
}
