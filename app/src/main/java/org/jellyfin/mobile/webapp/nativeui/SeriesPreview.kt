package org.jellyfin.mobile.webapp.nativeui

import android.graphics.Canvas
import android.graphics.Paint
import android.text.TextPaint
import android.text.TextUtils
import org.json.JSONObject

/** Loading layout for the mobile series details page. */
internal class SeriesPreview(data: JSONObject, viewportWidth: Float, scale: Float, private val surface: Int) {
    private val px = scale.coerceIn(0.5f, 8f)
    private val width = viewportWidth / px
    private val rtl = data.optBoolean("rtl")
    private val gutter = data.getDouble("gutter").toFloat().coerceIn(0f, 24f)
    private val inset = data.getDouble("inset").toFloat().coerceIn(0f, 120f)
    private val top = data.getDouble("top").toFloat().coerceAtLeast(0f)
    private val poster = data.getDouble("poster").toFloat().coerceIn(0f, width / 2)
    private val bottom = top + maxOf(156f, poster * 1.5f)
    private val content = width - 2 * gutter
    private val start = gutter + poster + 16
    private val details = width - gutter - start
    private val paint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = data.optInt("ink", -1)
        textSize = 22f
        isFakeBoldText = true
        textAlign = if (rtl) Paint.Align.RIGHT else Paint.Align.LEFT
    }
    private val title = TextUtils.ellipsize(
        data.optString("title").take(120), paint, details.coerceAtLeast(0f), TextUtils.TruncateAt.END,
    ).toString()

    // Dimensions are in CSS pixels, matching the mobile Web detail controller.
    fun draw(canvas: Canvas, showPosterSlot: Boolean = true) {
        canvas.drawColor(surface)
        canvas.save()
        canvas.scale(px, px)
        val titleTop = bottom - 156f
        paint.alpha = 255
        canvas.drawText(title, if (rtl) width - start else start, titleTop + 22, paint)
        if (rtl) canvas.scale(-1f, 1f, width / 2, 0f)
        paint.alpha = 26
        block(canvas, gutter, inset + 20, 40f, 40f, 20f)
        repeat(3) { block(canvas, width - gutter - 40 - it * 48, inset + 20, 40f, 40f, 20f) }
        if (showPosterSlot) block(canvas, gutter, top, poster, poster * 1.5f)
        if (title.isEmpty()) block(canvas, start, titleTop, details, 22f)
        block(canvas, start, titleTop + 39, details * 0.85f, 12f)
        block(canvas, start, titleTop + 61, 36f, 18f, 5f)
        val action = minOf(32f, (details - 10) / 7)
        block(canvas, start, bottom - 36, action * 2, 36f, 18f)
        repeat(5) { block(canvas, start + action + (it + 1) * (action + 2), bottom - 36, action, 36f, 18f) }
        block(canvas, gutter, bottom + 37, content, 44f, 22f)

        val columns = (content / 180).toInt().coerceIn(2, 8)
        val stride = (content + 8) / columns
        val imageWidth = stride - 16
        val imageHeight = imageWidth * 9 / 16
        var y = bottom + 99
        while (y < canvas.height / px) {
            repeat(columns) { column ->
                val x = gutter + 4 + stride * column
                paint.alpha = 26
                block(canvas, x, y, imageWidth, imageHeight)
                block(canvas, x + 8, y + imageHeight + 10, imageWidth - 16, 12f)
                block(canvas, x + 8, y + imageHeight + 29, imageWidth * 0.6f, 12f)
                paint.alpha = 16
                repeat(3) { line ->
                    val length = if (line == 2) imageWidth * 0.75f else imageWidth - 16
                    block(canvas, x + 8, y + imageHeight + 51 + 15 * line, length, 8f)
                }
            }
            y += imageHeight + 111
        }
        canvas.restore()
    }

    private fun block(canvas: Canvas, x: Float, y: Float, w: Float, h: Float, radius: Float = 12f) {
        canvas.drawRoundRect(x, y, x + w, y + h, radius, radius, paint)
    }
}
