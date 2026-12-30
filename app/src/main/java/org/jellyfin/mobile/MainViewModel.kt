package org.jellyfin.mobile

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.jellyfin.mobile.app.ApiClientController
import org.jellyfin.mobile.data.entity.ServerEntity
import org.jellyfin.mobile.data.entity.UserEntity
import timber.log.Timber
import java.io.IOException
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume

class MainViewModel(
    app: Application,
    private val apiClientController: ApiClientController,
    private val okHttpClient: OkHttpClient,
) : AndroidViewModel(app) {
    private val _serverState: MutableStateFlow<ServerState> = MutableStateFlow(ServerState.Pending)
    val serverState: StateFlow<ServerState> get() = _serverState

    private val _verifiedServerId: MutableStateFlow<Long?> = MutableStateFlow(null)
    val verifiedServerId: StateFlow<Long?> get() = _verifiedServerId

    private val _probeFailedServerId: MutableStateFlow<Long?> = MutableStateFlow(null)
    val probeFailedServerId: StateFlow<Long?> get() = _probeFailedServerId

    private val _userState: MutableStateFlow<UserState> = MutableStateFlow(UserState.Pending)
    val userState: StateFlow<UserState> get() = _userState

    private val probeClient: OkHttpClient by lazy {
        okHttpClient.newBuilder()
            .connectTimeout(PROBE_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .readTimeout(PROBE_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .callTimeout(PROBE_CALL_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .build()
    }

    private var startupProbeJob: Job? = null
    private var readyServerId: Long? = null

    init {
        viewModelScope.launch {
            refreshServer(startProbe = true)
            refreshUser()
        }
    }

    suspend fun switchServer(hostname: String) {
        cancelStartupProbe()
        readyServerId = null
        _probeFailedServerId.value = null
        apiClientController.setupServer(hostname)
        refreshServer(startProbe = false)
        _verifiedServerId.value = (_serverState.value as? ServerState.Available)?.server?.id
        refreshUser()
    }

    fun markServerVerified(serverId: Long) {
        cancelStartupProbe()
        _verifiedServerId.value = serverId
        _probeFailedServerId.value = null
    }

    fun markWebappReady(serverId: Long) {
        readyServerId = serverId
        cancelStartupProbe()
        _verifiedServerId.value = serverId
        _probeFailedServerId.value = null
    }

    suspend fun setupUser(serverId: Long, userId: UUID, accessToken: String) {
        apiClientController.setupUser(serverId, userId, accessToken)
        refreshUser()
    }

    private suspend fun refreshServer(startProbe: Boolean) {
        val serverEntity = apiClientController.loadSavedServer()
        _serverState.value = serverEntity?.let { entity -> ServerState.Available(entity) } ?: ServerState.Unset
        if (startProbe && serverEntity != null) {
            _probeFailedServerId.value = null
            startBackgroundProbe(serverEntity)
        }
    }

    private fun startBackgroundProbe(server: ServerEntity) {
        cancelStartupProbe()
        val probeUrl = "${server.hostname.trimEnd('/')}$PROBE_PATH"
        startupProbeJob = viewModelScope.launch {
            val success = executeProbe(probeUrl)
            if (success) {
                Timber.d("Background startup probe succeeded for %s", server.hostname)
                _verifiedServerId.value = server.id
                _probeFailedServerId.value = null
            } else if (readyServerId != server.id) {
                Timber.w("Background startup probe failed for %s", server.hostname)
                _probeFailedServerId.value = server.id
            } else {
                Timber.d("Ignoring failed startup probe for %s because webapp is already ready", server.hostname)
            }
        }
    }

    private fun cancelStartupProbe() {
        startupProbeJob?.cancel()
        startupProbeJob = null
    }

    private suspend fun executeProbe(url: String): Boolean {
        val request = try {
            Request.Builder()
                .url(url)
                .get()
                .header("Accept", "application/json")
                .header("Cache-Control", "no-cache")
                .build()
        } catch (exception: IllegalArgumentException) {
            Timber.w(exception, "Invalid startup probe URL: %s", url)
            return false
        }

        return suspendCancellableCoroutine { continuation ->
            val call = probeClient.newCall(request)
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (continuation.isActive) {
                        Timber.w(e, "Background startup probe network error for %s", url)
                        continuation.resume(false)
                    }
                }

                override fun onResponse(call: Call, response: Response) {
                    val isSuccessful = response.use { res ->
                        if (!res.isSuccessful) {
                            Timber.w("Background startup probe HTTP %d for %s", res.code, url)
                        }
                        res.isSuccessful
                    }
                    if (continuation.isActive) {
                        continuation.resume(isSuccessful)
                    }
                }
            })
        }
    }

    private suspend fun refreshUser() {
        val userEntity = apiClientController.loadSavedUser()
        _userState.value = userEntity?.let { entity -> UserState.Available(entity) } ?: UserState.Unset
    }

    /**
     * Temporarily unset the selected server to be able to connect to a different one
     */
    fun resetServer() {
        cancelStartupProbe()
        readyServerId = null
        _verifiedServerId.value = null
        _probeFailedServerId.value = null
        _serverState.value = ServerState.Unset
        _userState.value = UserState.Unset
    }

    private companion object {
        const val PROBE_PATH = "/System/Info/Public"
        const val PROBE_TIMEOUT_SECONDS = 5L
        const val PROBE_CALL_TIMEOUT_SECONDS = 8L
    }
}

sealed class ServerState {
    open val server: ServerEntity? = null

    object Pending : ServerState()
    object Unset : ServerState()
    class Available(override val server: ServerEntity) : ServerState()
}

sealed class UserState {
    open val user: UserEntity? = null

    object Pending : UserState()
    object Unset : UserState()
    class Available(override val user: UserEntity) : UserState()
}
