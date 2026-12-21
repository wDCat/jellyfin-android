package org.jellyfin.mobile.webapp.nativeui

import android.graphics.Bitmap
import android.graphics.Rect
import android.view.PixelCopy
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.Window
import android.view.WindowManager
import android.webkit.WebView
import android.widget.FrameLayout
import android.widget.ImageView
import kotlin.math.min
import kotlin.math.roundToInt

// Copy only the committed WebView area, never the underlying player surface.
internal fun WebView.copyWindowFrame(window: Window, done: (Bitmap?) -> Unit) {
    if (!isShown || width == 0 || height == 0 || !window.decorView.isAttachedToWindow) return done(null)
    val scale = min(1f, 1280f / maxOf(width, height))
    val bitmap = Bitmap.createBitmap(
        (width * scale).roundToInt().coerceAtLeast(1),
        (height * scale).roundToInt().coerceAtLeast(1),
        Bitmap.Config.ARGB_8888,
    )
    val p = IntArray(2)
    getLocationInWindow(p)
    val bounds = Rect(p[0], p[1], p[0] + width, p[1] + height)
    try {
        PixelCopy.request(window, bounds, bitmap, { status ->
            done(bitmap.takeIf { status == PixelCopy.SUCCESS })
        }, handler)
    } catch (_: IllegalArgumentException) {
        // The window can lose its surface while the activity is stopping.
        done(null)
    }
}

/** Keep the committed artwork sized to the Android window while WebView changes orientation. */
internal class PlaybackCover(
    private val window: Window,
    private val web: WebView,
    private val host: FrameLayout,
) {
    private var layer: ImageView? = null
    private var request: Any? = null
    private var token = 0
    private var previousRotation: Int? = null
    private val timeout = Runnable { clear() }

    fun prepare(id: Int, rotating: Boolean, ready: () -> Unit) {
        clear()
        if (!web.isShown || !web.isHardwareAccelerated) return ready()
        token = id
        val session = Any()
        request = session
        web.postDelayed(timeout, 3000)
        web.postVisualStateCallback(id.toLong(), object : WebView.VisualStateCallback() {
            override fun onComplete(requestId: Long) {
                if (request !== session || !web.isAttachedToWindow) return
                web.viewTreeObserver.registerFrameCommitCallback {
                    if (request !== session) return@registerFrameCommitCallback
                    if (!rotating) {
                        clear()
                        ready()
                        return@registerFrameCommitCallback
                    }
                    web.copyWindowFrame(window) { bitmap ->
                        if (request !== session) return@copyWindowFrame
                        if (bitmap != null) {
                            show(bitmap)
                        }
                        ready()
                    }
                }
                web.invalidate()
            }
        })
    }

    private fun show(bitmap: Bitmap) {
        // A spinning window exposes the system backdrop at its corners. Blend
        // the two orientations of the same artwork for this rotation only.
        val params = window.attributes
        previousRotation = params.rotationAnimation
        params.rotationAnimation = WindowManager.LayoutParams.ROTATION_ANIMATION_CROSSFADE
        window.attributes = params
        layer = ImageView(host.context).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            setImageBitmap(bitmap)
            host.addView(this, MATCH_PARENT, MATCH_PARENT)
        }
    }

    fun finish(id: Int) {
        if (token != id) return
        val image = layer ?: return clear()
        // The router removed its cover. Wait until the destination can be drawn.
        web.postVisualStateCallback(id.toLong(), object : WebView.VisualStateCallback() {
            override fun onComplete(requestId: Long) {
                if (layer !== image) return
                image.animate().alpha(0f).setDuration(150).withEndAction {
                    if (layer === image) clear()
                }.start()
            }
        })
    }

    fun clear() {
        web.removeCallbacks(timeout)
        request = null
        previousRotation?.let { original ->
            val params = window.attributes
            if (params.rotationAnimation == WindowManager.LayoutParams.ROTATION_ANIMATION_CROSSFADE) {
                params.rotationAnimation = original
                window.attributes = params
            }
        }
        previousRotation = null
        layer?.let {
            it.animate().cancel()
            host.removeView(it)
        }
        layer = null
    }
}
