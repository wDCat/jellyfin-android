package org.jellyfin.mobile.webapp.nativeui

import android.animation.ValueAnimator
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.view.MotionEvent
import android.view.PixelCopy
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.view.Window
import android.view.animation.PathInterpolator
import android.webkit.WebView
import androidx.core.animation.doOnEnd
import androidx.core.graphics.createBitmap
import org.json.JSONObject
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * The DOM keeps its normal dialog height and focus scope. Only during motion do we
 * composite its live rectangle over the captured library. Idle frames, lyrics and
 * child dialogs go through the unmodified WebView.
 */
internal class MusicSheet(
    private val window: Window,
    private val web: WebView,
    private val host: DetailSheetLayout,
    private val reply: (String, Int, Int) -> Unit,
) {
    private val density = web.resources.displayMetrics.density
    private val slop = ViewConfiguration.get(web.context).scaledTouchSlop
    private val paint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val destination = Rect()
    private val outline = Path()
    private var token = 0
    private var image: Bitmap? = null
    private var artwork: MusicArtworkMotion? = null
    private var offset = 0f
    private var top = 0f
    private var closing = false
    private var ready = false
    private var handoffAlpha = 255
    private var animator: ValueAnimator? = null
    private var velocity: VelocityTracker? = null
    private var startY = 0f
    private var startX = 0f
    private var dragging = false
    private var handles = emptyList<Rect>()
    private var layered = false
    private val timeout = Runnable { reset() }
    private val distance get() = web.height - top

    fun open(id: Int, data: JSONObject) {
        reset()
        val album = host.takeClosedBackdrop()
        if (!web.isShown || !host.canPresentMusic || !ValueAnimator.areAnimatorsEnabled() || web.width <= 0 || web.height <= 0) {
            reply("music.fallback", id, 0)
            return
        }
        token = id
        artwork = data.optJSONObject("compact")?.let {
            MusicArtworkMotion(web, it, web.width / data.getDouble("width").toFloat())
        }
        update(id, data)
        if (token != id) return
        offset = distance
        host.postDelayed(timeout, 1100)
        if (album != null) {
            present(id, album)
            return
        }
        val scale = minOf(1f, 1440f / maxOf(web.width, web.height))
        val bitmap = createBitmap(
            (web.width * scale).roundToInt().coerceAtLeast(1),
            (web.height * scale).roundToInt().coerceAtLeast(1),
        )
        val location = IntArray(2)
        // The album WebView itself can be translated. Capture the window
        // occupied by the host, including the area above the album.
        host.getLocationInWindow(location)
        location[0] += web.left
        location[1] += web.top
        val bounds = Rect(location[0], location[1], location[0] + web.width, location[1] + web.height)
        PixelCopy.request(window, bounds, bitmap, { status ->
            if (id != token || closing) return@request
            if (status != PixelCopy.SUCCESS) return@request reset()
            host.suspendForMusic()
            present(id, bitmap)
        }, web.handler)
    }

    private fun present(id: Int, bitmap: Bitmap) {
        image = bitmap
        prepareLayer()
        host.invalidate()
        if (ready) startEntrance(id)
    }

    fun show(id: Int) {
        if (id != token || closing || ready) return
        ready = true
        if (image != null) startEntrance(id)
    }

    private fun startEntrance(id: Int) {
        web.postVisualStateCallback(id.toLong(), object : WebView.VisualStateCallback() {
            override fun onComplete(requestId: Long) {
                if (id != token || closing) return
                // Prime the hardware layer with the new dialog, not the last
                // library frame left by the album's history navigation.
                web.postOnAnimation {
                    if (id == token && !closing) {
                        host.removeCallbacks(timeout)
                        slide(0f, if (artwork?.enabled == true) 350 else 300)
                    }
                }
            }
        })
    }

    // Prevent Chromium from culling tiles as the visible clip slides. Hold
    // the full-size GPU layer only while moving, never during idle playback.
    private fun prepareLayer() {
        if (web.isHardwareAccelerated && web.layerType == View.LAYER_TYPE_NONE) {
            web.setLayerType(View.LAYER_TYPE_HARDWARE, null)
            layered = true
        }
    }

    private fun releaseLayer() {
        if (layered) web.setLayerType(View.LAYER_TYPE_NONE, null)
        layered = false
    }

    fun update(id: Int, data: JSONObject) {
        if (token != id || closing) return
        val scale = web.width / data.getDouble("width").toFloat()
        val nextTop = data.getDouble("top").toFloat() * scale
        if (nextTop !in 0f..web.height * 0.8f || !scale.isFinite() || scale <= 0f) return reset()
        val hidden = offset >= distance
        top = nextTop
        artwork?.update(data, scale, top)
        if (hidden) offset = distance
        val regions = data.getJSONArray("handles")
        handles = List(minOf(3, regions.length())) { i ->
            val region = regions.getJSONArray(i)
            fun px(k: Int) = (region.getDouble(k) * scale).roundToInt()
            Rect(px(0), px(1), px(2), px(3))
        }
    }

    val active get() = token != 0

    fun close(id: Int) {
        if (token != id || image == null) {
            if (id == token) reset()
            else reply("music.closed", id, 0)
            return
        }
        if (closing) return
        if (offset == 0f) artwork?.captureThumbnail(window)
        closing = true
        clearGesture()
        host.removeCallbacks(timeout)
        host.postDelayed(timeout, 900)
        val duration = if (artwork?.enabled == true) 310L else 210L
        slide(distance, (duration * (1f - offset / distance)).toLong().coerceIn(85, duration))
    }

    fun release(id: Int) {
        if (token != id) return
        // Keep the library visible until the same controls are back in the footer.
        web.postVisualStateCallback(id.toLong(), object : WebView.VisualStateCallback() {
            override fun onComplete(requestId: Long) {
                if (id != token) return
                if (!closing || host.musicOverDetail || artwork?.enabled != true) return reset(false)
                stopAnimation()
                animator = ValueAnimator.ofInt(255, 0).apply {
                    duration = 100
                    addUpdateListener {
                        handoffAlpha = it.animatedValue as Int
                        host.invalidate()
                    }
                    doOnEnd { reset(false) }
                    start()
                }
            }
        })
    }

    private fun slide(end: Float, durationMs: Long) {
        stopAnimation()
        prepareLayer()
        animator = ValueAnimator.ofFloat(offset, end).apply {
            duration = durationMs
            interpolator = when {
                closing && artwork?.enabled == true -> PathInterpolator(0.3f, 0f, 0.15f, 1f)
                closing -> PathInterpolator(0.4f, 0f, 1f, 1f)
                else -> PathInterpolator(0.2f, 0f, 0f, 1f)
            }
            addUpdateListener {
                offset = it.animatedValue as Float
                host.invalidate()
            }
            doOnEnd {
                animator = null
                if (closing) reply("music.closed", token, 0)
                else releaseLayer()
            }
            start()
        }
    }

    fun draw(canvas: Canvas, drawWeb: () -> Unit): Boolean {
        val bitmap = image ?: return false
        if (offset <= 0f && (!host.musicOverDetail || handles.isEmpty())) return false
        destination.set(web.left, web.top, web.right, web.bottom)
        // Keep drawing the live WebView behind the cover while waiting for
        // the dialog or footer. Skipping it can invalidate its next frame.
        if (offset >= distance) drawWeb()
        if (handoffAlpha < 255) {
            // Only the landing needs a crossfade to the live footer controls.
            canvas.saveLayerAlpha(web.x, web.y, web.right.toFloat(), web.bottom.toFloat(), handoffAlpha)
        }
        canvas.drawBitmap(bitmap, null, destination, paint)
        if (offset >= distance) {
            val shared = artwork
            if (closing && shared?.enabled == true) shared.draw(canvas, 0f, drawWeb)
            if (handoffAlpha < 255) canvas.restore()
            return true
        }
        val progress = 1f - offset / distance
        canvas.drawColor((128 * progress).roundToInt() shl 24)
        val shared = artwork
        if (offset > 0f && layered && shared?.enabled == true) {
            shared.draw(canvas, progress, drawWeb)
            return true
        }
        val radius = density * 28f
        outline.rewind()
        outline.addRoundRect(web.x, web.y + top, web.x + web.width, web.bottom + radius, radius, radius, Path.Direction.CW)
        canvas.save()
        canvas.translate(0f, offset)
        canvas.clipPath(outline)
        drawWeb()
        canvas.restore()
        return true
    }

    fun touch(event: MotionEvent): Boolean {
        if (image == null) return false
        if (closing || animator != null || (offset > 0 && velocity == null)) return true
        if (event.actionMasked == MotionEvent.ACTION_DOWN) {
            clearGesture()
            if (handles.none { it.contains((event.x - web.x).toInt(), (event.y - web.y).toInt()) }) return false
            startY = event.y
            startX = event.x
            velocity = VelocityTracker.obtain()
        }
        val tracker = velocity ?: return false
        tracker.addMovement(event)
        val dy = event.y - startY
        when (event.actionMasked) {
            MotionEvent.ACTION_MOVE -> {
                if (!dragging && dy > slop && dy > abs(event.x - startX)) {
                    artwork?.captureThumbnail(window)
                    prepareLayer()
                    dragging = true
                }
                if (dragging) {
                    val travel = artwork?.takeIf { it.enabled }?.travel ?: distance
                    offset = ((dy - slop) / travel).coerceIn(0f, 1f) * distance
                    host.invalidate()
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                tracker.computeCurrentVelocity(1000)
                val dismiss = dragging && event.actionMasked == MotionEvent.ACTION_UP &&
                    (dy - slop > 72 * density || tracker.yVelocity > 950 * density)
                clearGesture()
                if (dismiss) {
                    reply("music.collapse", token, 0)
                    host.postDelayed(timeout, 900)
                } else if (offset > 0) {
                    slide(0f, 180)
                } else {
                    releaseLayer()
                }
            }
        }
        return true
    }

    private fun stopAnimation() {
        animator?.removeAllListeners()
        animator?.cancel()
        animator = null
    }

    private fun clearGesture() {
        velocity?.recycle()
        velocity = null
        dragging = false
    }

    fun reset(notify: Boolean = true) {
        if (token == 0) return
        val id = token
        token = 0
        host.removeCallbacks(timeout)
        stopAnimation()
        releaseLayer()
        clearGesture()
        host.resumeAfterMusic()
        closing = false
        ready = false
        handoffAlpha = 255
        image = null
        artwork = null
        offset = 0f
        host.invalidate()
        if (notify) reply("music.fallback", id, 0)
    }
}
