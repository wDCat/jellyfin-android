package org.jellyfin.mobile.webapp.nativeui

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.text.TextPaint
import android.text.TextUtils
import org.json.JSONObject

/** First frame of a library, drawn from the Home card without a network request. */
internal class LibraryPreview(data: JSONObject, private val width: Float, scale: Float, private val surface: Int) {
    private val px = scale.coerceIn(0.5f, 8f)
    private val ink = data.optInt("ink", -1)
    private val rtl = data.optBoolean("rtl")
    private val square = data.optBoolean("square")
    private val header = data.optDouble("header", 0.0).toFloat().coerceIn(0f, 120f) * px
    private val inset = width * 0.033f
    private val searchWidth = (data.optDouble("searchWidth", 0.0).toFloat() * px).coerceIn(0f, width / 2)
    private val tabWidth = (width - 2 * inset) / 4
    private val paint = TextPaint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply {
        textSize = 24 * px
        textAlign = if (rtl) Paint.Align.RIGHT else Paint.Align.LEFT
    }
    private val title = TextUtils.ellipsize(
        data.optString("title").take(120), paint,
        (width - 2 * inset - maxOf(searchWidth, 92 * px) - 16 * px).coerceAtLeast(0f), TextUtils.TruncateAt.END,
    ).toString()

    // Match the mobile Web grid's portrait and square breakpoints and title gaps.
    private val columns = when {
        width >= 800 * px -> (width / (160 * px)).toInt().coerceIn(5, 12)
        width >= 700 * px -> 4
        square && width < 500 * px -> 2
        else -> 3
    }
    private val stride = (width - 2 * inset - 15 * px) / columns
    private val cardWidth = (stride - 17 * px).coerceAtLeast(px)
    private val cardHeight = if (square) cardWidth else cardWidth * 1.5f

    fun draw(canvas: Canvas, home: Bitmap, viewport: RectF, bottom: Float) {
        canvas.drawColor(surface)
        // The top app bar is shared by Home and the library.
        canvas.save()
        canvas.clipRect(0f, 0f, width, header)
        paint.alpha = 255
        canvas.drawBitmap(home, null, viewport, paint)
        canvas.restore()
        if (searchWidth > 0f) {
            val x = if (rtl) inset else width - inset - searchWidth
            canvas.save()
            canvas.clipRect(x - px, header + 10 * px, x + searchWidth + px, header + 54 * px)
            canvas.drawBitmap(home, null, viewport, paint)
            canvas.restore()
        }
        paint.color = ink
        val baseline = header + 32 * px - (paint.ascent() + paint.descent()) / 2
        canvas.drawText(title, if (rtl) width - inset else inset, baseline, paint)

        canvas.save()
        if (rtl) canvas.scale(-1f, 1f, width / 2, 0f)
        canvas.translate(0f, header)
        paint.alpha = 28
        if (title.isEmpty()) block(canvas, inset, 22 * px, width * 0.3f, 20 * px)
        if (searchWidth == 0f) block(canvas, width - inset - 92 * px, 12 * px, 92 * px, 40 * px)
        repeat(4) { block(canvas, inset + (it + 0.15f) * tabWidth, 90 * px, tabWidth * 0.7f, 12 * px) }
        block(canvas, width * 0.15f, 128 * px, width * 0.7f, 52 * px)
        var y = 189 * px
        while (header + y < bottom) {
            repeat(columns) { column ->
                val x = inset + column * stride
                paint.alpha = 24
                block(canvas, x, y, cardWidth, cardHeight)
                paint.alpha = 32
                block(canvas, x, y + cardHeight + 8 * px, cardWidth * 0.8f, 11 * px)
                block(canvas, x, y + cardHeight + 28 * px, cardWidth * 0.45f, 9 * px)
            }
            y += cardHeight + (if (square) 80 else 76) * px
        }
        canvas.restore()
    }

    private fun block(canvas: Canvas, x: Float, y: Float, w: Float, h: Float) {
        val radius = minOf(12 * px, h / 2)
        canvas.drawRoundRect(x, y, x + w, y + h, radius, radius, paint)
    }
}
