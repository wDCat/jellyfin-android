package org.jellyfin.mobile.webapp.nativeui

import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.text.TextPaint
import android.text.TextUtils
import org.json.JSONObject

/** Static parts of the mobile series preview behind the moving poster. */
internal class SeriesPreview(data: JSONObject, val poster: RectF, width: Float, scale: Float) {
    private val px = scale.coerceIn(0.5f, 8f)
    private val rtl = data.optBoolean("rtl")
    private val ink = data.optInt("ink", -1)
    private val container = data.optInt("container", ink)
    private val left = if (rtl) width - poster.right else poster.left
    private val right = width - left
    private val gap = 16 * px
    private val start = if (rtl) left else poster.right + gap
    private val end = if (rtl) poster.left - gap else right
    private val top = data.optDouble("backdrop", 0.0).toFloat() * px
    private val paint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = 22 * px
        textAlign = if (rtl) Paint.Align.RIGHT else Paint.Align.LEFT
    }
    private val title = TextUtils.ellipsize(
        data.optString("title").take(120), paint, (end - start).coerceAtLeast(0f), TextUtils.TruncateAt.END,
    ).toString()
    private val baseline = top + 14 * px - (paint.ascent() + paint.descent()) / 2

    fun draw(canvas: Canvas) {
        paint.color = ink
        canvas.drawText(title, if (rtl) end else start, baseline, paint)
        paint.color = container
        val y = poster.bottom
        canvas.drawRoundRect(start, y - 12 * px, end, y, 6 * px, 6 * px, paint)
        val row = y + gap
        canvas.drawRoundRect(left, row, right, row + 42 * px, 21 * px, 21 * px, paint)
        paint.alpha = 145
        canvas.drawRoundRect(left, row + 66 * px, right, row + 108 * px, 21 * px, 21 * px, paint)
        canvas.drawRoundRect(left, row + 122 * px, right, row + 164 * px, 21 * px, 21 * px, paint)
    }
}
