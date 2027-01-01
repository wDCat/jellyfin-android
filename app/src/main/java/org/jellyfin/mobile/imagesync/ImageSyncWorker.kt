package org.jellyfin.mobile.imagesync

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.ServiceInfo
import android.database.sqlite.SQLiteFullException
import android.net.ConnectivityManager
import android.net.Uri
import android.os.SystemClock
import android.text.format.DateUtils
import android.text.format.Formatter
import androidx.core.app.NotificationCompat
import androidx.work.CoroutineWorker
import androidx.work.ForegroundInfo
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.jellyfin.mobile.R
import org.jellyfin.mobile.app.ApiClientController
import org.jellyfin.mobile.data.entity.ServerUser
import org.jellyfin.sdk.api.client.util.AuthorizationHeaderBuilder
import org.json.JSONObject
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject
import timber.log.Timber
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

private const val API = "Utilities/ImageSync/"
private const val RESERVE = 64L * 1024 * 1024
private const val CHANNEL = "image-sync"
private const val DOWNLOAD_PARALLELISM = 12
private const val REPORT_INTERVAL_MS = 750L
private const val ETA_SAMPLE_MS = 3_000L
internal const val SYNC_DONE = "done"
internal const val SYNC_TOTAL = "total"
private class Stop(val messageId: Int) : Exception()

internal enum class SyncMode { FULL, DELTA, REPAIR }

class ImageSyncWorker(context: Context, params: WorkerParameters) :
    CoroutineWorker(context, params), KoinComponent {
    private val stores by inject<ImageStores>()
    private val controller by inject<ApiClientController>()
    private val baseClient by inject<OkHttpClient>()
    private val http by lazy {
        baseClient.newBuilder().dispatcher(okhttp3.Dispatcher()).followRedirects(false).followSslRedirects(false)
            .callTimeout(60, TimeUnit.SECONDS).build()
    }
    private val connectivity = requireNotNull(context.getSystemService(ConnectivityManager::class.java))
    private val notifications = requireNotNull(context.getSystemService(NotificationManager::class.java))
    private val meteredAllowed = inputData.getBoolean("metered", false)
    private val transferred = AtomicLong()
    private val failures = AtomicInteger()
    private lateinit var account: ServerUser
    private lateinit var store: ImageStore
    private lateinit var auth: String
    private val mode by lazy { SyncMode.valueOf(requireNotNull(inputData.getString("mode"))) }
    private val notificationId = id.hashCode() or Int.MIN_VALUE

    override suspend fun getForegroundInfo(): ForegroundInfo {
        val title = applicationContext.getString(R.string.art_title)
        notifications.createNotificationChannel(NotificationChannel(CHANNEL, title, NotificationManager.IMPORTANCE_LOW))
        val estimating = applicationContext.getString(R.string.art_estimating)
        return foregroundInfo("${label(R.string.art_scanning, 0, 0)}\n$estimating", 0, 0)
    }

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        try {
            setForeground(getForegroundInfo())
            account = stores.account()?.takeIf { it.uniqueName == inputData.getString("account") }
                ?: throw Stop(R.string.art_account)
            store = stores.store(account)
            store.exclusive.withLock {
                currentCoroutineContext().ensureActive()
                val api = controller.getApiClient(account.server.id, account.user.id)
                auth = AuthorizationHeaderBuilder.buildHeader(
                    clientName = api.clientInfo.name,
                    clientVersion = api.clientInfo.version,
                    deviceId = api.deviceInfo.id,
                    deviceName = api.deviceInfo.name,
                    accessToken = account.user.accessToken,
                )
                coroutineScope {
                    // Cancel blocked OkHttp reads as soon as WorkManager stops this run.
                    val watcher = launch(start = CoroutineStart.UNDISPATCHED) {
                        try {
                            awaitCancellation()
                        } finally {
                            http.dispatcher.cancelAll()
                        }
                    }
                    try {
                        sync()
                    } finally {
                        watcher.cancel()
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Stop) {
            if (e.messageId == R.string.art_repair_needed) store.exclusive.withLock { store.discardPlan() }
            failed(e.messageId)
        } catch (_: SQLiteFullException) {
            failed(R.string.art_space)
        } catch (e: Exception) {
            Timber.w("Image sync stopped (%s)", e.javaClass.simpleName)
            failed(if (::store.isInitialized && store.dir.usableSpace < RESERVE) R.string.art_space else R.string.art_failed)
        }
    }

    private suspend fun sync(): Result {
        report(R.string.art_scanning, 0, 0, true)
        val status = json("Status")
        if (status.optInt("Protocol") != 1) throw Stop(R.string.art_plugin)
        if (!status.getBoolean("Enabled")) throw Stop(R.string.art_disabled)
        val profile = JSONObject(inputData.getString("profile")!!)
        if (status.optBoolean("AcceptsProfiles")) http.registerArtworkProfile(account.server.hostname, auth, profile)
        store.removePartialFiles()
        val resume = (inputData.getBoolean("resume", false) || runAttemptCount > 0) &&
            store.meta("pending") == mode.name && store.meta("nextVersion")?.toLong() == status.getLong("Version")
        if (!resume || store.meta("nextVersion") == null) {
            store.begin(mode.name)
            inventory(ArtworkRequests(profile))
        }
        guard()
        val verify = mode == SyncMode.REPAIR
        report(R.string.art_cleaning, 0, 0, true)
        store.prune(mode != SyncMode.DELTA)
        val total = store.count(verify)
        report(R.string.art_downloading, 0, total, true)
        downloadQueue(verify, total)
        guard()
        if (failures.get() > 0) {
            // A deleted image or a changed tag can make an old queue impossible to finish.
            // Re-read the manifest on retry and keep the files already written.
            store.begin(mode.name)
            return failed(R.string.art_failed)
        }
        store.finish()
        return Result.success(workDataOf("message" to label(R.string.art_done, total, total)))
    }

    private suspend fun downloadQueue(verify: Boolean, total: Int) = coroutineScope {
        val jobs = Channel<Transfer>(capacity = DOWNLOAD_PARALLELISM)
        val done = AtomicInteger()
        repeat(DOWNLOAD_PARALLELISM) {
            launch {
                for (job in jobs) {
                    currentCoroutineContext().ensureActive()
                    if (!verify || !store.intact(job.key)) download(job)
                    report(R.string.art_downloading, done.incrementAndGet(), total)
                }
            }
        }

        try {
            var after = 0L
            while (true) {
                guard()
                val batch = store.next(after, verify)
                if (batch.isEmpty()) break
                for (job in batch) jobs.send(job)
                after = batch.last().row
            }
        } finally {
            jobs.close()
        }
    }

    private suspend fun inventory(requests: ArtworkRequests) {
        val path = if (mode == SyncMode.DELTA) {
            val since = store.meta("version") ?: throw Stop(R.string.art_repair_needed)
            val scope = store.meta("scope") ?: throw Stop(R.string.art_repair_needed)
            "Changes?since=$since&scope=${Uri.encode(scope)}"
        } else "Manifest"
        var page = ""
        var version = -1L
        var scope = ""
        var processed = 0
        do {
            guard()
            val suffix = if (page.isEmpty()) "" else (if ('?' in path) "&" else "?") + "page=" + Uri.encode(page)
            val data = json(path + suffix)
            if (version == -1L) {
                version = data.getLong("Version")
                scope = data.getString("Scope")
                require(version >= 0 && scope.isNotBlank())
            }
            require(data.getLong("Version") == version && data.getString("Scope") == scope)
            val items = data.getJSONArray("Items")
            store.stage(List(items.length()) { items.getJSONObject(it) }, requests)
            processed += items.length()
            val total = data.getInt("Total")
            report(R.string.art_scanning, processed, total)
            page = if (data.isNull("Page")) "" else data.getString("Page")
            if (page.isEmpty() && mode != SyncMode.DELTA && processed != total) throw Stop(R.string.art_failed)
        } while (page.isNotEmpty())
        store.seal(scope, version)
    }

    private suspend fun guard() {
        currentCoroutineContext().ensureActive()
        val current = stores.account()
        if (current?.uniqueName != account.uniqueName || current.user.accessToken != account.user.accessToken) {
            throw Stop(R.string.art_account)
        }
        network()
    }

    private fun network() {
        if (isStopped) throw CancellationException()
        if (connectivity.activeNetwork == null) throw Stop(R.string.art_offline)
        if (!meteredAllowed && connectivity.isActiveNetworkMetered) throw Stop(R.string.art_metered_pause)
        if (store.dir.usableSpace < RESERVE) throw Stop(R.string.art_space)
    }

    private fun request(path: String, accept: String): Response {
        network()
        val request = Request.Builder().url(account.server.hostname.trimEnd('/') + "/" + path)
            .header("Authorization", auth).header("Accept", accept).build()
        return http.newCall(request).execute()
    }

    private fun json(path: String) = request(API + path, "application/json").use {
        when (it.code) {
            401, 403 -> throw Stop(R.string.art_account)
            404 -> throw Stop(R.string.art_plugin)
            409 -> throw Stop(if ("page=" in path) R.string.art_failed else R.string.art_repair_needed)
            200 -> JSONObject(it.body!!.string())
            else -> throw IOException("Sync API error ${it.code}")
        }
    }

    private suspend fun download(job: Transfer) {
        repeat(3) { attempt ->
            if (attempt > 0) delay(500L * attempt)
            currentCoroutineContext().ensureActive()
            val tmp = File.createTempFile("art", ".part", store.dir)
            try {
                request(job.url, "image/avif,image/webp,image/apng,image/*,*/*;q=0.8").use { response ->
                    if (response.code == 401 || response.code == 403) throw Stop(R.string.art_account)
                    if (response.code == 404) {
                        failures.incrementAndGet()
                        return
                    }
                    val mime = response.header("Content-Type").orEmpty().substringBefore(';')
                    if (response.code != 200 || !mime.startsWith("image/")) throw IOException("Invalid artwork response")
                    val body = response.body ?: throw IOException("Empty response")
                    body.byteStream().use { input ->
                        tmp.outputStream().buffered().use { output ->
                            val buffer = ByteArray(32 * 1024)
                            var checked = 0
                            while (true) {
                                currentCoroutineContext().ensureActive()
                                val size = input.read(buffer)
                                if (size < 0) break
                                transferred.addAndGet(size.toLong())
                                output.write(buffer, 0, size)
                                checked += size
                                if (checked >= 256 * 1024) {
                                    network()
                                    checked = 0
                                }
                            }
                        }
                    }
                    if (body.contentLength() >= 0 && tmp.length() != body.contentLength()) throw IOException("Short read")
                    if (!isImage(tmp)) throw IOException("Invalid image")
                    currentCoroutineContext().ensureActive()
                    store.save(job.key, tmp, mime)
                }
                return
            } catch (_: IOException) {
                network()
                if (attempt == 2) failures.incrementAndGet()
            } finally {
                tmp.delete()
            }
        }
    }

    private fun failed(reason: Int) = Result.failure(workDataOf("message" to label(reason, 0, 0)))

    private fun label(stage: Int, done: Int, total: Int): String {
        val text = applicationContext.getString(stage)
        val progress = if (total > 0) " $done/$total" else ""
        val bytes = Formatter.formatShortFileSize(applicationContext, transferred.get())
        return applicationContext.getString(R.string.art_progress, text + progress, bytes, failures.get())
    }

    private val progressLock = Mutex()
    private var nextReport = 0L
    private var transferStartedAt = 0L
    private var lastReportedDone = 0

    private suspend fun report(stage: Int, done: Int, total: Int, force: Boolean = false) = progressLock.withLock {
        val now = SystemClock.elapsedRealtime()
        val transferring = stage == R.string.art_downloading
        if (force && transferring) transferStartedAt = now
        if (!force && (done <= lastReportedDone || (now < nextReport && done != total))) return@withLock
        lastReportedDone = done
        nextReport = now + REPORT_INTERVAL_MS
        val progressTotal = if (transferring) total else 0
        val elapsed = now - transferStartedAt
        val finishTime = if (done < progressTotal && done > 0 && elapsed >= ETA_SAMPLE_MS) {
            val finish = System.currentTimeMillis() + elapsed * (progressTotal - done) / done
            val dateFlags = if (DateUtils.isToday(finish)) 0 else DateUtils.FORMAT_SHOW_DATE
            DateUtils.formatDateTime(applicationContext, finish, dateFlags or DateUtils.FORMAT_SHOW_TIME)
        } else null
        val message = buildString {
            append(label(stage, done, total))
            if (finishTime != null) {
                append('\n').append(applicationContext.getString(R.string.art_eta, finishTime))
            } else if (progressTotal == 0 || done < progressTotal) {
                append('\n').append(applicationContext.getString(R.string.art_estimating))
            }
        }
        val progressDone = if (progressTotal > 0) done else 0
        setProgress(workDataOf("message" to message, SYNC_DONE to progressDone, SYNC_TOTAL to progressTotal))
        setForeground(foregroundInfo(message, progressDone, progressTotal, finishTime))
    }

    private fun foregroundInfo(message: String, done: Int, total: Int, finishTime: String? = null): ForegroundInfo {
        val title = applicationContext.getString(R.string.art_title)
        // Compact progress notifications can omit the body, so put the estimate in the title.
        val compactTitle = if (finishTime != null) {
            applicationContext.getString(R.string.art_notification_eta, finishTime, title)
        } else title
        val notification = NotificationCompat.Builder(applicationContext, CHANNEL)
            .setContentTitle(compactTitle)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setContentText(message.substringBefore('\n'))
            .setStyle(NotificationCompat.BigTextStyle().setBigContentTitle(title).bigText(message))
            .setProgress(total, done, total == 0)
            .build()
        return ForegroundInfo(notificationId, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
    }
}
