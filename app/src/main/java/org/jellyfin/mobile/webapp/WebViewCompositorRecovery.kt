package org.jellyfin.mobile.webapp

import android.os.SystemClock
import android.view.View
import android.view.ViewTreeObserver
import android.webkit.WebView
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import org.jellyfin.mobile.utils.AndroidVersion
import timber.log.Timber

/**
 * Restores the WebView compositor after the activity window surface is destroyed.
 *
 * A long background drops the WebView GPU context or freezes the renderer process.
 * Video-proxy mode makes that visible: the page is transparent, the underlay is black,
 * and ExoPlayer's SurfaceView is a separate surface that still shows the last frame.
 * This observer wakes Chromium early in onStart, waits briefly for a committed visual
 * frame after stop->start, and only falls back to a JS compositor nudge if needed.
 */
internal class WebViewCompositorRecovery(
    private val webView: WebView,
    private val videoProxyEnabled: Boolean,
    private val isOverlayCompositingActive: () -> Boolean,
    private val applyCompositing: (Boolean, Boolean) -> Unit,
) : DefaultLifecycleObserver {
    private val scheduled = mutableListOf<Runnable>()
    private var resumeGeneration = 0L
    private var wasStopped = false
    private var preDrawListener: ViewTreeObserver.OnPreDrawListener? = null
    private var preDrawTimeout: Runnable? = null

    override fun onStart(owner: LifecycleOwner) {
        if (!webView.isAttachedToWindow) return
        // Wake Chromium while the window surface is being recreated so tiles are ready earlier.
        webView.onResume()
        webView.resumeTimers()
        // Only force a window format re-apply when a translucent video overlay is active;
        // forcing OPAQUE during normal browsing triggers a redundant relayout/redraw sync.
        if (videoProxyEnabled) {
            val overlayVisible = isOverlayCompositingActive()
            applyCompositing(overlayVisible, overlayVisible)
        }
    }

    override fun onResume(owner: LifecycleOwner) {
        if (!webView.isAttachedToWindow) return
        // Idempotent safety for pause->resume transitions that skip onStart.
        webView.onResume()
        webView.resumeTimers()
        val resumingFromStop = wasStopped
        wasStopped = false
        cancel()
        val generation = ++resumeGeneration

        if (AndroidVersion.isAtLeastM) {
            val resumeStartMs = SystemClock.uptimeMillis()
            if (resumingFromStop) {
                installPreDrawGate(generation, resumeStartMs)
            }
            webView.postVisualStateCallback(
                generation,
                object : WebView.VisualStateCallback() {
                    override fun onComplete(requestId: Long) {
                        if (requestId == resumeGeneration) {
                            val elapsedMs = SystemClock.uptimeMillis() - resumeStartMs
                            val wasGated = preDrawListener != null
                            Timber.d(
                                "WebView visual state committed after resume in %dms (gated=%s)",
                                elapsedMs,
                                wasGated,
                            )
                            releasePreDrawGate(invalidate = true)
                            cancel()
                        }
                    }
                },
            )
            // Only nudge Blink with JS if a healthy visual frame hasn't committed yet.
            for (delayMs in RETRY_DELAYS_MS) {
                val retry = Runnable { forceFrame() }
                scheduled += retry
                webView.postDelayed(retry, delayMs)
            }
        } else {
            val immediate = Runnable {
                if (webView.isAttachedToWindow) webView.invalidate()
            }
            val retry = Runnable { forceFrame() }
            scheduled += immediate
            scheduled += retry
            webView.post(immediate)
            webView.postDelayed(retry, LEGACY_REDRAW_DELAY_MS)
        }
    }

    override fun onPause(owner: LifecycleOwner) {
        cancel()
    }

    override fun onStop(owner: LifecycleOwner) {
        wasStopped = true
        cancel()
    }

    override fun onDestroy(owner: LifecycleOwner) {
        cancel()
        owner.lifecycle.removeObserver(this)
    }

    fun cancel() {
        resumeGeneration++
        releasePreDrawGate(invalidate = false)
        for (runnable in scheduled) {
            webView.removeCallbacks(runnable)
        }
        scheduled.clear()
    }

    private fun installPreDrawGate(generation: Long, resumeStartMs: Long) {
        val observer = webView.viewTreeObserver
        if (!observer.isAlive) return
        val listener = ViewTreeObserver.OnPreDrawListener { false }
        preDrawListener = listener
        observer.addOnPreDrawListener(listener)
        val timeout = Runnable {
            if (generation == resumeGeneration) {
                val elapsedMs = SystemClock.uptimeMillis() - resumeStartMs
                Timber.d("WebView resume pre-draw gate timed out after %dms", elapsedMs)
                releasePreDrawGate(invalidate = true)
            }
        }
        preDrawTimeout = timeout
        webView.postDelayed(timeout, PRE_DRAW_TIMEOUT_MS)
    }

    private fun releasePreDrawGate(invalidate: Boolean) {
        preDrawTimeout?.let(webView::removeCallbacks)
        preDrawTimeout = null
        val listener = preDrawListener ?: return
        preDrawListener = null
        val observer = webView.viewTreeObserver
        if (observer.isAlive) {
            observer.removeOnPreDrawListener(listener)
        }
        if (invalidate && webView.isAttachedToWindow) {
            webView.invalidate()
        }
    }

    private fun forceFrame() {
        if (!webView.isAttachedToWindow) return
        val overlayVisible = videoProxyEnabled && isOverlayCompositingActive()
        if (videoProxyEnabled) applyCompositing(overlayVisible, false)
        // Do not clear the current frame first. A healthy page stays put; a discarded
        // display list gets the same nudge a tap would give it, without a black flash.
        webView.invalidate()
        (webView.parent as? View)?.invalidate()
        webView.evaluateJavascript(FORCE_COMPOSITOR_FRAME_JS, null)
        Timber.d("Forced WebView compositor frame after resume (overlay=%s)", overlayVisible)
    }

    private companion object {
        const val PRE_DRAW_TIMEOUT_MS = 100L
        const val LEGACY_REDRAW_DELAY_MS = 300L
        val RETRY_DELAYS_MS = longArrayOf(150L, 600L, 1500L)

        // A layout read plus a composited transform wakes Blink after the renderer was frozen.
        // The transform is cleared in the same turn so it cannot stick if the frame is dropped.
        const val FORCE_COMPOSITOR_FRAME_JS = """
            (function() {
                var root = document.documentElement;
                if (!root) return;
                var transform = root.style.transform;
                root.style.transform = transform ? transform + ' translateZ(0)' : 'translateZ(0)';
                void root.offsetWidth;
                root.style.transform = transform;
                requestAnimationFrame(function() { void root.offsetWidth; });
            })();
        """
    }
}
