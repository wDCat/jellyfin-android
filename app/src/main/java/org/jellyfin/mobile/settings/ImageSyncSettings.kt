package org.jellyfin.mobile.settings

import android.net.ConnectivityManager
import android.text.format.DateUtils
import android.text.format.Formatter
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.await
import androidx.work.workDataOf
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.jellyfin.mobile.R
import org.jellyfin.mobile.data.entity.ServerUser
import org.jellyfin.mobile.imagesync.ImageStores
import org.jellyfin.mobile.imagesync.ImageSyncWorker
import org.jellyfin.mobile.imagesync.SYNC_DONE
import org.jellyfin.mobile.imagesync.SYNC_TOTAL
import org.jellyfin.mobile.imagesync.SyncMode
import org.jellyfin.mobile.imagesync.SyncStats
import org.jellyfin.mobile.imagesync.hex
import org.jellyfin.mobile.imagesync.uniqueName
import org.jellyfin.mobile.webapp.WebViewFragment

internal class ImageSyncSettings(
    private val fragment: Fragment,
    private val list: SettingsList,
    private val stores: ImageStores,
    private val withNotificationPermission: (() -> Unit) -> Unit,
) {
    private val context = list.container.context
    private val owner = fragment.viewLifecycleOwner
    private val scope = owner.lifecycleScope
    private val manager = WorkManager.getInstance(context)
    private val network = requireNotNull(context.getSystemService(ConnectivityManager::class.java))
    private var stats: SyncStats? = null
    private var active = false
    private var busy = false
    private var message: String? = null
    private var completed = 0
    private var total = 0
    private lateinit var account: ServerUser
    private val ready get() = stats != null && !active && !busy
    private val initial get() = stats?.last == 0L

    fun bind() = with(list) {
        section(R.string.art_title)
        progressStatus(R.string.art_status, ::summary, { active }, { completed }, { total })
        action(R.string.art_start, visible = { initial && stats?.pending == null }, enabled = { ready }) {
            confirm(SyncMode.FULL)
        }
        action(R.string.art_delta, visible = { !initial && stats?.pending == null }, enabled = { ready }) {
            confirm(SyncMode.DELTA)
        }
        action(R.string.art_resume, visible = { !active && stats?.pending != null }, enabled = { ready }) {
            stats?.pending?.let { confirm(SyncMode.valueOf(it), true) }
        }
        action(R.string.art_pause, visible = { active }, enabled = { !busy }) {
            change { manager.cancelUniqueWork(account.uniqueName).await() }
        }
        action(R.string.art_cancel, visible = { active || stats?.pending != null }, enabled = { !busy }) {
            change {
                manager.cancelUniqueWork(account.uniqueName).await()
                val store = stores.store(account)
                store.exclusive.withLock { store.discardPlan() }
            }
        }
        action(
            R.string.art_repair, summary = { context.getString(R.string.art_repair_hint) },
            visible = { !initial && stats?.pending == null }, enabled = { ready },
        ) { confirm(SyncMode.REPAIR) }
        action(R.string.art_clear, enabled = { ready }) {
            showDialog(
                newDialog(R.string.art_clear)
                    .setMessage(R.string.art_clear_confirm)
                    .setNegativeButton(android.R.string.cancel, null)
                    .setPositiveButton(android.R.string.ok) { _, _ ->
                        change {
                            val store = stores.store(account)
                            store.exclusive.withLock { store.clear() }
                        }
                    },
            )
        }

        change {
            val selected = stores.account()
            if (selected == null) {
                message = context.getString(R.string.art_account)
                return@change
            }
            account = selected
            withContext(Dispatchers.Main) {
                manager.getWorkInfosForUniqueWorkLiveData(account.uniqueName).observe(owner) { jobs ->
                    val job = jobs.firstOrNull { !it.state.isFinished } ?: jobs.firstOrNull()
                    active = job != null && !job.state.isFinished
                    completed = job?.progress?.getInt(SYNC_DONE, 0) ?: 0
                    total = job?.progress?.getInt(SYNC_TOTAL, 0) ?: 0
                    message = when {
                        active -> job?.progress?.getString("message") ?: context.getString(R.string.art_scanning)
                        job?.state == WorkInfo.State.CANCELLED -> null
                        else -> job?.outputData?.getString("message")
                    }
                    refresh()
                    if (!active && !busy) change(keepMessage = true) {}
                }
            }
        }
        Unit
    }

    private fun summary(): String = buildList {
        message?.let { add(it) }
        stats?.let { state ->
            if (state.pending != null && !active) add(context.getString(R.string.art_paused))
            if (state.last > 0) {
                val date = DateUtils.formatDateTime(context, state.last, DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_SHOW_TIME)
                add(context.getString(R.string.art_last, date))
            } else if (!active && state.pending == null) {
                add(context.getString(R.string.art_hint))
            }
            add(context.getString(R.string.art_usage, state.count, Formatter.formatShortFileSize(context, state.bytes)))
        }
    }.joinToString("\n")

    private fun change(keepMessage: Boolean = false, block: suspend () -> Unit) {
        if (busy) return
        busy = true
        if (!keepMessage) message = null
        list.refresh()
        scope.launch {
            try {
                stats = withContext(Dispatchers.IO) {
                    block()
                    if (::account.isInitialized) stores.store(account).stats() else null
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                message = context.getString(R.string.art_failed)
            } finally {
                busy = false
                list.refresh()
            }
        }
    }

    private fun confirm(mode: SyncMode, resume: Boolean = false) {
        if (network.activeNetwork == null) {
            message = context.getString(R.string.art_offline)
            list.refresh()
        } else if (network.isActiveNetworkMetered) {
            list.showDialog(
                list.newDialog(R.string.art_title)
                    .setMessage(R.string.art_metered)
                    .setNegativeButton(android.R.string.cancel, null)
                    .setPositiveButton(android.R.string.ok) { _, _ -> start(mode, resume, true) },
            )
        } else start(mode, resume, false)
    }

    private fun start(mode: SyncMode, resume: Boolean, metered: Boolean) {
        val web = fragment.parentFragmentManager.fragments.filterIsInstance<WebViewFragment>()
            .firstOrNull { it.isAdded && it.server.id == account.server.id }
        if (web == null) {
            message = context.getString(R.string.art_account)
            list.refresh()
            return
        }
        web.artworkProfile(account.hex) { profile ->
            if (owner.lifecycle.currentState == androidx.lifecycle.Lifecycle.State.DESTROYED) return@artworkProfile
            if (profile == null) {
                message = context.getString(R.string.art_account)
                list.refresh()
                return@artworkProfile
            }
            val request = OneTimeWorkRequestBuilder<ImageSyncWorker>()
                .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
                .setInputData(
                    workDataOf(
                        "account" to account.uniqueName, "mode" to mode.name, "resume" to resume,
                        "profile" to profile, "metered" to metered,
                    ),
                ).build()
            withNotificationPermission {
                change { manager.enqueueUniqueWork(account.uniqueName, ExistingWorkPolicy.KEEP, request).await() }
            }
        }
    }
}
