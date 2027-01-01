package org.jellyfin.mobile.webapp.nativeui

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.Rect
import android.os.SystemClock
import android.util.AttributeSet
import android.util.LruCache
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewOutlineProvider
import android.view.Window
import android.view.WindowInsets
import android.view.animation.PathInterpolator
import android.webkit.WebView
import android.widget.FrameLayout
import androidx.core.animation.doOnEnd
import org.json.JSONObject
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * The existing WebView is the live content of a native bottom sheet. It stays attached
 * and measured at its full size. Dragging only moves a layer, never resizes the DOM.
 */
class DetailSheetLayout(context: Context, attrs: AttributeSet) : FrameLayout(context, attrs) {
    private enum class Anchor { PEEK, FULL, HIDDEN }

    private val web get() = getChildAt(0) as WebView
    // While an opaque page transition covers the window the WebView can
    // still lay out and load images without submitting a second GPU scene.
    internal var pageCovered = false
        set(value) {
            if (field == value) return
            field = value
            invalidate()
        }
    internal var miniPlayerTop: Int? = null
        set(value) {
            field = value
            invalidate()
        }
    private var touchingMiniPlayer = false
    internal var music: MusicSheet? = null
    internal val canPresentMusic get() = pending == null && (backdrop == null || contentReady && anchor != Anchor.HIDDEN)
    internal var musicOverDetail = false
        private set

    internal fun suspendForMusic() {
        if (backdrop == null) return
        musicOverDetail = true
        stopAnimation()
        clearGesture()
        restoreViewport()
    }

    internal fun resumeAfterMusic() {
        if (!musicOverDetail) return
        musicOverDetail = false
        web.outlineProvider = outline
        web.clipToOutline = true
        setOffset(if (anchor == Anchor.FULL) 0f else peek)
    }

    // Playing a track closes its album first. Its final "restore" message can
    // arrive after the music dialog opens, so transfer this background once.
    internal fun takeClosedBackdrop(): Bitmap? {
        if (anchor != Anchor.HIDDEN || (animator != null && restoreAlpha == 0f)) return null
        return backdrop?.also { reset() }
    }
    private val density get() = resources.displayMetrics.density
    private val slop = ViewConfiguration.get(context).scaledTouchSlop
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val destination = Rect()
    private class Capture(val id: Int, val data: JSONObject?) {
        var bitmap: Bitmap? = null
    }
    private var pending: Capture? = null
    private val discardCapture = Runnable { reset() }
    private var backdrop: Bitmap? = null
    // Keep the undimmed page under the sheet across a parent-title visit.
    // Two entries also cover opening another episode from the season.
    private val sheetBackdrops = LruCache<String, Bitmap>(2)
    private class PlaybackOrigin(val id: Int, val image: Bitmap, val width: Int, val height: Int)
    private var playbackOrigin: PlaybackOrigin? = null
    private var resuming: Bitmap? = null
    private var resumeFrame: Bitmap? = null
    private var preview: DetailPreview? = null
    private var previewFade: ValueAnimator? = null
    private var previewAlpha = 255
    private var offset = 0f
    private var surfaceColor = 0
    private var contentReady = false
    private var restoreAlpha = 0f
    private var animator: ValueAnimator? = null
    private var anchor = Anchor.PEEK
    private var onState: ((String) -> Unit)? = null
    private var token = 0
    private var presenting = false
    private var locked = false
    private var atTop = true
    private var muted = 0
    private var downX = 0f
    private var downY = 0f
    private var startOffset = 0f
    private var outside = false
    private var onHandle = false
    private var dragging = false
    private var passed = false
    private var velocity: VelocityTracker? = null
    private val peek get() = web.height * 0.2f
    private val inset get() = ((rootWindowInsets?.getInsets(WindowInsets.Type.statusBars())?.top ?: 0) - web.top).coerceAtLeast(0)
    private val sheetTop get() = web.top + offset
    private val clippedInset get() = inset * (offset / peek).coerceIn(0f, 1f)
    private val handleY get() = sheetTop + 26f * density + inset - clippedInset
    private val outline = object : ViewOutlineProvider() {
        override fun getOutline(view: View, out: Outline) {
            val r = min(28f * density, offset)
            out.setRoundRect(0, clippedInset.roundToInt(), view.width, view.height + r.roundToInt(), r)
        }
    }
    private val timeout = Runnable { fallback() }
    private val handoffTimeout = Runnable { reset() }

    internal fun cancelPreview() {
        if (onState == null && pending != null) reset()
    }

    internal fun rememberBackdrop(sheetKey: String) {
        if (sheetKey.isEmpty() || onState == null || anchor == Anchor.HIDDEN) return
        backdrop?.let { sheetBackdrops.put(sheetKey, it) }
    }

    internal fun capture(window: Window, id: Int, data: JSONObject? = null) {
        music?.reset()
        playbackOrigin = null
        if (pending != null || restoreAlpha > 0f) reset()
        if (!isShown || web.width <= 0 || web.height <= 0 || onState != null || !ValueAnimator.areAnimatorsEnabled()) return
        val request = Capture(id, data)
        pending = request
        removeCallbacks(discardCapture)
        postDelayed(discardCapture, 1450)
        web.copyWindowFrame(window) { bitmap ->
            if (request !== pending) return@copyWindowFrame
            if (bitmap == null) {
                pending = null
                if (token == id && onState != null) fallback()
                return@copyWindowFrame
            }
            request.bitmap = bitmap
            // Draw a non-interactive preview from the tapped card as soon as the
            // window capture arrives. The router can still cancel this navigation.
            if (request.data != null) {
                val theme = request.data.optJSONObject("theme")
                muted = theme?.optInt("muted") ?: muted
                surfaceColor = theme?.optInt("surface") ?: surfaceColor
                preview = DetailPreview(request.data, bitmap, web.width, density)
                enter(bitmap)
            }
            if (token == id && onState != null) present(request)
        }
    }

    internal fun prepare(
        window: Window,
        id: Int,
        surface: Int,
        handleColor: Int,
        resumeId: Int,
        expanded: Boolean,
        savedFrame: Bitmap?,
        sheetKey: String,
        change: (String) -> Unit,
    ) {
        val saved = playbackOrigin
        playbackOrigin = null
        if (onState != null) reset()
        if (resumeId != 0) {
            // Never capture the player or a different page as the sheet backdrop.
            if (saved == null || saved.id != resumeId || saved.width != web.width || saved.height != web.height) {
                change("fallback")
                return
            }
            resuming = saved.image
            anchor = if (expanded) Anchor.FULL else Anchor.PEEK
            token = id
            onState = change
            muted = handleColor
            postDelayed(timeout, 1000)
            if (savedFrame != null) {
                resumeFrame = savedFrame
                invalidate()
                change("ready")
                return
            }
            // The full-height DOM can arrive before its native offset. Hold the
            // settled Web sheet through that gap, then reveal both changes together.
            web.copyWindowFrame(window) { image ->
                if (onState !== change || resuming == null) return@copyWindowFrame
                if (image == null) return@copyWindowFrame fallback()
                resumeFrame = image
                invalidate()
                change("ready")
            }
            return
        }
        // On Back the window still shows the season (or its loading preview).
        // Feed the original page through the normal sheet entrance instead.
        val original = sheetBackdrops.remove(sheetKey)
        if (pending?.id != id) {
            if (original == null) capture(window, id)
            else pending = Capture(id, null).apply { bitmap = original }
        }
        val request = pending
        if (request == null || request.id != id) {
            change("fallback")
            return
        }
        token = id
        onState = change
        muted = handleColor
        surfaceColor = surface
        removeCallbacks(discardCapture)
        postDelayed(timeout, 1400)
        if (request.bitmap != null) present(request)
    }

    private fun present(request: Capture) {
        pending = null
        if (backdrop == null) enter(request.bitmap ?: return fallback())
        web.outlineProvider = outline
        web.clipToOutline = true
        setOffset(offset)
        onState?.invoke("ready")
    }

    private fun enter(image: Bitmap) {
        backdrop = image
        setOffset(web.height.toFloat())
        settle(Anchor.PEEK, 310)
    }

    internal fun command(id: Int, action: String, value: Boolean) {
        if (token != id || onState == null) return
        when (action) {
            "show" -> {
                if (presenting || (backdrop == null && resuming == null) || anchor == Anchor.HIDDEN) return
                presenting = true
                val session = onState
                web.postVisualStateCallback(id.toLong(), object : WebView.VisualStateCallback() {
                    override fun onComplete(requestId: Long) {
                        if (onState !== session || anchor == Anchor.HIDDEN) return
                        removeCallbacks(timeout)
                        contentReady = true
                        // The Web sheet already settled under the return animation.
                        // Change the clipping and placement on the same draw as its
                        // full-height DOM, without replaying the entrance.
                        if (resuming != null) {
                            backdrop = resuming
                            resuming = null
                            resumeFrame = null
                            previewAlpha = 0
                            web.outlineProvider = outline
                            web.clipToOutline = true
                            setOffset(if (anchor == Anchor.FULL) 0f else peek)
                            return
                        }
                        previewFade = ValueAnimator.ofInt(255, 0).apply {
                            duration = 145
                            addUpdateListener {
                                previewAlpha = it.animatedValue as Int
                                invalidate()
                            }
                            doOnEnd { preview = null }
                            start()
                        }
                    }
                })
            }
            "scroll" -> atTop = value
            "lock" -> {
                locked = value
                if (locked && music?.active != true && anchor == Anchor.PEEK && presenting) settle(Anchor.FULL, 180)
            }
            "close" -> close()
            "restore" -> restorePage()
            "playback", "handoff" -> handOffViewport(action == "playback")
            "release" -> reset()
        }
    }

    // The current WebView buffer still relies on the native sheet offset. Remove
    // the offset and outline together on the first draw of the fullscreen DOM.
    private fun handOffViewport(enteringPlayback: Boolean) {
        val session = onState
        if (enteringPlayback) {
            playbackOrigin = backdrop?.let { PlaybackOrigin(token, it, web.width, web.height) }
        }
        removeCallbacks(timeout)
        stopAnimation()
        clearGesture()
        locked = true
        postDelayed(handoffTimeout, 450)
        web.postVisualStateCallback(token.toLong(), object : WebView.VisualStateCallback() {
            override fun onComplete(requestId: Long) {
                if (session === onState) reset()
            }
        })
    }

    // The sheet has slid off-screen, but the restored controller may still be
    // painting its banner and scroll position. Keep the old background above
    // the live WebView until the first draw containing that DOM commit.
    private fun restorePage() {
        if (anchor != Anchor.HIDDEN || backdrop == null) return reset()
        val session = onState
        removeCallbacks(timeout)
        postDelayed(timeout, 900)
        restoreAlpha = 1f
        restoreViewport()
        web.postVisualStateCallback(token.toLong(), object : WebView.VisualStateCallback() {
            override fun onComplete(requestId: Long) {
                if (session !== onState) return
                web.postOnAnimation {
                    if (session !== onState) return@postOnAnimation
                    animator = ValueAnimator.ofFloat(1f, 0f).apply {
                        duration = 120
                        addUpdateListener {
                            restoreAlpha = it.animatedValue as Float
                            invalidate()
                        }
                        doOnEnd { reset() }
                        start()
                    }
                }
            }
        })
    }

    private fun restoreViewport() {
        web.clipToOutline = false
        web.outlineProvider = ViewOutlineProvider.BACKGROUND
        web.translationY = 0f
        invalidate()
    }

    private fun fallback() {
        val callback = onState
        reset()
        callback?.invoke("fallback")
    }

    internal fun reset() {
        removeCallbacks(discardCapture)
        removeCallbacks(handoffTimeout)
        pending = null
        if (onState == null && backdrop == null) return
        onState = null
        resuming = null
        resumeFrame = null
        musicOverDetail = false
        removeCallbacks(timeout)
        stopAnimation()
        clearGesture()
        backdrop = null
        previewFade?.cancel()
        previewFade = null
        previewAlpha = 255
        preview = null
        offset = 0f
        anchor = Anchor.PEEK
        presenting = false
        contentReady = false
        locked = false
        atTop = true
        restoreAlpha = 0f
        restoreViewport()
    }

    internal fun clear() {
        playbackOrigin = null
        sheetBackdrops.evictAll()
        reset()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        music?.reset()
        // A captured background belongs to the original viewport only.
        sheetBackdrops.evictAll()
        if (onState != null) fallback() else reset()
    }

    private fun setOffset(offset: Float) {
        this.offset = offset.coerceIn(0f, web.height.toFloat())
        // The Web toolbar always includes the status inset. Reveal that part
        // continuously instead of changing DOM height at the expanded anchor.
        if (onState != null) {
            web.translationY = this.offset - clippedInset
            web.invalidateOutline()
        }
        invalidate()
    }

    private fun stopAnimation() {
        animator?.removeAllListeners()
        animator?.cancel()
        animator = null
    }

    private fun close() {
        if (anchor == Anchor.HIDDEN) return
        removeCallbacks(timeout)
        if (backdrop == null) {
            pending = null
            anchor = Anchor.HIDDEN
            postDelayed(timeout, 1000)
            onState?.invoke("closed")
            return
        }
        settle(Anchor.HIDDEN, 205)
    }

    private fun settle(target: Anchor, durationMs: Long) {
        stopAnimation()
        anchor = target
        val end = when (target) {
            Anchor.PEEK -> peek
            Anchor.FULL -> 0f
            Anchor.HIDDEN -> web.height.toFloat()
        }
        animator = ValueAnimator.ofFloat(offset, end).apply {
            duration = durationMs
            interpolator = if (target == Anchor.HIDDEN) PathInterpolator(0.4f, 0f, 1f, 1f)
                else PathInterpolator(0.2f, 0f, 0f, 1f)
            addUpdateListener { setOffset(it.animatedValue as Float) }
            doOnEnd {
                animator = null
                if (target == Anchor.HIDDEN) postDelayed(timeout, 1000)
                onState?.invoke(when (target) {
                    Anchor.FULL -> "expanded"
                    Anchor.PEEK -> "collapsed"
                    Anchor.HIDDEN -> "closed"
                })
            }
            start()
        }
    }

    override fun dispatchDraw(canvas: Canvas) {
        if (pageCovered) return
        if (music?.draw(canvas) { super.dispatchDraw(canvas) } == true) return
        if (musicOverDetail) return super.dispatchDraw(canvas)
        resumeFrame?.let {
            super.dispatchDraw(canvas)
            destination.set(web.left, web.top, web.right, web.bottom)
            paint.alpha = 255
            canvas.drawBitmap(it, null, destination, paint)
            return
        }
        val image = backdrop ?: return super.dispatchDraw(canvas)
        val progress = ((web.height - offset) / (web.height - peek)).coerceIn(0f, 1f)
        destination.set(web.left, web.top, web.right, web.bottom)
        if (restoreAlpha > 0f) {
            super.dispatchDraw(canvas)
            paint.alpha = (255 * restoreAlpha).roundToInt()
            canvas.drawBitmap(image, null, destination, paint)
            return
        }
        if (pending != null) super.dispatchDraw(canvas)
        paint.alpha = 255
        canvas.drawBitmap(image, null, destination, paint)
        canvas.drawColor((122 * progress).roundToInt() shl 24)
        if (pending == null) drawDetail(canvas)
        if (previewAlpha > 0) {
            val save = if (previewAlpha < 255) canvas.saveLayerAlpha(
                web.x, sheetTop, web.x + web.width, web.bottom.toFloat(), previewAlpha,
            ) else canvas.save()
            paint.color = surfaceColor
            val r = 28f * density
            canvas.drawRoundRect(web.x, sheetTop, web.x + web.width, web.bottom + r, r, r, paint)
            canvas.translate(web.x, sheetTop + inset - clippedInset)
            preview?.draw(canvas, image, previewAlpha)
            canvas.restoreToCount(save)
        }
        if (!locked) {
            val x = web.left + web.width / 2f
            val y = handleY
            val r = density * 2
            paint.color = muted
            paint.alpha = 128
            canvas.drawRoundRect(x - 8 * r, y - r, x + 8 * r, y + r, r, r, paint)
        }
    }

    // Replay the live footer strip without the sheet translation. Its timeline
    // and the native button overlay share the same viewport coordinates.
    private fun drawDetail(canvas: Canvas) {
        val top = miniPlayerTop?.plus(web.top)
        if (top == null || web.translationY == 0f) return super.dispatchDraw(canvas)
        canvas.save()
        canvas.clipRect(web.left, web.top, web.right, top)
        super.dispatchDraw(canvas)
        canvas.restore()
        canvas.save()
        canvas.clipRect(web.left, top, web.right, web.bottom)
        canvas.translate(0f, -web.translationY)
        super.dispatchDraw(canvas)
        canvas.restore()
    }

    internal var lastTouchUp = 0L
        private set
    private var tapX = 0f
    private var tapY = 0f
    private var tapping = false
    private var seriesTap: (() -> Unit)? = null

    // The WebView can dispatch click well after ACTION_UP. Match its pointerdown
    // measurement to this gesture without intercepting any events from WebView.
    internal fun prepareSeriesTap(x: Float, y: Float, start: () -> Unit) {
        if (!tapping || abs(x - tapX) > slop || abs(y - tapY) > slop) return
        if (lastTouchUp == 0L) seriesTap = start
        else if (SystemClock.uptimeMillis() - lastTouchUp < 150L) start()
    }

    internal fun cancelSeriesTap() {
        tapping = false
        seriesTap = null
    }

    private fun trackSeriesTap(event: MotionEvent) {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                seriesTap = null
                lastTouchUp = 0L
                tapping = backdrop == null && !musicOverDetail && !locked
                tapX = event.x - web.x
                tapY = event.y - web.y
            }
            MotionEvent.ACTION_MOVE, MotionEvent.ACTION_UP -> {
                if (event.actionMasked == MotionEvent.ACTION_UP) lastTouchUp = event.eventTime
                if (!tapping) return
                val dx = event.x - web.x - tapX
                val dy = event.y - web.y - tapY
                if (dx * dx + dy * dy > slop * slop ||
                    event.eventTime - event.downTime >= ViewConfiguration.getLongPressTimeout()
                ) return cancelSeriesTap()
                if (event.actionMasked == MotionEvent.ACTION_UP) {
                    val start = seriesTap
                    seriesTap = null
                    start?.invoke()
                }
            }
            MotionEvent.ACTION_CANCEL, MotionEvent.ACTION_POINTER_DOWN -> cancelSeriesTap()
        }
    }

    // Decide ownership once per gesture. Horizontal swipes and normal expanded
    // content scrolling stay with the WebView, including its nested controls.
    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        trackSeriesTap(event)
        if (music?.touch(event) == true) return true
        if (musicOverDetail) return super.dispatchTouchEvent(event)
        if (restoreAlpha > 0f && event.actionMasked == MotionEvent.ACTION_DOWN) reset()
        if (backdrop == null || locked) return super.dispatchTouchEvent(event)
        if (anchor == Anchor.HIDDEN || pending != null) return true
        // Native buttons intercept their own touches. Keep the seek gesture
        // with the DOM even if the finger leaves the footer during the drag.
        if (event.actionMasked == MotionEvent.ACTION_DOWN) {
            touchingMiniPlayer = miniPlayerTop?.let { event.y >= web.top + it } == true
        }
        if (touchingMiniPlayer) {
            val dy = web.translationY
            event.offsetLocation(0f, dy)
            val handled = super.dispatchTouchEvent(event)
            event.offsetLocation(0f, -dy)
            return handled
        }
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                clearGesture()
                downX = event.x
                downY = event.y
                startOffset = offset
                outside = event.y < sheetTop
                // The preview is non-interactive but can already be dragged or dismissed.
                onHandle = !outside && (!contentReady || event.y <= handleY + 26f * density)
                velocity = VelocityTracker.obtain().also { it.addMovement(event) }
                if (outside || onHandle) return true
            }
            MotionEvent.ACTION_MOVE -> {
                velocity?.addMovement(event)
                val dy = event.y - downY
                val dx = abs(event.x - downX)
                if (!dragging && !passed && !outside && maxOf(dx, abs(dy)) > slop) {
                    passed = dx >= abs(dy) || (!onHandle && (!atTop || (anchor == Anchor.FULL && dy < 0)))
                    if (!passed) {
                        if (!onHandle) {
                            val cancel = MotionEvent.obtain(event)
                            cancel.action = MotionEvent.ACTION_CANCEL
                            super.dispatchTouchEvent(cancel)
                            cancel.recycle()
                        }
                        stopAnimation()
                        startOffset = offset - dy.signForSlop()
                        dragging = true
                    }
                }
                if (dragging) setOffset(startOffset + dy)
                if (dragging || outside || onHandle) return true
            }
            MotionEvent.ACTION_POINTER_DOWN -> passed = true
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                val accept = event.actionMasked == MotionEvent.ACTION_UP
                val consume = dragging || outside || onHandle
                if (dragging) {
                    velocity?.computeCurrentVelocity(1000)
                    val speed = velocity?.yVelocity ?: 0f
                    val delta = event.y - downY
                    when {
                        !accept -> settle(anchor, 180)
                        offset > peek + 80 * density || (delta > slop && speed > 1600 * density) -> close()
                        delta < -40 * density || speed < -650 * density -> settle(Anchor.FULL, 190)
                        delta > 40 * density || speed > 650 * density -> settle(Anchor.PEEK, 190)
                        else -> settle(anchor, 180)
                    }
                } else if (outside && accept && event.y < sheetTop) close()
                clearGesture()
                if (consume) return true
            }
        }
        return super.dispatchTouchEvent(event)
    }

    private fun Float.signForSlop() = if (this > 0) slop.toFloat() else -slop.toFloat()

    private fun clearGesture() {
        velocity?.recycle()
        velocity = null
        dragging = false
        passed = false
        outside = false
        onHandle = false
    }
}
