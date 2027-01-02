package org.jellyfin.mobile.player.videoproxy

import android.content.Context
import androidx.annotation.StringRes
import org.jellyfin.mobile.R

internal enum class GpuBenchmarkTier(val id: String, @StringRes val label: Int) {
    FAST("performance", R.string.gpu_bench_tier_fast),
    BALANCED("balanced", R.string.gpu_bench_tier_balanced),
    QUALITY("quality", R.string.gpu_bench_tier_quality),
    ULTRA("ultra", R.string.gpu_bench_tier_ultra),
}

internal data class GpuBenchmarkPreset(val mode: String, val tier: GpuBenchmarkTier) {
    fun displayName(context: Context) =
        context.getString(R.string.gpu_bench_preset_name, mode, context.getString(tier.label))
}
