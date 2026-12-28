package org.jellyfin.mobile.player.videoproxy

import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

internal class OpenListResolver(client: OkHttpClient, private val userAgent: String) {
    private val http = client.newBuilder()
        .followRedirects(false)
        .readTimeout(30, TimeUnit.SECONDS)
        .callTimeout(35, TimeUnit.SECONDS)
        .build()

    // Allow a reverse proxy prefix before OpenList's download route.
    fun downloadUrl(src: String) = src.toHttpUrlOrNull()?.takeIf { "/d/" in it.encodedPath }

    class Failure(val status: Int) : IOException()

    // Some providers sign GET specifically. Leave the signed CDN request to ExoPlayer.
    suspend fun resolve(url: HttpUrl): String = suspendCancellableCoroutine { continuation ->
        val request = Request.Builder().url(url)
            .header("User-Agent", userAgent)
            .header("Range", "bytes=0-0")
            .build()
        val call = http.newCall(request)
        continuation.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) = continuation.resumeWithException(e)

            override fun onResponse(call: Call, response: Response) {
                val target = response.use {
                    when (it.code) {
                        301, 302, 303, 307, 308 -> it.header("Location")?.let(url::resolve)
                            ?.takeUnless { next -> next == url }
                        // OpenList may serve the file through its own proxy.
                        200, 206 -> url.takeUnless { response.header("Content-Type")?.startsWith("text/html", true) == true }
                        else -> null
                    }
                }
                if (target == null) continuation.resumeWithException(Failure(response.code))
                else continuation.resume(target.toString())
            }
        })
    }
}
