package org.jellyfin.mobile.webapp.nativeui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Rect
import android.view.View
import android.view.animation.PathInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import org.json.JSONObject
import kotlin.math.roundToInt

/** One playback entry in the current document. Bounds refer to the captured window. */
internal class PlaybackOrigin(
    val id: Int,
    val width: Int,
    val height: Int,
    val sheet: Boolean,
    val page: Bitmap,
    val art: Rect,
) {
    fun matches(w: Int, h: Int) = width == w && height == h

    companion object {
        fun create(id: Int, width: Int, height: Int, data: JSONObject, page: Bitmap): PlaybackOrigin? {
            val rect = data.optJSONObject("art") ?: return null
            val ratio = page.width / data.optDouble("width")
            if (!ratio.isFinite() || ratio <= 0) return null
            val x = rect.optDouble("x") * ratio
            val y = rect.optDouble("y") * ratio
            val right = x + rect.optDouble("width") * ratio
            val bottom = y + rect.optDouble("height") * ratio
            if (x !in 0.0..right || y !in 0.0..bottom || right > page.width + 1 || bottom > page.height + 1) return null
            val art = Rect(x.roundToInt(), y.roundToInt(), right.roundToInt(), bottom.roundToInt())
            if (!art.intersect(0, 0, page.width, page.height) || art.width() < 8 || art.height() < 8) return null
            return PlaybackOrigin(id, width, height, data.optBoolean("sheet"), page, art)
        }
    }
}

/** Animate compositor properties while the page and player are busy on the UI thread. */
internal class PlaybackReturnView(
    context: Context,
    val origin: PlaybackOrigin,
    val rotating: Boolean,
    frame: Bitmap?,
    videoBounds: Rect?,
    private val pageAngle: Float,
) : FrameLayout(context) {
    companion object {
        const val DURATION = 240L
    }

    private val page = ImageView(context).apply {
        scaleType = if (rotating) ImageView.ScaleType.FIT_CENTER else ImageView.ScaleType.CENTER_CROP
        setImageBitmap(origin.page)
    }
    private val poster = ImageView(context).apply {
        scaleType = when {
            !rotating -> ImageView.ScaleType.CENTER_CROP
            frame != null && videoBounds != null -> ImageView.ScaleType.FIT_XY
            else -> ImageView.ScaleType.FIT_CENTER
        }
        if (frame != null) setImageBitmap(frame)
        else if (rotating) {
            val art = origin.art
            setImageBitmap(Bitmap.createBitmap(origin.page, art.left, art.top, art.width(), art.height()))
        }
    }

    init {
        // PixelCopy reads the SurfaceView, without the player's letterbox.
        // Match its actual placement, including negative margins for object-fit: cover.
        if (rotating) setBackgroundColor(Color.BLACK)
        if (rotating && frame != null && videoBounds != null) {
            addView(poster, LayoutParams(videoBounds.width(), videoBounds.height()).apply {
                gravity = android.view.Gravity.TOP or android.view.Gravity.LEFT
                leftMargin = videoBounds.left
                topMargin = videoBounds.top
            })
        } else {
            addView(poster, LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)
        }
        addView(page, if (rotating) childCount else 0, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        if (pageAngle != 0f) page.alpha = 0f
        isClickable = true
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (!rotating) return
        // Intermediate inset changes need not match the snapshot pixel-for-pixel.
        val restored = (w < h) == (origin.width < origin.height)
        page.visibility = if (restored || pageAngle != 0f) VISIBLE else INVISIBLE
        poster.visibility = if (restored) INVISIBLE else VISIBLE
        if (pageAngle == 0f) return
        if (restored) {
            page.scaleType = ImageView.ScaleType.FIT_CENTER
        } else {
            // Present the portrait snapshot in physical display coordinates before
            // Android switches the logical dimensions. Both buffers then match.
            val source = origin.page
            page.scaleType = ImageView.ScaleType.MATRIX
            page.imageMatrix = Matrix().apply {
                postTranslate(-source.width / 2f, -source.height / 2f)
                postRotate(pageAngle)
                postScale(w.toFloat() / source.height, h.toFloat() / source.width)
                postTranslate(w / 2f, h / 2f)
            }
        }
    }

    fun revealBeforeRotation(done: () -> Unit) {
        page.animate().alpha(1f).setDuration(150).withEndAction(done).start()
    }

    fun flyBack(inset: Int) {
        val width = origin.width
        val rect = origin.art
        val ratio = width.toFloat() / origin.page.width
        val targetWidth = rect.width() * ratio
        val targetHeight = rect.height() * ratio
        val ease = PathInterpolator(0.2f, 0f, 0f, 1f)
        if (targetWidth < targetHeight || poster.drawable == null) {
            // Enlarging a portrait poster into an inline player would crop its title.
            poster.visibility = GONE
            page.scaleX = 1.06f
            page.scaleY = 1.06f
            page.animate().scaleX(1f).scaleY(1f).setInterpolator(ease).setDuration(DURATION).start()
            return
        }
        val shade = View(context).apply { setBackgroundColor(0x77141218) }
        addView(shade, 1, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        shade.animate().alpha(0f).setDuration(210).start()
        poster.layoutParams = LayoutParams(targetWidth.roundToInt(), targetHeight.roundToInt()).apply {
            leftMargin = (rect.left * ratio).roundToInt()
            topMargin = (rect.top * ratio).roundToInt()
        }
        val scale = width / targetWidth
        poster.scaleX = scale
        poster.scaleY = scale
        poster.translationX = width / 2f - rect.exactCenterX() * ratio
        poster.translationY = inset + targetHeight * scale / 2f - rect.exactCenterY() * ratio
        poster.visibility = VISIBLE
        poster.animate().scaleX(1f).scaleY(1f).translationX(0f).translationY(0f)
            .setInterpolator(ease).setDuration(DURATION).start()
        // Crossfade as the moving video reaches the card. The destination
        // already contains the correct title, artwork and playback controls.
        android.animation.ObjectAnimator.ofFloat(poster, View.ALPHA, 1f, 0f).apply {
            startDelay = DURATION - 90
            duration = 90
            start()
        }
    }
}
