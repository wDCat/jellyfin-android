package org.jellyfin.mobile.webapp.nativeui

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.text.TextPaint
import android.text.TextUtils
import org.json.JSONObject
import kotlin.math.roundToInt

/** Paint only what was visible on the card. No fetching, decoding or hit targets. */
internal class DetailPreview(data: JSONObject, bitmap: Bitmap, width: Int, private val dp: Float) {
    private val theme = data.optJSONObject("theme")
    private val ink = theme?.optInt("text") ?: -1
    private val paint = TextPaint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val rtl = data.optBoolean("rtl")
    private val left = 16 * dp
    private val right = width - left
    private val gap = 14 * dp
    private val top = 64 * dp
    private val artWidth = width * if (data.optString("kind") == "Episode") 0.36f else 0.30f
    private val scale = bitmap.width / data.optDouble("width", width.toDouble()).coerceAtLeast(1.0)
    private val artwork = data.optJSONObject("art")
    private val crop = artwork?.takeUnless { it.optBoolean("clipped") }?.let { area ->
        fun px(key: String) = (area.optDouble(key, 0.0) * scale).toInt()
        val x = px("x")
        val y = px("y")
        Rect(x, y, x + px("width"), y + px("height")).takeIf {
            it.width() > 0 && it.height() > 0 && bitmap.width >= it.right && bitmap.height >= it.bottom &&
                it.left >= 0 && it.top >= 0
        }
    }
    // Keep the poster slot stable even when the visible pixels include a toolbar.
    private val ratio = artwork?.let { it.optDouble("height") / it.optDouble("width") }
        ?.takeIf { it.isFinite() && it > 0 }?.toFloat()?.coerceIn(0.5f, 1.6f) ?: 1f
    private val artLeft = if (rtl) right - artWidth else left
    private val art = RectF(artLeft, top, artLeft + artWidth, top + artWidth * ratio)
    private val clip = Path().apply { addRoundRect(art, 12 * dp, 12 * dp, Path.Direction.CW) }
    private val start = if (rtl) left else art.right + gap
    private val end = if (rtl) art.left - gap else right
    private val title = run {
        paint.textSize = 19 * dp
        paint.isFakeBoldText = true
        paint.textAlign = if (rtl) Paint.Align.RIGHT else Paint.Align.LEFT
        TextUtils.ellipsize(data.optString("title").take(120), paint, (end - start).coerceAtLeast(0f), TextUtils.TruncateAt.END)
            .toString()
    }

    fun draw(canvas: Canvas, image: Bitmap, alpha: Int) {
        paint.color = ink
        if (crop != null) {
            canvas.save()
            canvas.clipPath(clip)
            canvas.drawBitmap(image, crop, art, paint)
            canvas.restore()
        } else {
            paint.alpha = 25
            canvas.drawPath(clip, paint)
        }
        // Retire preview text before the controller's final title is legible.
        paint.alpha = ((alpha - 185) * (255f / 70)).roundToInt().coerceIn(0, 255)
        if (title.isNotEmpty()) canvas.drawText(title, if (rtl) end else start, top + 20 * dp, paint)
        paint.alpha = 28
        if (title.isEmpty()) canvas.drawRoundRect(start, top, end, top + 18 * dp, 9 * dp, 9 * dp, paint)
        canvas.drawRoundRect(start, top + 34 * dp, end, top + 44 * dp, 5 * dp, 5 * dp, paint)
        canvas.drawRoundRect(start, top + 70 * dp, end, top + 110 * dp, 20 * dp, 20 * dp, paint)
        val body = maxOf(art.bottom, top + 110 * dp) + 24 * dp
        paint.alpha = 16
        canvas.drawRoundRect(left, body, right, body + 96 * dp, 16 * dp, 16 * dp, paint)
        repeat(3) { row ->
            val line = body + (120 + row * 20) * dp
            canvas.drawRoundRect(left, line, right, line + 10 * dp, 5 * dp, 5 * dp, paint)
        }
    }
}
