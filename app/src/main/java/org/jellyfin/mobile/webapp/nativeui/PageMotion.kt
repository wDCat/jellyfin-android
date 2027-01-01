package org.jellyfin.mobile.webapp.nativeui

import android.animation.ValueAnimator
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.os.SystemClock
import android.view.MotionEvent
import android.view.PixelCopy
import android.view.View
import android.view.Window
import android.view.animation.LinearInterpolator
import android.view.animation.PathInterpolator
import android.webkit.WebView
import android.widget.FrameLayout
import androidx.core.animation.doOnEnd
import org.jellyfin.mobile.BuildConfig
import org.json.JSONException
import org.json.JSONObject
import timber.log.Timber
import kotlin.math.roundToInt

/** Card motion starts from the queued window buffer while the router prepares the next page. */
internal class PageMotion(
    private val window: Window,
    private val web: WebView,
    private val uiHost: FrameLayout,
    private val reply: (String, Int, Int) -> Unit,
) {
    // One bounded, document-local image. The router returns the originating
    // navigation token only for the matching history entry.
    private class Origin(
        val id: Int,
        val image: Bitmap,
        val navTop: Float,
        val card: RectF,
        val radius: Float,
        val surfaceColor: Int,
        val clipped: Boolean = false,
    )
    private var origin: Origin? = null
    // Reuse the bitmap already captured for Back, once, within this document.
    // The Web host supplies the original navigation token after checking scope.
    private class SeriesFrame(val id: Int, val image: Bitmap, val poster: RectF, val color: Int, val viewport: RectF)
    private var recent: SeriesFrame? = null
    private val expireFrame = Runnable { recent = null }
    private var active: Run? = null
    private val page = web.parent as DetailSheetLayout

    // The click confirms this short-lived preview through the normal start
    // message. If WebView suppresses the click, restore the original page.
    private var provisional: Run? = null
    private val unclaimed = Runnable { provisional?.finish() }

    fun prepareSeries(data: JSONObject) {
        val clipped = data.optJSONObject("titlePreview")?.optBoolean("card") == true
        if (active != null || data.optBoolean("returning") || !data.optBoolean("series") && !clipped) return
        val scale = web.width / data.getDouble("width").toFloat()
        val x = data.getDouble("touchX").toFloat() * scale
        val y = data.getDouble("touchY").toFloat() * scale
        if (!x.isFinite() || !y.isFinite()) return
        page.prepareSeriesTap(x, y) {
            if (active == null && web.isShown) {
                // This may run on ACTION_UP, outside the bridge exception handler.
                try {
                    start(data)
                    provisional = active
                    if (provisional != null) web.postDelayed(unclaimed, 400L)
                } catch (failure: JSONException) {
                    Timber.w(failure, "Invalid series preview")
                    cancel()
                } catch (failure: RuntimeException) {
                    Timber.w(failure, "Series preview failed")
                    cancel()
                }
            }
        }
    }

    fun forgetSeriesFrame() {
        page.cancelSeriesTap()
        web.removeCallbacks(expireFrame)
        recent = null
        active?.discardFrame()
    }

    fun reset() {
        forgetSeriesFrame()
        cancel()
        origin = null
    }

    fun start(data: JSONObject) {
        if (provisional?.token == data.getInt("id")) {
            web.removeCallbacks(unclaimed)
            provisional = null
            return
        }
        cancel()
        val run = Run(data.getInt("id"), data.getInt("color"))
        active = run
        run.begin(data)
    }

    fun commit(data: JSONObject) {
        active?.takeIf { it.token == data.optInt("id") }?.reveal(data)
    }

    fun cancel(id: Int? = null) {
        if (id == null) page.cancelSeriesTap()
        val run = active ?: return
        if (id == null || run.token == id) run.finish()
    }

    private inner class Run(val token: Int, val color: Int) : View(web.context) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        private val clip = Path()
        private val rect = RectF()
        private val surface = RectF()
        private val startTime = SystemClock.uptimeMillis()
        private val touchUp = page.lastTouchUp.takeIf { startTime - it in 0L..1500L }
        private val viewportWidth = web.width.toFloat()
        private var card = false
        private var returning = false
        private var preview: LibraryPreview? = null
        private var clippedCard = false
        private var openingSeries = false
        private var seriesPreview: SeriesPreview? = null
        private var showingSeriesPreview = false
        private var keepFrame = false
        private var replay: SeriesFrame? = null
        private var released = false
        private var cached = false
        private var titlePreview: SeriesPreview? = null
        private val openingTitle get() = titlePreview != null
        private val openingLibrary get() = preview != null
        // Keep WebView's first layout out of the fast part of the motion.
        private val revealAt get() = when {
            cached -> 0f
            openingSeries || openingTitle -> 0.9f
            openingLibrary -> 0.99f
            else -> 0.96f
        }
        private var entrance: Origin? = null
        private var poster: Bitmap? = null
        private var departure: Bitmap? = null
        private var posterSource: Rect? = null
        private var originalPoster: RectF? = null
        private var travel = 0f
        private var expansion = 0f
        private val viewport = RectF()
        private var radius = 0f
        private var mask = 0f
        private var imageAlpha = 1f
        private var animator: ValueAnimator? = null
        private var library: Origin? = null
        private val mapped = RectF()
        private val moveStart = RectF()
        private val destination = RectF()
        private var startRadius = 0f
        private var targetRadius = 0f
        private var retargetAt = 0f
        private var committed = false
        private var arrived = false
        private var drawn = false
        private var firstPosterDraw = true
        private val timeout = Runnable { finish() }
        private var preparingExpansion = false
        private var firstExpansionDraw = true
        private val expansionDeadline = Runnable { completeExpansion() }

        fun discardFrame() {
            keepFrame = false
            if (replay != null) {
                replay = null
                invalidate()
            }
        }

        private fun beginExpansion() {
            // The poster slot and loading layout are known at tap time. Keep
            // one timeline even if the router is still resolving the season.
            if (openingSeries || clippedCard) return animateExpansion()
            preparingExpansion = true
            if (openingLibrary) moveStart.set(rect)
            web.postDelayed(expansionDeadline, if (openingLibrary) 500L else 700L)
            animator = animateFrames(1000, { t -> expand(0.5f * t / (t + 0.55f)) }) {}
        }

        private fun completeExpansion() {
            if (!preparingExpansion) return
            preparingExpansion = false
            web.removeCallbacks(expansionDeadline)
            stopAnimator()
            animateExpansion()
        }

        private fun animateExpansion() {
            val current = expansion
            val remaining = 1f - current
            val duration = if (cached || replay != null) 320 else 380
            val timeLeft = (duration * remaining).toLong().coerceAtLeast(180L)
            animator = animateFrames(timeLeft, { t ->
                expand(current + remaining * t)
            }) {
                arrived = true
                handoff()
            }
        }

        private fun expand(progress: Float) {
            expansion = progress
            if (openingSeries) {
                travel = progress
                movePoster()
            } else if (openingLibrary) {
                rect.set(moveStart)
                rect.inset(-moveStart.width() * 0.15f * progress, -moveStart.height() * 0.15f * progress)
                mask = 0.24f * progress
                imageAlpha = (1f - 2.5f * progress).coerceAtLeast(0f)
            }
            if (progress >= revealAt) page.pageCovered = false
        }

        private fun bounds(area: JSONObject?, ratio: Float): RectF? {
            if (area == null || !ratio.isFinite() || ratio <= 0f) return null
            val x = area.getDouble("x").toFloat() * ratio
            val y = area.getDouble("y").toFloat() * ratio
            val w = area.getDouble("width").toFloat() * ratio
            val h = area.getDouble("height").toFloat() * ratio
            // CSS viewport dimensions can round past the last physical pixel.
            if (!(x >= 0 && y >= 0 && w >= 1 && h >= 1 && x + w <= web.width + 1 && y + h <= web.height + 1)) return null
            return RectF(x, y, x + w, y + h).takeIf { it.intersect(0f, 0f, web.width.toFloat(), web.height.toFloat()) }
        }

        fun begin(data: JSONObject) {
            val previous = recent
            recent = null
            web.removeCallbacks(expireFrame)
            val ratio = viewportWidth / data.getDouble("width").toFloat()
            val title = data.optJSONObject("titlePreview")
            if (title != null) {
                rect.set(bounds(title.optJSONObject("bounds"), ratio) ?: return finish())
                titlePreview = SeriesPreview(title, viewportWidth, ratio, color)
            }
            x = web.x
            y = if (openingTitle) web.top.toFloat() else web.y
            // A full-page preview also covers the native bottom bar hit targets.
            uiHost.addView(this, if (openingTitle) -1 else 0, FrameLayout.LayoutParams(web.width, web.height))
            web.postDelayed(timeout, if (data.has("preview") || openingTitle || data.has("seriesPreview")) 4000 else 1600)
            if (openingTitle) {
                // The title is in WebView coordinates, but the outgoing image
                // includes the native sheet and the dimmed page behind it.
                rect.offset(0f, web.translationY)
                viewport.set(0f, 0f, web.width.toFloat(), web.height.toFloat())
                if (!rect.intersect(viewport)) return finish()
                clippedCard = title?.optBoolean("card") == true
                if (clippedCard) {
                    origin = null
                } else {
                    val padding = resources.displayMetrics.density * 8f
                    rect.inset(-padding, -padding / 2f)
                }
                isClickable = true
                importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
                snapshot(if (clippedCard) RectF(rect) else null, if (clippedCard) navTop(data, ratio) else null)
                if (!clippedCard) beginExpansion()
                return
            }
            val area = data.optJSONObject("art")
            card = area != null
            returning = data.optBoolean("returning")
            if (!card && !returning) {
                animator = animateFrames(80, { mask = it }) { reply("covered", token, 0) }
                return
            }

            val from = bounds(area, ratio)
            val hintArea = data.optJSONObject("hint")
            val hint = bounds(hintArea, ratio)
            radius = area?.optDouble("radius", 0.0)?.toFloat()?.times(ratio) ?: 0f
            val hintRadius = hintArea?.optDouble("radius", 0.0)?.toFloat()?.times(ratio) ?: radius
            if (returning) {
                keepFrame = data.optBoolean("keepFrame")
                library = origin?.takeIf { it.id == data.optInt("originId", -1) }
                origin = null
                viewport.set(0f, 0f, web.width.toFloat(), web.height.toFloat())
                val source = from.takeUnless { library?.clipped == true }
                card = source != null
                if (source != null) {
                    rect.set(source)
                    setPosterTarget(hint ?: source, hintRadius)
                }
                return snapshot(source, null)
            }
            if (from == null) return finish()
            rect.set(from)
            data.optJSONObject("preview")?.let {
                preview = LibraryPreview(it, viewportWidth, ratio, color)
            }
            if (hint != null && data.optBoolean("series") && data.optBoolean("remember")) {
                openingSeries = true
                seriesPreview = data.optJSONObject("seriesPreview")?.let { SeriesPreview(it, viewportWidth, ratio, color) }
                replay = previous?.takeIf {
                    it.id == data.optInt("frameId", -1) && it.color == color &&
                        it.viewport.width() == web.width.toFloat() && it.viewport.height() == web.height.toFloat()
                }
                setPosterTarget(replay?.poster ?: hint, hintRadius)
            }
            if (openingLibrary || openingSeries) {
                // Keep taps off controls hidden behind the preview.
                isClickable = true
                importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
            }
            if (openingLibrary || data.optBoolean("remember")) {
                origin = null
                viewport.set(0f, 0f, web.width.toFloat(), web.height.toFloat())
                snapshot(from, navTop(data, ratio))
            } else capture(from)
            if (openingSeries) return // PixelCopy starts the timeline with a usable poster.
            if (openingLibrary) return beginExpansion()
            val initialTarget = RectF(from).apply {
                inset(-width() * 0.065f, -height() * 0.065f)
                offset(0f, -from.height() * 0.065f)
            }
            animator = animateFrames(210, { t ->
                move(from, initialTarget, t)
                mask = 0.24f * t
            }) {}
        }

        private fun navTop(data: JSONObject, ratio: Float): Float {
            val top = data.optDouble("navTop", Double.NaN).toFloat() * ratio
            return top.takeIf { it in (web.height * 0.65f)..web.height.toFloat() } ?: web.height.toFloat()
        }

        // Crop the moving poster out of the same buffer. A second PixelCopy
        // would contend with the first frames of the transition.
        private fun snapshot(from: RectF?, navTop: Float?) {
            val sourceRadius = radius
            val scale = minOf(1f, 1800f / maxOf(web.width, web.height))
            val bitmap = Bitmap.createBitmap(
                (web.width * scale).roundToInt().coerceAtLeast(1),
                (web.height * scale).roundToInt().coerceAtLeast(1),
                Bitmap.Config.ARGB_8888,
            )
            val offset = IntArray(2)
            web.getLocationInWindow(offset)
            if (openingTitle) offset[1] -= web.translationY.roundToInt()
            val bounds = Rect(offset[0], offset[1], offset[0] + web.width, offset[1] + web.height)
            PixelCopy.request(window, bounds, bitmap, { status ->
                if (active !== this || arrived) return@request
                if (status != PixelCopy.SUCCESS) {
                    if (openingSeries || clippedCard || returning) finish()
                    return@request
                }
                if (navTop != null && from != null) {
                    val saved = Origin(token, bitmap, navTop, from, sourceRadius, color, clipped = openingTitle)
                    if (!openingLibrary) origin = saved
                    if (!openingTitle) entrance = saved
                }
                if (openingTitle || returning) departure = bitmap
                // These transitions cover the whole viewport until the reveal.
                // Keep layout and image loading live underneath the snapshot.
                page.pageCovered = library != null ||
                    (openingLibrary || openingSeries || openingTitle) && expansion < revealAt
                if (card && from != null) {
                    originalPoster = from
                    val scaled = RectF(from.left * scale, from.top * scale, from.right * scale, from.bottom * scale)
                    posterSource = Rect().also(scaled::round)
                    poster = bitmap
                }
                if ((openingSeries || clippedCard) && animator == null) {
                    beginExpansion()
                    // Start a few milliseconds into the curve so this very draw
                    // moves the card, even when PixelCopy took several vsyncs.
                    animator?.currentPlayTime = 7L
                }
                invalidate()
                if (returning) reply("covered", token, 0)
            }, web.handler)
        }

        private fun capture(from: RectF) {
            val source = Rect().also(from::round)
            val location = IntArray(2)
            web.getLocationInWindow(location)
            source.offset(location[0], location[1])
            if (source.isEmpty || source.width().toLong() * source.height() > 2_000_000) return
            val bitmap = Bitmap.createBitmap(source.width(), source.height(), Bitmap.Config.ARGB_8888)
            PixelCopy.request(window, source, bitmap, { status ->
                if (active === this && status == PixelCopy.SUCCESS && !arrived) {
                    poster = bitmap
                    invalidate()
                }
            }, web.handler)
        }

        private fun move(from: RectF, to: RectF, t: Float) {
            rect.set(
                from.left + (to.left - from.left) * t,
                from.top + (to.top - from.top) * t,
                from.right + (to.right - from.right) * t,
                from.bottom + (to.bottom - from.bottom) * t,
            )
        }

        // Continue from the current frame when the router measures the poster
        // during entry or return.
        private fun setPosterTarget(to: RectF, endRadius: Float) {
            moveStart.set(rect)
            destination.set(to)
            startRadius = radius
            targetRadius = endRadius
            retargetAt = travel
        }

        private fun movePoster() {
            val progress = ((travel - retargetAt) / (1f - retargetAt)).coerceIn(0f, 1f)
            move(moveStart, destination, progress)
            radius = startRadius + (targetRadius - startRadius) * progress
        }

        fun reveal(data: JSONObject) {
            if (committed) return
            committed = true
            cached = data.optBoolean("cached") && !returning && (openingSeries || openingTitle || openingLibrary)
            if (cached) {
                web.removeCallbacks(expansionDeadline)
                page.pageCovered = false
            }
            if (openingTitle && data.optBoolean("reverse")) {
                preparingExpansion = false
                web.removeCallbacks(expansionDeadline)
                stopAnimator()
                if (origin?.id == token) origin = null
                arrived = false
                val current = expansion
                animator = animateFrames(280, { expansion = current * (1f - it) }) {
                    arrived = true
                    handoff()
                }
                return awaitPageDraw()
            }
            if (returning && data.optBoolean("missingTarget")) {
                // The list has changed. Do not animate to a stale card or
                // briefly restore a screenshot of the old scroll position.
                library = null
                page.pageCovered = false
                card = false
                poster = null
                originalPoster = null
            }
            if (card && !openingLibrary) {
                val ratio = viewportWidth / data.getDouble("width").toFloat()
                val area = data.optJSONObject("art")
                val to = bounds(area, ratio)
                val endRadius = area?.optDouble("radius", 0.0)?.toFloat()?.times(ratio) ?: 0f
                when {
                    to == null -> if (!returning) return finish()
                    !returning && !openingSeries -> settle(to, endRadius)
                    to != destination || endRadius != targetRadius -> {
                        if (travel < 0.98f) setPosterTarget(to, endRadius)
                        else if (openingSeries) settle(to, endRadius)
                    }
                }
            }
            if (!cached) {
                if (openingSeries) discardFrame()
                completeExpansion()
            }
            if (returning && library != null) collapse()
            awaitPageDraw()
        }

        private fun collapse() {
            val saved = library
            val image = departure
            val from = originalPoster
            if (keepFrame && saved != null && image != null && from != null) {
                recent = SeriesFrame(saved.id, image, from, color, viewport)
                web.postDelayed(expireFrame, 15_000L)
            }
            animator = animateFrames(350, { t ->
                travel = t
                if (card) movePoster()
                if (t >= revealAt) page.pageCovered = false
            }) {
                arrived = true
                handoff()
            }
        }

        // Queue the fence as soon as the DOM commits, so Chromium can prepare
        // the first visible frame while the native surface is still expanding.
        private fun awaitPageDraw() {
            web.postVisualStateCallback(token.toLong(), object : WebView.VisualStateCallback() {
                override fun onComplete(requestId: Long) {
                    if (active !== this@Run) return
                    web.postOnAnimation {
                        if (active !== this@Run) return@postOnAnimation
                        drawn = true
                        if (cached) {
                            completeExpansion()
                            invalidate()
                            if (BuildConfig.DEBUG) {
                                val ms = SystemClock.uptimeMillis() - startTime
                                android.util.Log.d("PageMotion", "Cached frame ready at ${ms}ms expansion=$expansion")
                            }
                        }
                        when {
                            returning && library == null -> collapse()
                            openingTitle || returning || card -> handoff()
                            else -> animator = animateFrames(180, { mask = 1f - it }, ::finish)
                        }
                    }
                }
            })
        }

        private fun settle(to: RectF, endRadius: Float) {
            // Retarget from the current frame, never jump back to the original bounds.
            arrived = false
            destination.set(to)
            targetRadius = endRadius
            val current = RectF(rect)
            val currentRadius = radius
            val startMask = mask
            val elapsed = SystemClock.uptimeMillis() - startTime
            val remaining = (330L - elapsed).coerceIn(105L, 265L)
            stopAnimator()
            animator = animateFrames(remaining, { t ->
                move(current, to, t)
                expansion = maxOf(expansion, t)
                radius = currentRadius + (endRadius - currentRadius) * t
                mask = startMask * (1f - t)
            }) {
                arrived = true
                handoff()
            }
        }

        // Motion and first draw run concurrently. Only the last crossfade waits for both.
        private fun handoff() {
            if (!arrived) return
            page.pageCovered = false
            if (!drawn) return
            if (cached && replay != null) {
                // Web starts the banner and play controls after viewreveal. Release
                // navigation and input now, fading just that header over the live grid.
                released = true
                isClickable = false
                reply("finished", token, 0)
                invalidate()
                animate().alpha(0f).setDuration(420L).setInterpolator(PathInterpolator(0.75f, 0f, 1f, 1f))
                    .withEndAction(::finish).start()
                return
            }
            if (cached && !showingSeriesPreview) return finish()
            if (openingSeries || returning || openingLibrary || openingTitle) {
                // Only layer opacity changes. Reuse the final display list.
                val fade = when {
                    returning -> 100L
                    openingSeries -> 120L
                    else -> 160L
                }
                animate().alpha(0f).setDuration(fade).setInterpolator(animator?.interpolator)
                    .withEndAction(::finish).start()
                return
            }
            if (poster == null) return finish()
            animator = animateFrames(65, { imageAlpha = 1f - it }, ::finish)
        }

        private fun stopAnimator() {
            animator?.removeAllListeners()
            animator?.cancel()
        }

        private fun animateFrames(millis: Long, frame: (Float) -> Unit, done: () -> Unit) =
            ValueAnimator.ofFloat(0f, 1f).apply {
                duration = millis
                interpolator = when {
                    preparingExpansion -> LinearInterpolator()
                    openingSeries && replay == null || clippedCard -> PathInterpolator(0.24f, 0.28f, 0.22f, 1f)
                    openingSeries || openingTitle || openingLibrary -> PathInterpolator(0.28f, 0.12f, 0.22f, 1f)
                    returning -> PathInterpolator(0.25f, 0f, 0.25f, 1f)
                    else -> PathInterpolator(0.2f, 0f, 0f, 1f)
                }
                addUpdateListener {
                    frame(it.animatedValue as Float)
                    invalidate()
                }
                doOnEnd { if (active === this@Run) done() }
                start()
            }

        private fun drawLibrary(canvas: Canvas, saved: Origin) {
            val top = saved.navTop
            paint.alpha = 255
            canvas.drawColor(color)
            canvas.save()
            canvas.clipRect(0f, 0f, width.toFloat(), top)
            canvas.drawBitmap(saved.image, null, viewport, paint)
            if (poster != null && !arrived) {
                // The library snapshot contains a second copy at the landing spot.
                paint.color = saved.surfaceColor
                canvas.drawRoundRect(saved.card, saved.radius, saved.radius, paint)
            }
            canvas.restore()
            drawSavedBar(canvas, saved, 1f - ((travel - 0.4f) / 0.6f).coerceIn(0f, 1f))
        }

        private fun drawSavedBar(canvas: Canvas, saved: Origin, progress: Float) {
            if (saved.navTop >= height || progress >= 1f) return
            canvas.save()
            canvas.translate(0f, (height - saved.navTop) * progress)
            canvas.clipRect(0f, saved.navTop, width.toFloat(), height.toFloat())
            paint.alpha = 255
            canvas.drawBitmap(saved.image, null, viewport, paint)
            canvas.restore()
        }

        // Map the entire outgoing page with its poster. The moving poster is
        // always exactly over the original pixels, so no cut-out or duplicate.
        private fun drawDeparture(canvas: Canvas) {
            val shrink = travel
            val image = departure
            if (image == null && !arrived) return
            val saved = library
            if (saved != null) drawLibrary(canvas, saved)
            else if (!drawn) canvas.drawColor(color)
            if (image == null || shrink >= 1f) return
            val from = originalPoster
            if (from != null) {
                val sx = rect.width() / from.width()
                val sy = rect.height() / from.height()
                val x = rect.left - from.left * sx
                val y = rect.top - from.top * sy
                mapped.set(x, y, x + width * sx, y + height * sy)
                val t = shrink * shrink
                surface.set(
                    mapped.left + (rect.left - mapped.left) * t, mapped.top + (rect.top - mapped.top) * t,
                    mapped.right + (rect.right - mapped.right) * t, mapped.bottom + (rect.bottom - mapped.bottom) * t,
                )
            } else if (saved != null) {
                // A clipped card or a scrolled detail has no whole poster to
                // move. Contract the page itself toward the visible card.
                mapped.set(viewport)
                val target = saved.card
                val scale = 0.35f * shrink
                mapped.inset(width * scale / 2, height * scale / 2)
                mapped.offset((target.centerX() - width / 2f) * scale, (target.centerY() - height / 2f) * scale)
                surface.set(
                    target.left * shrink, target.top * shrink,
                    width + (target.right - width) * shrink, height + (target.bottom - height) * shrink,
                )
            } else {
                mapped.set(viewport)
                mapped.inset(width * 0.1f * shrink, height * 0.1f * shrink)
                mapped.offset(0f, height * 0.18f * shrink)
                surface.set(mapped)
            }
            val corner = resources.displayMetrics.density * 28f * shrink
            clip.rewind()
            clip.addRoundRect(surface, corner, corner, Path.Direction.CW)
            canvas.save()
            canvas.clipPath(clip)
            paint.color = color
            paint.alpha = (145 * (1f - shrink)).roundToInt()
            canvas.drawRect(surface, paint)
            paint.alpha = (255 * (1f - shrink * shrink)).roundToInt()
            canvas.drawBitmap(image, null, mapped, paint)
            canvas.restore()
        }

        // Keep the library outside the expanding surface across the DOM swap.
        // Exclude the live navigation bar so its own slide-out remains visible.
        private fun drawEntrance(canvas: Canvas) {
            // WebView can draw the final poster long before the moving one arrives.
            // Keep just the destination covered until the two bounds coincide.
            if (!openingLibrary && committed && poster != null && !arrived) {
                paint.color = color
                canvas.drawRoundRect(destination, targetRadius, targetRadius, paint)
            }
            val saved = entrance ?: return
            if (!openingLibrary && (!committed || expansion >= 1f)) return
            val remaining = 1f - expansion
            val bottom = if (openingLibrary) saved.navTop else height.toFloat()
            surface.set(
                rect.left * remaining, rect.top * remaining,
                width + (rect.right - width) * remaining, bottom + (rect.bottom - bottom) * remaining,
            )
            val corner = radius * remaining
            clip.rewind()
            clip.addRoundRect(surface, corner, corner, Path.Direction.CW)
            if (openingLibrary && cached && drawn) {
                canvas.save()
                canvas.clipOutPath(clip)
                canvas.clipRect(0f, 0f, width.toFloat(), saved.navTop)
                paint.alpha = 255
                canvas.drawBitmap(saved.image, null, viewport, paint)
                canvas.restore()
                return
            }
            preview?.let {
                // The preview is opaque. Draw Home underneath it instead of
                // building a second inverse path mask for the same boundary.
                if (page.pageCovered) drawSavedBar(canvas, saved, 0f)
                if (expansion < 1f) {
                    canvas.save()
                    canvas.clipRect(0f, 0f, width.toFloat(), saved.navTop)
                    paint.alpha = 255
                    canvas.drawBitmap(saved.image, null, viewport, paint)
                    paint.color = color
                    paint.alpha = (mask * 255).roundToInt()
                    canvas.drawRect(viewport, paint)
                    canvas.restore()
                }
                canvas.save()
                canvas.clipPath(clip)
                if (preparingExpansion) {
                    drawExpandingCard(canvas, saved.image, saved.card)
                } else {
                    it.draw(canvas, saved.image, viewport, saved.navTop)
                }
                canvas.restore()
                return
            }
            canvas.save()
            canvas.clipRect(0f, 0f, width.toFloat(), saved.navTop)
            canvas.clipOutPath(clip)
            // Soften the last narrow strips of the outgoing library along the edges.
            paint.alpha = (255 * (remaining * 1.6f).coerceAtMost(1f)).roundToInt()
            canvas.drawBitmap(saved.image, null, viewport, paint)
            canvas.restore()
        }

        private fun drawSeries(canvas: Canvas, saved: Origin) {
            val frame = replay
            // Keep a displayed placeholder through the final crossfade so a
            // late WebView frame cannot replace it midway through the motion.
            val loading = seriesPreview?.takeIf {
                frame == null && (showingSeriesPreview || !drawn)
            }
            if (frame != null) {
                paint.alpha = 255
                canvas.drawBitmap(frame.image, null, viewport, paint)
            }
            if (loading != null) {
                showingSeriesPreview = true
                loading.draw(canvas, showPosterSlot = false)
            } else if (frame != null || drawn && expansion > revealAt) {
                // WebView rounds the viewport and poster edges independently.
                // Cover the fractional edge without moving the landing bounds.
                val padding = resources.displayMetrics.density
                surface.set(frame?.poster ?: destination)
                surface.inset(-padding, -padding)
                paint.color = color
                canvas.drawRect(surface, paint)
            } else {
                canvas.drawColor(color)
            }
            if (expansion >= 1f) return
            val remaining = 1f - expansion
            val source = saved.card
            surface.set(
                source.left * remaining, source.top * remaining,
                width + (source.right - width) * remaining, height + (source.bottom - height) * remaining,
            )
            val corner = radius * remaining
            clip.rewind()
            clip.addRoundRect(surface, corner, corner, Path.Direction.CW)
            canvas.save()
            canvas.clipOutPath(clip)
            paint.color = color
            canvas.drawRect(0f, saved.navTop, width.toFloat(), height.toFloat(), paint)
            canvas.clipRect(0f, 0f, width.toFloat(), saved.navTop)
            canvas.drawBitmap(saved.image, null, viewport, paint)
            canvas.restore()
            drawSavedBar(canvas, saved, expansion)
        }

        // Until the cache result is known, fill the opening with the tapped
        // artwork instead of flashing the placeholder grid over a warm page.
        private fun drawExpandingCard(canvas: Canvas, image: Bitmap, from: RectF) {
            val scale = maxOf(surface.width() / from.width(), surface.height() / from.height())
            val left = surface.centerX() - from.centerX() * scale
            val top = surface.centerY() - from.centerY() * scale
            mapped.set(left, top, left + width * scale, top + height * scale)
            paint.alpha = 255
            canvas.drawBitmap(image, null, mapped, paint)
        }

        // A clipped card expands in place. Keep the original pixels visible
        // through the first part of the reveal, including any occluding controls.
        private fun drawTitle(canvas: Canvas, preview: SeriesPreview) {
            if (expansion <= 0f) {
                departure?.let { canvas.drawBitmap(it, null, viewport, paint) }
                return
            }
            if (expansion >= 1f) {
                if (!cached || !drawn) preview.draw(canvas)
                return
            }
            val remaining = 1f - expansion
            surface.set(
                rect.left * remaining, rect.top * remaining,
                width + (rect.right - width) * remaining, height + (rect.bottom - height) * remaining,
            )
            val corner = minOf(surface.height() / 2f, resources.displayMetrics.density * 28f * remaining)
            clip.rewind()
            clip.addRoundRect(surface, corner, corner, Path.Direction.CW)
            if (cached && drawn) {
                canvas.save()
                canvas.clipOutPath(clip)
                departure?.let { canvas.drawBitmap(it, null, viewport, paint) }
                canvas.drawColor((64 * expansion).roundToInt() shl 24)
                canvas.restore()
                return
            }
            departure?.let { canvas.drawBitmap(it, null, viewport, paint) }
            canvas.drawColor((64 * expansion).roundToInt() shl 24)
            canvas.save()
            canvas.clipPath(clip)
            val image = departure
            if (preparingExpansion && image != null) drawExpandingCard(canvas, image, rect)
            else preview.draw(canvas)
            if (clippedCard && image != null && expansion < 0.3f) {
                paint.alpha = (255 * (1f - expansion / 0.3f)).roundToInt()
                canvas.drawBitmap(image, null, viewport, paint)
                paint.alpha = 255
            }
            canvas.restore()
        }

        override fun dispatchTouchEvent(event: MotionEvent): Boolean {
            if (!released) return super.dispatchTouchEvent(event)
            // A scroll or tap must never move the live page behind a static header.
            animate().cancel()
            alpha = 0f
            post { finish() }
            return false
        }

        override fun onDraw(canvas: Canvas) {
            if (released) {
                val frame = replay ?: return
                canvas.clipRect(0f, 0f, width.toFloat(), frame.poster.bottom)
                paint.alpha = 255
                canvas.drawBitmap(frame.image, null, viewport, paint)
                return
            }
            val saved = entrance
            if (BuildConfig.DEBUG && firstExpansionDraw && expansion > 0f && (openingTitle || saved != null)) {
                firstExpansionDraw = false
                val now = SystemClock.uptimeMillis()
                val boot = SystemClock.elapsedRealtime()
                android.util.Log.d(
                    "PageMotion",
                    "First expansion id=$token upBoot=${touchUp?.let { boot - (now - it) }} " +
                        "upToStart=${touchUp?.let { startTime - it }} startToDraw=${now - startTime} " +
                        "drawBoot=$boot expansion=$expansion replay=${replay != null} clipped=$clippedCard",
                )
            }
            titlePreview?.let { return drawTitle(canvas, it) }
            if (returning) {
                drawDeparture(canvas)
            } else if (openingSeries) {
                drawSeries(canvas, saved ?: return)
            } else if (openingLibrary) {
                drawEntrance(canvas)
                if (preparingExpansion) return
            } else if (card) {
                drawEntrance(canvas)
                val spread = (mask * 3f).coerceIn(0f, 1f)
                surface.set(
                    rect.left * (1 - spread), rect.top * (1 - spread),
                    rect.right + (width - rect.right) * spread, rect.bottom + (height - rect.bottom) * spread,
                )
                paint.color = color
                paint.alpha = (mask * 255).roundToInt()
                val corner = radius * (1 - spread)
                canvas.drawRoundRect(surface, corner, corner, paint)
            } else {
                canvas.drawColor((color and 0xffffff) or ((mask * 255).roundToInt() shl 24))
            }
            val bitmap = poster ?: return
            paint.alpha = (imageAlpha * 255).roundToInt()
            clip.rewind()
            val bottom = if (openingSeries && saved != null) {
                // The bottom bar may occlude the last few pixels of a Home tile.
                val visible = ((saved.navTop - saved.card.top) / saved.card.height()).coerceIn(0f, 1f)
                rect.top + rect.height() * visible
            } else rect.bottom
            clip.addRoundRect(rect.left, rect.top, rect.right, bottom, radius, radius, Path.Direction.CW)
            canvas.save()
            canvas.clipPath(clip)
            canvas.drawBitmap(bitmap, posterSource, rect, paint)
            canvas.restore()
            if (BuildConfig.DEBUG && firstPosterDraw) {
                firstPosterDraw = false
                val elapsed = (SystemClock.uptimeMillis() - startTime).toInt()
                post { reply("artworkDraw", token, elapsed) }
            }
        }

        fun finish() {
            if (active !== this) return
            active = null
            web.removeCallbacks(unclaimed)
            provisional = null
            page.pageCovered = false
            web.removeCallbacks(timeout)
            web.removeCallbacks(expansionDeadline)
            preparingExpansion = false
            animate().cancel()
            stopAnimator()
            library = null
            entrance = null
            uiHost.removeView(this)
            poster = null
            departure = null
            replay = null
            if (!released) reply("finished", token, 0)
        }
    }
}
