package org.jellyfin.mobile.webapp

import android.view.View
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
 * This observer nudges Blink on resume and retries until a visual frame is committed.
 */
internal class WebViewCompositorRecovery(
    private val webView: WebView,
    private val videoProxyEnabled: Boolean,
    private val isOverlayCompositingActive: () -> Boolean,
    private val applyCompositing: (Boolean) -> Unit,
) : DefaultLifecycleObserver {
    private val scheduled = mutableListOf<Runnable>()
    private var resumeGeneration = 0L

    override fun onStart(owner: LifecycleOwner) {
        // The window surface is recreated here. Re-apply the overlay format before the first
        // draw so a resumed translucent window is not stuck on an opaque or black buffer.
        if (videoProxyEnabled && webView.isAttachedToWindow) applyCompositing(isOverlayCompositingActive())
    }

    override fun onResume(owner: LifecycleOwner) {
        if (!webView.isAttachedToWindow) return
        // The system pauses WebView rendering while the window is stopped.
        webView.onResume()
        webView.resumeTimers()
        cancel()
        val generation = ++resumeGeneration
        val immediate = Runnable { forceFrame() }
        scheduled += immediate
        webView.post(immediate)

        // Retry with backoff if the renderer or GPU context is still waking up from a freeze.
        for (delayMs in RETRY_DELAYS_MS) {
            val retry = Runnable { forceFrame() }
            scheduled += retry
            webView.postDelayed(retry, delayMs)
        }

        if (AndroidVersion.isAtLeastM) {
            webView.postVisualStateCallback(
                generation,
                object : WebView.VisualStateCallback() {
                    override fun onComplete(requestId: Long) {
                        if (requestId == resumeGeneration) cancel()
                    }
                },
            )
        }
    }

    override fun onPause(owner: LifecycleOwner) {
        cancel()
    }

    override fun onDestroy(owner: LifecycleOwner) {
        cancel()
        owner.lifecycle.removeObserver(this)
    }

    fun cancel() {
        resumeGeneration++
        for (runnable in scheduled) {
            webView.removeCallbacks(runnable)
        }
        scheduled.clear()
    }

    private fun forceFrame() {
        if (!webView.isAttachedToWindow) return
        val overlayVisible = videoProxyEnabled && isOverlayCompositingActive()
        if (videoProxyEnabled) applyCompositing(overlayVisible)
        // Do not clear the current frame first. A healthy page stays put; a discarded
        // display list gets the same nudge a tap would give it, without a black flash.
        webView.invalidate()
        (webView.parent as? View)?.invalidate()
        webView.evaluateJavascript(FORCE_COMPOSITOR_FRAME_JS, null)
        Timber.d("Forced WebView compositor frame after resume (overlay=%s)", overlayVisible)
    }

    private companion object {
        val RETRY_DELAYS_MS = longArrayOf(300L, 1000L, 2000L)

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
