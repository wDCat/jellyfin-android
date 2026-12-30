package org.jellyfin.mobile.settings

import android.os.SystemClock
import android.view.LayoutInflater
import android.widget.Toast
import androidx.core.view.isVisible
import androidx.core.widget.doAfterTextChanged
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import com.google.android.material.materialswitch.MaterialSwitch
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.jellyfin.mobile.R
import org.jellyfin.mobile.databinding.ItemSettingsBinding
import org.jellyfin.mobile.databinding.WebdavMountEditorBinding
import org.jellyfin.mobile.network.webdav.WebDavClient
import org.jellyfin.mobile.network.webdav.WebDavMount
import org.jellyfin.mobile.network.webdav.WebDavMountStore
import org.jellyfin.mobile.network.webdav.webDavMessage
import org.koin.android.ext.android.inject
import java.util.UUID

internal class WebDavSettings(
    private val fragment: Fragment,
    private val settings: SettingsList,
    private val store: WebDavMountStore,
) {
    private val client: WebDavClient by fragment.inject()
    private val scope = fragment.viewLifecycleOwner.lifecycleScope
    private val context = settings.container.context
    private val inflater = LayoutInflater.from(context)
    private var testJob: Job? = null

    fun list(open: (String?) -> Unit) {
        settings.section(R.string.webdav_section)
        val rows = settings.rowContainer()
        settings.action(R.string.webdav_add, summary = { context.getText(R.string.webdav_help) }, opensPage = true) {
            open(null)
        }
        scope.launch {
            store.changes.collect { mounts ->
                rows.removeAllViews()
                rows.isVisible = mounts.isNotEmpty()
                mounts.values.forEach { mount ->
                    val item = ItemSettingsBinding.inflate(inflater, rows, true)
                    item.title.text = mount.name
                    item.summary.text = mount.alias
                    item.summary.isVisible = true
                    item.root.setOnClickListener { open(mount.id) }
                    item.root.addView(MaterialSwitch(context).apply {
                        contentDescription = context.getString(R.string.webdav_toggle, mount.name)
                        isChecked = mount.enabled
                        setOnClickListener {
                            isEnabled = false
                            val updated = mount.copy(enabled = isChecked)
                            scope.launch {
                                if (!persist { store.save(updated) }) {
                                    isChecked = mount.enabled
                                    isEnabled = true
                                }
                            }
                        }
                    })
                }
            }
        }
    }

    fun edit(id: String?) {
        val saved = store.mounts.find { it.id == id }
        val views = WebdavMountEditorBinding.inflate(inflater, settings.container, true)
        with(views) {
            enabledSwitch.isChecked = saved?.enabled ?: true
            nameInput.setText(saved?.name)
            addressInput.setText(saved?.root?.toString())
            aliasInput.setText(saved?.alias)
            usernameInput.setText(saved?.username)
            passwordInput.doAfterTextChanged { usernameLayout.error = null }
            if (saved != null && saved.encryptedPassword.isNotEmpty()) {
                passwordInput.isEnabled = false
                save.isEnabled = false
                test.isEnabled = false
                scope.launch {
                    val result = withContext(Dispatchers.IO) { runCatching { store.password(saved) } }
                    result.onSuccess { passwordInput.setText(it) }.onFailure {
                        passwordLayout.error = context.getString(R.string.webdav_password_error)
                    }
                    passwordInput.isEnabled = true
                    save.isEnabled = true
                    test.isEnabled = true
                }
            }
            listOf(nameLayout, addressLayout, aliasLayout, usernameLayout, passwordLayout).forEach { field ->
                field.editText?.doAfterTextChanged {
                    field.error = null
                    testJob?.cancel()
                    test.isEnabled = passwordInput.isEnabled
                    status.isVisible = false
                }
            }
            test.setOnClickListener {
                val mount = validate(id) ?: return@setOnClickListener
                testMount(mount)
            }
            save.setOnClickListener {
                val mount = validate(id) ?: return@setOnClickListener
                val password = passwordInput.text.toString()
                finish { store.save(mount, password) }
            }
            delete.isVisible = saved != null
            if (saved != null) delete.setOnClickListener {
                settings.showDialog(
                    settings.newDialog(R.string.webdav_delete)
                        .setMessage(context.getString(R.string.webdav_delete_confirm, saved.name))
                        .setNegativeButton(android.R.string.cancel, null)
                        .setPositiveButton(R.string.webdav_delete) { _, _ -> finish { store.delete(saved.id) } },
                )
            }
        }
    }

    private fun WebdavMountEditorBinding.validate(id: String?): WebDavMount? {
        val name = nameInput.text.toString().trim()
        val root = addressInput.text.toString().trim().toHttpUrlOrNull()
        val alias = WebDavMount.normalizeAlias(aliasInput.text.toString())
        val user = usernameInput.text.toString().trim()
        if (name.isEmpty()) nameLayout.error = context.getString(R.string.webdav_name_required)
        if (root == null || root.username.isNotEmpty() || root.password.isNotEmpty() || root.query != null || root.fragment != null) {
            addressLayout.error = context.getString(R.string.webdav_invalid_root)
        }
        if (alias == null) {
            aliasLayout.error = context.getString(R.string.webdav_invalid_alias)
        } else if (store.mounts.any { it.id != id && it.alias == alias }) {
            aliasLayout.error = context.getString(R.string.webdav_duplicate)
        }
        if (':' in user || user.isEmpty() && !passwordInput.text.isNullOrEmpty()) {
            usernameLayout.error = context.getString(R.string.webdav_invalid_user)
        }
        listOf(nameLayout, addressLayout, usernameLayout, passwordLayout, aliasLayout).firstOrNull { it.error != null }?.let {
            it.editText?.requestFocus()
            return null
        }
        if (root == null || alias == null) return null
        val directory = if (root.encodedPath.endsWith('/')) root else root.newBuilder().addPathSegment("").build()
        return WebDavMount(id ?: UUID.randomUUID().toString(), name, directory, alias, user, "", enabledSwitch.isChecked)
    }

    private fun WebdavMountEditorBinding.testMount(mount: WebDavMount) {
        test.isEnabled = false
        status.isVisible = true
        status.setText(R.string.webdav_testing)
        testJob = scope.launch {
            val start = SystemClock.elapsedRealtime()
            status.text = try {
                client.test(mount, passwordInput.text.toString())
                context.getString(R.string.webdav_success, SystemClock.elapsedRealtime() - start)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                error.webDavMessage(context, mount.name)
            }
            test.isEnabled = true
        }
    }

    private fun WebdavMountEditorBinding.finish(change: () -> Unit) {
        testJob?.cancel()
        save.isEnabled = false
        delete.isEnabled = false
        scope.launch {
            if (persist(change)) {
                fragment.parentFragmentManager.popBackStack()
            } else {
                save.isEnabled = true
                delete.isEnabled = true
                test.isEnabled = true
            }
        }
    }

    private suspend fun persist(change: () -> Unit): Boolean {
        val result = withContext(Dispatchers.IO) { runCatching(change) }
        if (result.isFailure) Toast.makeText(context, R.string.webdav_save_error, Toast.LENGTH_LONG).show()
        return result.isSuccess
    }
}
