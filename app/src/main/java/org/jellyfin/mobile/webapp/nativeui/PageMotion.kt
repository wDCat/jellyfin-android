package org.jellyfin.mobile.webapp.nativeui

import android.animation.ValueAnimator
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.os.SystemClock
import android.view.PixelCopy
import android.view.View
import android.view.Window
import android.view.animation.PathInterpolator
import android.webkit.WebView
import android.widget.FrameLayout
import androidx.core.animation.doOnEnd
import org.jellyfin.mobile.BuildConfig
import org.json.JSONObject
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
    private var active: Run? = null
    private val page = web.parent as DetailSheetLayout

    fun reset() {
        cancel()
        origin = null
    }

    fun start(data: JSONObject) {
        cancel()
        val run = Run(data.getInt("id"), data.getInt("color"))
        active = run
        run.begin(data)
    }

    fun commit(data: JSONObject) {
        active?.takeIf { it.token == data.optInt("id") }?.reveal(data)
    }

    fun cancel(id: Int? = null) {
        val run = active ?: return
        if (id == null || run.token == id) run.finish()
    }

    private inner class Run(val token: Int, val color: Int) : View(web.context) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        private val clip = Path()
        private val rect = RectF()
        private val surface = RectF()
        private val startTime = SystemClock.uptimeMillis()
        private val viewportWidth = web.width.toFloat()
        private var card = false
        private var returning = false
        private var preview: LibraryPreview? = null
        private var openingSeries = false
        private var titlePreview: SeriesPreview? = null
        private val openingTitle get() = titlePreview != null
        private val openingLibrary get() = preview != null
        // The live series layout shows through halfway into the expansion.
        // Other previews can wait until the motion has almost settled.
        private val revealAt get() = when {
            openingSeries -> 0.5f
            openingTitle -> 0.9f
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
            web.postDelayed(timeout, if (data.has("preview") || openingTitle) 4000 else 1100)
            if (openingTitle) {
                // The title is in WebView coordinates, but the outgoing image
                // includes the native sheet and the dimmed page behind it.
                rect.offset(0f, web.translationY)
                viewport.set(0f, 0f, web.width.toFloat(), web.height.toFloat())
                if (!rect.intersect(viewport)) return finish()
                val clippedCard = title?.optBoolean("card") == true
                if (clippedCard) {
                    origin = null
                } else {
                    val padding = resources.displayMetrics.density * 8f
                    rect.inset(-padding, -padding / 2f)
                }
                isClickable = true
                importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
                snapshot(if (clippedCard) RectF(rect) else null, if (clippedCard) navTop(data, ratio) else null)
                return expandSeries()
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
                setPosterTarget(hint, hintRadius)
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
            if (openingLibrary) return expandLibrary(from)
            if (openingSeries) return expandSeries()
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
                    if (openingSeries || returning) finish()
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
            if (openingTitle && data.optBoolean("reverse")) {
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
            if (returning && library != null) collapse()
            awaitPageDraw()
        }

        private fun collapse() {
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
                        when {
                            returning && library == null -> collapse()
                            openingTitle || returning || card -> handoff()
                            else -> animator = animateFrames(180, { mask = 1f - it }, ::finish)
                        }
                    }
                }
            })
        }

        // Start on activation. Only artwork links have a poster to move.
        private fun expandSeries() {
            animator = animateFrames(420, { t ->
                travel = t
                if (openingSeries) movePoster()
                expansion = (t * 1.15f).coerceAtMost(1f)
                if (expansion >= revealAt) page.pageCovered = false
            }) {
                arrived = true
                handoff()
            }
        }

        // Start on activation. Only the final crossfade depends on WebView.
        private fun expandLibrary(from: RectF) {
            animator = animateFrames(380, { t ->
                expansion = t
                rect.set(from)
                rect.inset(-from.width() * 0.15f * t, -from.height() * 0.15f * t)
                mask = 0.24f * t
                imageAlpha = (1f - 2.5f * t).coerceAtLeast(0f)
                if (t >= revealAt) page.pageCovered = false
            }) {
                arrived = true
                handoff()
            }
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
                    openingSeries || openingTitle -> PathInterpolator(0.32f, 0f, 0.22f, 1f)
                    openingLibrary -> PathInterpolator(0.28f, 0f, 0.2f, 1f)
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
                it.draw(canvas, saved.image, viewport, saved.navTop)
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
            // Reveal the actual WebView layout inside the expanding card. Only
            // the moving poster needs a mask once the detail frame is ready.
            if (drawn && expansion > revealAt) {
                // WebView rounds the viewport and poster edges independently.
                // Cover the fractional edge without moving the landing bounds.
                val padding = resources.displayMetrics.density
                surface.set(destination)
                surface.inset(-padding, -padding)
                paint.color = color
                canvas.drawRect(surface, paint)
            } else {
                canvas.drawColor(color)
            }
            if (expansion >= 1f) return
            val remaining = 1f - expansion
            val from = saved.card
            surface.set(
                from.left * remaining, from.top * remaining,
                width + (from.right - width) * remaining, height + (from.bottom - height) * remaining,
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

        // The first frame needs neither a poster nor a completed PixelCopy.
        private fun drawTitle(canvas: Canvas, preview: SeriesPreview) {
            if (expansion <= 0f) {
                departure?.let { canvas.drawBitmap(it, null, viewport, paint) }
                return
            }
            if (expansion >= 1f) return preview.draw(canvas)
            val remaining = 1f - expansion
            surface.set(
                rect.left * remaining, rect.top * remaining,
                width + (rect.right - width) * remaining, height + (rect.bottom - height) * remaining,
            )
            val corner = minOf(surface.height() / 2f, resources.displayMetrics.density * 28f * remaining)
            clip.rewind()
            clip.addRoundRect(surface, corner, corner, Path.Direction.CW)
            departure?.let { canvas.drawBitmap(it, null, viewport, paint) }
            canvas.drawColor((64 * expansion).roundToInt() shl 24)
            canvas.save()
            canvas.clipPath(clip)
            preview.draw(canvas)
            canvas.restore()
        }

        override fun onDraw(canvas: Canvas) {
            titlePreview?.let { return drawTitle(canvas, it) }
            val saved = entrance
            if (returning) {
                drawDeparture(canvas)
            } else if (openingSeries) {
                drawSeries(canvas, saved ?: return)
            } else if (openingLibrary) {
                drawEntrance(canvas)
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
            page.pageCovered = false
            web.removeCallbacks(timeout)
            animate().cancel()
            stopAnimator()
            library = null
            entrance = null
            uiHost.removeView(this)
            poster = null
            departure = null
            reply("finished", token, 0)
        }
    }
}
