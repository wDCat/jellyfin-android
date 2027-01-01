package org.jellyfin.mobile.webapp.nativeui

import android.animation.ValueAnimator
import android.app.Activity
import android.net.Uri
import android.view.SurfaceView
import android.webkit.WebView
import android.widget.FrameLayout
import androidx.webkit.JavaScriptReplyProxy
import androidx.webkit.WebMessageCompat
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import org.json.JSONException
import org.json.JSONObject
import timber.log.Timber

/** One document owns the controls. Only its main frame can send UI requests or receive selections. */
internal class NativeMaterialUi private constructor(
    private val activity: Activity,
    private val web: WebView,
    overlay: FrameLayout,
    private var enabled: Boolean,
    videoSurface: () -> SurfaceView?,
) {
    private var page: JavaScriptReplyProxy? = null
    private var released = false
    private val playbackCover = PlaybackCover(activity.window, web, overlay, videoSurface)
    val playbackAnimationEnd get() = playbackCover.animationEnd
    private val motion = PageMotion(activity.window, web, overlay, ::reply)
    private val controls = MaterialControls(activity, web, overlay, ::reply)
    private val detail = web.parent as DetailSheetLayout
    private val music = MusicSheet(activity.window, web, detail, ::reply)
    private val resize = android.view.View.OnLayoutChangeListener { _, l, t, r, b, ol, ot, or, ob ->
        if (l != ol || t != ot || r != or || b != ob) {
            motion.reset()
            controls.hideMiniPlayer()
            music.reset()
            controls.reposition()
        }
    }

    private fun reply(event: String, id: Int, index: Int) {
        val data = JSONObject().put("event", event).put("id", id).put("index", index)
        page?.postMessage(data.toString())
    }

    private fun receive(raw: String, sender: JavaScriptReplyProxy) {
        if (released || raw.length > 32768 || activity.isFinishing || activity.isDestroyed) return
        val data = runCatching { JSONObject(raw) }.getOrNull() ?: return
        val id = data.optInt("id")
        val type = data.optString("type")
        if (type == "hello") {
            reset()
            page = sender
            reply("enabled", 0, if (enabled) 1 else 0)
            return
        }
        if (page !== sender || !enabled) return
        try {
            when (type) {
                "mini" -> controls.miniPlayer(data)
                "mini.hide" -> controls.hideMiniPlayer()
                "music.open" -> {
                    controls.hideMiniPlayer()
                    controls.hideNavigation()
                    music.open(id, data)
                }
                "music.bounds" -> music.update(id, data)
                "music.show" -> music.show(id)
                "music.close" -> music.close(id)
                "music.release" -> music.release(id)
                "detailCapture" -> detail.capture(activity.window, id, data)
                "detail" -> {
                    if (data.optString("kind") !in setOf("Movie", "Episode", "MusicAlbum")) return
                    controls.hideNavigation()
                    motion.cancel()
                    detail.prepare(
                        activity.window, id, data.getInt("surface"), data.getInt("muted"),
                        data.optInt("resumeId"), data.optBoolean("expanded"), playbackCover.sheetFrame,
                        data.optString("sheetKey"),
                    ) { state ->
                        reply("detail.$state", id, 0)
                    }
                }
                "detailCommand" -> detail.command(id, data.getString("action"), data.optBoolean("value"))
                "playbackOrigin" -> playbackCover.capture(id, data)
                "playbackCover" -> playbackCover.prepare(id, data) { cached ->
                    if (page === sender && enabled) {
                        if (cached == null) reply("playbackMiss", id, 0)
                        else reply("playbackCovered", id, if (cached) 1 else 0)
                    }
                }
                "playbackRelease" -> playbackCover.finish(id) {
                    if (page === sender && enabled) reply("playbackFinished", id, 0)
                }
                "navigation" -> controls.navigation(data)
                "hide" -> controls.hideNavigation()
                "sheet" -> controls.sheet(data)
                "dismiss" -> controls.dismiss(id)
                "prepareSeries" -> if (ValueAnimator.areAnimatorsEnabled() && web.isShown) motion.prepareSeries(data)
                "start" -> if (ValueAnimator.areAnimatorsEnabled() && web.isShown) {
                    detail.cancelPreview()
                    data.optJSONObject("titlePreview")?.let { detail.rememberBackdrop(it.optString("sheetKey")) }
                    motion.start(data)
                } else {
                    reply("skip", id, 0)
                }
                "forgetSeriesFrame" -> motion.forgetSeriesFrame()
                "commit" -> motion.commit(data)
                "cancel" -> motion.cancel(id)
                "clear" -> clear()
            }
        } catch (failure: JSONException) {
            Timber.w(failure, "Invalid Material UI payload")
            clear()
            reply("fallback", id, 0)
        } catch (failure: RuntimeException) {
            Timber.w(failure, "Native Material UI request failed")
            clear()
            reply("fallback", id, 0)
        }
    }

    fun setEnabled(value: Boolean) {
        if (enabled == value) return
        enabled = value
        if (!value) clear()
        reply("enabled", 0, if (enabled) 1 else 0)
    }

    private fun clear() {
        playbackCover.clear()
        music.reset()
        detail.clear()
        controls.clear()
        motion.reset()
    }

    fun reset() {
        page = null
        clear()
    }

    fun release() {
        released = true
        reset()
        detail.music = null
        web.removeOnLayoutChangeListener(resize)
        WebViewCompat.removeWebMessageListener(web, BRIDGE)
    }

    companion object {
        private const val BRIDGE = "JellyfinMaterialUi"

        fun install(
            activity: Activity,
            web: WebView,
            overlay: FrameLayout,
            server: String,
            enabled: Boolean,
            videoSurface: () -> SurfaceView?,
        ): NativeMaterialUi? {
            if (!WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)) return null
            val uri = Uri.parse(server)
            if (uri.scheme !in setOf("http", "https") || uri.host.isNullOrBlank() || uri.userInfo != null) return null
            val origin = "${uri.scheme}://${uri.encodedAuthority}"
            if ('*' in origin) return null
            val ui = NativeMaterialUi(activity, web, overlay, enabled, videoSurface)
            try {
                WebViewCompat.addWebMessageListener(web, BRIDGE, setOf(origin)) { _, message, _, mainFrame, sender ->
                    if (mainFrame && message.type == WebMessageCompat.TYPE_STRING) {
                        message.data?.let { ui.receive(it, sender) }
                    }
                }
            } catch (failure: IllegalArgumentException) {
                Timber.w(failure, "Unsupported Material UI origin")
                return null
            }
            ui.detail.music = ui.music
            web.addOnLayoutChangeListener(ui.resize)
            return ui
        }
    }
}
