package org.jellyfin.mobile

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import org.jellyfin.mobile.app.ApiClientController
import org.jellyfin.mobile.data.entity.ServerEntity
import org.jellyfin.mobile.data.entity.UserEntity
import org.jellyfin.mobile.network.Socks5Proxy
import org.jellyfin.mobile.network.StartupConnectionProbe
import org.jellyfin.mobile.webapp.StartupApiPrefetcher
import org.jellyfin.mobile.webapp.WebViewImageCache
import timber.log.Timber
import java.util.UUID

class MainViewModel(
    app: Application,
    private val apiClientController: ApiClientController,
    private val startupApiPrefetcher: StartupApiPrefetcher,
    private val webViewImageCache: WebViewImageCache,
    private val socks5Proxy: Socks5Proxy,
    private val startupConnectionProbe: StartupConnectionProbe,
) : AndroidViewModel(app) {
    private val _serverState: MutableStateFlow<ServerState> = MutableStateFlow(ServerState.Pending)
    val serverState: StateFlow<ServerState> get() = _serverState

    private val _verifiedServerId: MutableStateFlow<Long?> = MutableStateFlow(null)
    val verifiedServerId: StateFlow<Long?> get() = _verifiedServerId

    private val _probeFailedServerId: MutableStateFlow<Long?> = MutableStateFlow(null)
    val probeFailedServerId: StateFlow<Long?> get() = _probeFailedServerId

    private val _userState: MutableStateFlow<UserState> = MutableStateFlow(UserState.Pending)
    val userState: StateFlow<UserState> get() = _userState

    private var startupJob: Job? = null
    private var startupProbeJob: Job? = null
    private var startupRouteFailure: Pair<Long, StartupConnectionProbe.Result>? = null
    private var readyServerId: Long? = null

    init {
        viewModelScope.launch(Dispatchers.IO) {
            webViewImageCache.warmUp()
        }
        startupJob = viewModelScope.launch {
            val serverEntity = apiClientController.loadSavedServer()
            val userEntity = apiClientController.loadSavedUser()
            _userState.value = userEntity?.let { entity -> UserState.Available(entity) } ?: UserState.Unset
            if (serverEntity == null) {
                _serverState.value = ServerState.Unset
            } else {
                startSavedServer(serverEntity, userEntity)
            }
        }
    }

    private suspend fun startSavedServer(server: ServerEntity, user: UserEntity?) {
        val routeResult = if (socks5Proxy.automaticRouteEnabled) {
            _serverState.value = ServerState.SelectingRoute(server)
            startupConnectionProbe.selectAutomaticRoute(server.hostname)
        } else {
            null
        }
        when (routeResult) {
            null -> {
                startupApiPrefetcher.prefetch(server, user)
                startBackgroundProbe(server)
            }
            StartupConnectionProbe.Result.Success -> {
                _verifiedServerId.value = server.id
                startupApiPrefetcher.prefetch(server, user)
            }
            else -> {
                startupRouteFailure = server.id to routeResult
                _probeFailedServerId.value = server.id
            }
        }
        _serverState.value = ServerState.Available(server)
    }

    suspend fun awaitServerStartup(serverId: Long): Boolean {
        val state = serverState.first { it !is ServerState.Pending && it !is ServerState.SelectingRoute }
        return state.server?.id == serverId
    }

    fun takeStartupRouteFailure(serverId: Long): StartupConnectionProbe.Result? {
        val failure = startupRouteFailure?.takeIf { it.first == serverId } ?: return null
        startupRouteFailure = null
        return failure.second
    }

    fun restartStartupForRouteChange() {
        val server = _serverState.value.server ?: return
        val user = (_userState.value as? UserState.Available)?.user
        startupJob?.cancel()
        startupJob = null
        cancelStartupProbe()
        startupApiPrefetcher.clear()
        startupRouteFailure = null
        readyServerId = null
        _verifiedServerId.value = null
        _probeFailedServerId.value = null
        startupApiPrefetcher.prefetch(server, user)
        startBackgroundProbe(server)
        _serverState.value = ServerState.Available(server)
    }

    suspend fun switchServer(hostname: String) {
        startupJob?.cancel()
        startupJob = null
        cancelStartupProbe()
        startupApiPrefetcher.clear()
        readyServerId = null
        _probeFailedServerId.value = null
        apiClientController.setupServer(hostname)
        refreshServer()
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
        startupApiPrefetcher.schedulePostReadyClear(serverId)
        _verifiedServerId.value = serverId
        _probeFailedServerId.value = null
    }

    suspend fun setupUser(serverId: Long, userId: UUID, accessToken: String) {
        val currentUser = (_userState.value as? UserState.Available)?.user
        val userChanged = currentUser == null ||
            currentUser.serverId != serverId ||
            currentUser.userId != userId ||
            currentUser.accessToken != accessToken
        if (userChanged) {
            startupApiPrefetcher.clear()
        }
        apiClientController.setupUser(serverId, userId, accessToken)
        refreshUser()
    }

    private suspend fun refreshServer() {
        val serverEntity = apiClientController.loadSavedServer()
        _serverState.value = serverEntity?.let { entity -> ServerState.Available(entity) } ?: ServerState.Unset
    }

    private fun startBackgroundProbe(server: ServerEntity) {
        cancelStartupProbe()
        startupProbeJob = viewModelScope.launch {
            val success = startupApiPrefetcher.awaitStartupProbe(server.id)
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

    private suspend fun refreshUser() {
        val userEntity = apiClientController.loadSavedUser()
        _userState.value = userEntity?.let { entity -> UserState.Available(entity) } ?: UserState.Unset
    }

    /**
     * Temporarily unset the selected server to be able to connect to a different one
     */
    fun resetServer() {
        startupJob?.cancel()
        startupJob = null
        cancelStartupProbe()
        startupApiPrefetcher.clear()
        startupRouteFailure = null
        socks5Proxy.restoreSavedRoute()
        readyServerId = null
        _verifiedServerId.value = null
        _probeFailedServerId.value = null
        _serverState.value = ServerState.Unset
        _userState.value = UserState.Unset
    }

    override fun onCleared() {
        startupApiPrefetcher.clear()
        super.onCleared()
    }
}

sealed class ServerState {
    open val server: ServerEntity? = null

    object Pending : ServerState()
    object Unset : ServerState()
    class SelectingRoute(override val server: ServerEntity) : ServerState()
    class Available(override val server: ServerEntity) : ServerState()
}

sealed class UserState {
    open val user: UserEntity? = null

    object Pending : UserState()
    object Unset : UserState()
    class Available(override val user: UserEntity) : UserState()
}
