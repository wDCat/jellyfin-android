package org.jellyfin.mobile.player

import androidx.annotation.StringRes
import org.jellyfin.mobile.R

enum class VideoDecodingMode(@StringRes val titleRes: Int, @StringRes val summaryRes: Int) {
    FORCE_SOFTWARE(R.string.video_decode_force_software, R.string.video_decode_force_software_summary),
    PREFER_HARDWARE(R.string.video_decode_prefer_hardware, R.string.video_decode_prefer_hardware_summary),
    FORCE_HARDWARE(R.string.video_decode_force_hardware, R.string.video_decode_force_hardware_summary),
}
