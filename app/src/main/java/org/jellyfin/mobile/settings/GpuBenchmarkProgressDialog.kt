package org.jellyfin.mobile.settings

import android.app.Activity
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.view.ContextThemeWrapper
import androidx.core.view.ViewCompat
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import org.jellyfin.mobile.R

internal fun gpuBenchmarkDialogBuilder(activity: Activity) =
    MaterialAlertDialogBuilder(ContextThemeWrapper(activity, R.style.AppTheme_Settings))

internal suspend fun <T> runWithGpuBenchmarkProgress(
    builder: MaterialAlertDialogBuilder,
    show: (MaterialAlertDialogBuilder) -> AlertDialog = { it.show() },
    onCancel: () -> Unit = {},
    work: suspend (onProgress: suspend (completed: Int?, total: Int) -> Unit) -> T,
): T = coroutineScope {
    val context = builder.context
    val phase = TextView(context).apply {
        setText(R.string.gpu_bench_preparing)
        ViewCompat.setAccessibilityLiveRegion(this, ViewCompat.ACCESSIBILITY_LIVE_REGION_POLITE)
    }
    val progress = ProgressBar(context, null, android.R.attr.progressBarStyleHorizontal).apply {
        isIndeterminate = true
    }
    val content = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        val padding = (24 * resources.displayMetrics.density).toInt()
        setPaddingRelative(padding, padding / 2, padding, 0)
        addView(phase)
        addView(progress, LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
    }
    fun cancelBenchmark() {
        onCancel()
        cancel()
    }
    val dialog = show(
        builder.setView(content)
            .setNegativeButton(android.R.string.cancel) { _, _ -> cancelBenchmark() }
            .setOnCancelListener { cancelBenchmark() },
    )
    dialog.setCanceledOnTouchOutside(false)
    try {
        withContext(Dispatchers.Default) {
            work { completed, total ->
                withContext(Dispatchers.Main) {
                    progress.isIndeterminate = completed == null || completed == 0
                    if (completed != null) {
                        phase.text = context.getString(R.string.gpu_bench_sampling, completed, total)
                        progress.max = total
                        progress.progress = completed
                    }
                }
            }
        }
    } finally {
        dialog.dismiss()
    }
}
