package org.jellyfin.mobile.imagesync

import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit

internal fun OkHttpClient.registerArtworkProfile(server: String, authorization: String, artwork: JSONObject) {
    val profile = JSONObject()
        .put("width", artwork.getInt("width").coerceIn(1, 8192))
        .put("height", artwork.getInt("height").coerceIn(1, 8192))
        .put("dpr", artwork.getDouble("dpr").coerceIn(0.5, 8.0))
        .put("resize", artwork.optBoolean("resize"))
        .put("scale", artwork.getInt("scale").coerceIn(10, 100))
    val request = Request.Builder().url(server.trimEnd('/') + "/Utilities/ImageSync/Profile")
        .header("Authorization", authorization)
        .post(profile.toString().toRequestBody("application/json".toMediaType()))
        .build()

    newBuilder().followRedirects(false).followSslRedirects(false).callTimeout(5, TimeUnit.SECONDS).build()
        .newCall(request).enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) = Unit
            override fun onResponse(call: Call, response: Response) = response.close()
        })
}
