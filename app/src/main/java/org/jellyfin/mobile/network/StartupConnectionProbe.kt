package org.jellyfin.mobile.network

import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.net.Proxy
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume

class StartupConnectionProbe(
    okHttpClient: OkHttpClient,
    private val socks5Proxy: Socks5Proxy,
) {
    private val configuredClient = okHttpClient.newBuilder()
        .connectTimeout(PROBE_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .readTimeout(PROBE_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .callTimeout(PROBE_CALL_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .build()

    // Keep the app's custom DNS while bypassing its SOCKS5 proxy selector.
    private val directClient = configuredClient.newBuilder()
        .proxy(Proxy.NO_PROXY)
        .build()

    suspend fun probeConfiguredRoute(hostname: String): Result = probe(configuredClient, hostname)

    suspend fun selectAutomaticRoute(hostname: String): Result? {
        val proxyConfig = socks5Proxy.prepareAutomaticRoute() ?: return null
        return coroutineScope {
            val viaProxy = async { probeConfiguredRoute(hostname) }
            val direct = probe(directClient, hostname)
            if (direct == Result.Success && socks5Proxy.preferDirectForStartup(proxyConfig)) {
                viaProxy.cancel()
                direct
            } else {
                viaProxy.await()
            }
        }
    }

    private suspend fun probe(client: OkHttpClient, hostname: String): Result {
        val request = try {
            Request.Builder()
                .url("${hostname.trimEnd('/')}$PROBE_PATH")
                .get()
                .header("Accept", "application/json")
                .header("Cache-Control", "no-cache")
                .build()
        } catch (exception: IllegalArgumentException) {
            return Result.Failure(exception)
        }

        return suspendCancellableCoroutine { continuation ->
            val call = client.newCall(request)
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (continuation.isActive) {
                        continuation.resume(Result.Failure(e))
                    }
                }

                override fun onResponse(call: Call, response: Response) {
                    val result = response.use { res ->
                        if (res.isSuccessful) {
                            Result.Success
                        } else {
                            Result.HttpError(res.code)
                        }
                    }
                    if (continuation.isActive) {
                        continuation.resume(result)
                    }
                }
            })
        }
    }

    sealed interface Result {
        data object Success : Result
        data class HttpError(val code: Int) : Result
        data class Failure(val error: Throwable) : Result
    }

    private companion object {
        const val PROBE_PATH = "/System/Info/Public"
        const val PROBE_TIMEOUT_SECONDS = 5L
        const val PROBE_CALL_TIMEOUT_SECONDS = 8L
    }
}
