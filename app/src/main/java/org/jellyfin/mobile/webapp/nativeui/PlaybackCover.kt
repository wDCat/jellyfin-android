package org.jellyfin.mobile.webapp.nativeui

import android.graphics.Bitmap
import android.graphics.Rect
import android.os.SystemClock
import android.provider.Settings
import android.view.PixelCopy
import android.view.Surface
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.Window
import android.view.WindowInsets
import android.view.WindowManager
import android.webkit.WebView
import android.widget.FrameLayout
import android.widget.ImageView
import androidx.core.view.doOnPreDraw
import org.json.JSONObject
import kotlin.math.min
import kotlin.math.roundToInt

// Copy only the committed WebView area, never the underlying player surface.
internal fun View.copyWindowFrame(window: Window, maxSide: Int = 1280, done: (Bitmap?) -> Unit) {
    if (!isShown || width == 0 || height == 0 || !window.decorView.isAttachedToWindow) return done(null)
    val scale = min(1f, maxSide.toFloat() / maxOf(width, height))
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
    private val videoSurface: () -> SurfaceView?,
) {
    private var layer: View? = null
    private var capture: Any? = null
    private var origin: PlaybackOrigin? = null
    var animationEnd = 0L
        private set
    val sheetFrame: Bitmap?
        get() = (layer as? PlaybackReturnView)?.origin
            ?.takeIf { it.sheet && it.matches(web.width, web.height) }?.page
    private var request: Any? = null
    private var token = 0
    private var previousRotation: Int? = null
    private var rotationMode = WindowManager.LayoutParams.ROTATION_ANIMATION_CROSSFADE
    private var webSuppressed = false
    private val timeout = Runnable { clear() }

    fun capture(id: Int, data: JSONObject) {
        clear()
        val session = Any()
        capture = session
        val w = host.width
        val h = host.height
        // Use the fixed host, since a collapsed sheet translates the WebView.
        host.copyWindowFrame(window, 1800) { page ->
            if (capture !== session || page == null) return@copyWindowFrame
            origin = PlaybackOrigin.create(id, w, h, data, page)
        }
    }

    fun prepare(id: Int, data: JSONObject, ready: (Boolean?) -> Unit) {
        val rotating = data.optBoolean("rotating")
        val saved = origin?.takeIf {
            val fits = if (rotating) it.matches(host.height, host.width) else it.matches(host.width, host.height)
            it.id == data.optInt("origin") && fits
        }
        clear()
        if (saved == null && data.has("origin")) return ready(null)
        if (!web.isShown || !web.isHardwareAccelerated) return ready(false)
        token = id
        val session = Any()
        request = session
        web.postDelayed(timeout, 3000)
        if (saved == null) return awaitWebCover(id, rotating, session) { ready(false) }

        // A card snapshot may include play buttons. Animate the actual video
        // instead, keeping the decoder alive until its replacement is on screen.
        val surface = videoSurface()
        val bounds = if (rotating && surface != null) {
            val pos = IntArray(2)
            host.getLocationInWindow(pos)
            val x = pos[0]
            val y = pos[1]
            surface.getLocationInWindow(pos)
            Rect(0, 0, surface.width, surface.height).apply { offset(pos[0] - x, pos[1] - y) }
        } else null
        copyVideoFrame(surface) { frame ->
            if (request !== session || !web.isAttachedToWindow) return@copyVideoFrame
            val angle = if (rotating) returnAngle(saved) else 0f
            if (rotating) setRotationMode(angle != 0f)
            val view = PlaybackReturnView(host.context, saved, rotating, frame, bounds, angle)
            layer = view
            host.addView(view, MATCH_PARENT, MATCH_PARENT)
            if (angle != 0f && web.alpha == 1f) {
                webSuppressed = true
                web.alpha = 0f
                view.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
                    if (layer === view && host.width < host.height) restoreWeb()
                }
            }
            // Pause immediately, but keep codec shutdown out of the window resize or flight.
            animationEnd = SystemClock.uptimeMillis() + PlaybackReturnView.DURATION
            if (!rotating) {
                view.flyBack(host.rootWindowInsets?.getInsets(WindowInsets.Type.statusBars())?.top ?: 0)
            }
            view.doOnPreDraw {
                view.viewTreeObserver.registerFrameCommitCallback {
                    if (request === session) {
                        if (angle == 0f) ready(true)
                        else view.revealBeforeRotation {
                            if (request === session) {
                                animationEnd = SystemClock.uptimeMillis() + PlaybackReturnView.DURATION
                                ready(true)
                            }
                        }
                    }
                }
            }
        }
    }

    private fun copyVideoFrame(surface: SurfaceView?, done: (Bitmap?) -> Unit) {
        if (surface == null || surface.width <= 0 || surface.height <= 0) return done(null)
        val ratio = min(1f, 960f / maxOf(surface.width, surface.height))
        val frame = Bitmap.createBitmap(
            (surface.width * ratio).roundToInt().coerceAtLeast(1),
            (surface.height * ratio).roundToInt().coerceAtLeast(1),
            Bitmap.Config.ARGB_8888,
        )
        try {
            PixelCopy.request(surface, frame, { status ->
                done(frame.takeIf { status == PixelCopy.SUCCESS })
            }, web.handler)
        } catch (_: IllegalArgumentException) {
            done(null)
        }
    }

    private fun awaitWebCover(id: Int, rotating: Boolean, session: Any, ready: () -> Unit) {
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

    private fun returnAngle(saved: PlaybackOrigin): Float {
        // Only predict the destination for a portrait-locked phone. With sensor
        // rotation enabled the phone may stay landscape after exiting fullscreen.
        if (saved.width >= saved.height) return 0f
        val resolver = host.context.contentResolver
        if (Settings.System.getInt(resolver, Settings.System.ACCELEROMETER_ROTATION, 1) != 0 ||
            Settings.System.getInt(resolver, Settings.System.USER_ROTATION, 0) != Surface.ROTATION_0
        ) return 0f
        return when (host.display?.rotation) {
            Surface.ROTATION_90 -> -90f
            Surface.ROTATION_270 -> 90f
            else -> 0f
        }
    }

    private fun restoreWeb() {
        if (webSuppressed) web.alpha = 1f
        webSuppressed = false
    }

    private fun setRotationMode(preRotated: Boolean) {
        rotationMode = if (preRotated) WindowManager.LayoutParams.ROTATION_ANIMATION_SEAMLESS
        else WindowManager.LayoutParams.ROTATION_ANIMATION_CROSSFADE
        val params = window.attributes
        previousRotation = params.rotationAnimation
        params.rotationAnimation = rotationMode
        window.attributes = params
    }

    private fun show(bitmap: Bitmap) {
        setRotationMode(false)
        layer = ImageView(host.context).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            setImageBitmap(bitmap)
            host.addView(this, MATCH_PARENT, MATCH_PARENT)
        }
    }

    fun finish(id: Int, done: () -> Unit) {
        if (token != id) return
        val image = layer ?: return clear()
        restoreWeb()
        // The router removed its cover. Wait until the destination can be drawn.
        web.postVisualStateCallback(id.toLong(), object : WebView.VisualStateCallback() {
            override fun onComplete(requestId: Long) {
                if (layer !== image) return
                // The rotation already blended the two orientations. The next
                // WebView draw includes the restored page, so replace the matching
                // snapshot in that draw instead of blending two full-screen layers.
                if (image is PlaybackReturnView && image.rotating && image.origin.matches(host.width, host.height)) {
                    clear()
                    done()
                    return
                }
                val delay = (animationEnd - SystemClock.uptimeMillis()).coerceAtLeast(0L)
                image.animate().alpha(0f).setStartDelay(delay).setDuration(90).withEndAction {
                    if (layer === image) {
                        clear()
                        done()
                    }
                }.start()
            }
        })
    }

    fun clear() {
        restoreWeb()
        web.removeCallbacks(timeout)
        request = null
        capture = null
        origin = null
        animationEnd = 0L
        previousRotation?.let { original ->
            val params = window.attributes
            if (params.rotationAnimation == rotationMode) {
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
