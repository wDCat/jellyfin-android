package org.jellyfin.mobile.webapp.nativeui

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.text.TextPaint
import android.text.TextUtils
import android.view.PixelCopy
import android.view.Window
import android.webkit.WebView
import androidx.core.graphics.createBitmap
import org.json.JSONObject
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Both endpoints are measured by the same player, before and after it is moved
 * into the dialog. Replay the live WebView layer through a second clip so even
 * a newly selected track uses the current full-resolution image.
 */
internal class MusicArtworkMotion(private val web: WebView, compact: JSONObject, scale: Float) {
    private val mini = RectF()
    private val small = RectF()
    private val large = RectF()
    private val frame = RectF()
    private val cover = RectF()
    private val path = Path()
    private val corners = FloatArray(8)
    private val surface = Paint(Paint.ANTI_ALIAS_FLAG)
    private val coverPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private var thumbnail: Bitmap? = null
    private val frameRadius: Float
    private val smallRadius: Float
    private var largeRadius = 0f
    private var fullTop = 0f
    private val density = web.resources.displayMetrics.density
    private val titlePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { isFakeBoldText = true }
    private val artistPaint = TextPaint(Paint.ANTI_ALIAS_FLAG)
    private var title = ""
    private var artist = ""

    init {
        // A collapsed album is itself translated by its native host.
        frameRadius = measure(mini, compact.getJSONObject("frame"), scale, web.translationY)
        smallRadius = measure(small, compact.getJSONObject("cover"), scale, web.translationY)
    }

    private fun measure(rect: RectF, data: JSONObject, scale: Float, translation: Float = 0f): Float {
        fun px(key: String) = data.getDouble(key).toFloat() * scale
        val x = web.left + px("x")
        val y = web.top + px("y") + translation
        rect.set(x, y, x + px("width"), y + px("height"))
        return px("radius")
    }

    fun update(data: JSONObject, scale: Float, top: Float) {
        val bottom = web.top + data.optDouble("bottom").toFloat() * scale
        if (bottom > top + mini.height() && bottom <= web.bottom + 1f) {
            val dy = bottom - mini.bottom
            mini.offset(0f, dy)
            small.offset(0f, dy)
        }
        surface.color = data.optInt("surface", Color.BLACK)
        titlePaint.color = data.optInt("ink", Color.WHITE)
        titlePaint.textSize = scale * 16f
        artistPaint.color = data.optInt("muted", Color.LTGRAY)
        artistPaint.textSize = scale * 14f
        val space = (mini.right - small.right - scale * 154f).coerceAtLeast(0f)
        title = TextUtils.ellipsize(data.optString("title"), titlePaint, space, TextUtils.TruncateAt.END).toString()
        artist = TextUtils.ellipsize(data.optString("artist"), artistPaint, space, TextUtils.TruncateAt.END).toString()
        fullTop = web.top + top
        val art = data.optJSONObject("art")
        if (art == null) large.setEmpty() else largeRadius = measure(large, art, scale)
    }

    val travel get() = mini.top - fullTop
    val enabled get() = web.isHardwareAccelerated && travel > 0f && mini.contains(small) &&
        small.width() > 0f && abs(small.width() - small.height()) < 2f && large.width() > small.width() &&
        abs(large.width() - large.height()) < 2f && large.top >= fullTop && large.bottom <= web.bottom + 1f &&
        mini.bottom <= web.bottom + 1f && mini.left >= web.left - 1f && mini.right <= web.right + 1f

    // The dialog is removed before history restores the footer. Keep a tiny
    // copy of the current track, never the possibly stale one in the backdrop.
    fun captureThumbnail(window: Window) {
        if (!enabled || !web.isAttachedToWindow) return
        val location = IntArray(2)
        web.getLocationInWindow(location)
        val bounds = Rect().also(large::round)
        bounds.offset(location[0] - web.left, location[1] - web.top)
        val size = small.width().roundToInt().coerceIn(1, 256)
        val result = createBitmap(size, size)
        thumbnail = null
        PixelCopy.request(window, bounds, result, { status ->
            if (status == PixelCopy.SUCCESS) thumbnail = result
        }, web.handler)
    }

    fun draw(canvas: Canvas, progress: Float, drawWeb: () -> Unit) {
        fun mix(start: Float, end: Float) = start + (end - start) * progress
        frame.set(
            mix(mini.left, web.left.toFloat()), mix(mini.top, fullTop),
            mix(mini.right, web.right.toFloat()), mix(mini.bottom, web.bottom.toFloat()),
        )
        corners.fill(mix(frameRadius, 28f * density), 0, 4)
        path.rewind()
        path.addRoundRect(frame, corners, Path.Direction.CW)
        val dy = frame.top - fullTop
        canvas.save()
        canvas.clipPath(path)
        surface.alpha = 255
        canvas.drawRect(frame, surface)
        if (progress < 0.18f) {
            val alpha = (255 * (1f - progress / 0.18f)).roundToInt()
            titlePaint.alpha = alpha
            artistPaint.alpha = alpha
            val left = small.right + 12f * density
            canvas.drawText(title, left, small.centerY() - 5f * density, titlePaint)
            canvas.drawText(artist, left, small.centerY() + 15f * density, artistPaint)
        }
        // Keep the header and transport out of the small bar. Erase the
        // stationary artwork (including its shadow) before drawing the moving one.
        if (progress > 0.16f) {
            canvas.save()
            canvas.translate(0f, dy)
            drawWeb()
            val pad = 12f * density
            canvas.drawRect(large.left - pad, large.top - pad, large.right + pad, large.bottom + pad, surface)
            canvas.restore()
            surface.alpha = (255 * ((0.6f - progress) / 0.44f).coerceIn(0f, 1f)).roundToInt()
            if (surface.alpha > 0) canvas.drawRect(frame, surface)
        }
        canvas.restore()

        val size = mix(small.width(), large.width())
        val x = mix(small.left, large.left)
        val y = mix(small.top, large.top)
        cover.set(x, y, x + size, y + size)
        val radius = mix(smallRadius, largeRadius)
        path.rewind()
        path.addRoundRect(cover, radius, radius, Path.Direction.CW)
        canvas.save()
        canvas.clipPath(path)
        val held = thumbnail
        if (progress == 0f && held != null) {
            canvas.drawBitmap(held, null, cover, coverPaint)
        } else {
            canvas.translate(x, y)
            canvas.scale(size / large.width(), size / large.width())
            canvas.translate(-large.left, -large.top)
            drawWeb()
        }
        canvas.restore()
    }
}
