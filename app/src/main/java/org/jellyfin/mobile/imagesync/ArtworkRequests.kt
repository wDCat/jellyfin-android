package org.jellyfin.mobile.imagesync

import android.net.Uri
import android.webkit.WebView
import org.json.JSONObject
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.roundToInt

internal val itemId = Regex("[0-9a-f]{32}")
internal val artTypes = listOf("Primary", "Thumb", "Logo", "Banner", "Backdrop")
private val imagePath = Regex("Items/([a-f0-9-]+)/Images/([a-z]+)(?:/([0-9]+))?", RegexOption.IGNORE_CASE)
private val accepted = setOf("tag", "quality", "fillwidth", "fillheight", "maxwidth", "height")

// Only the plain, versioned Jellyfin image variants we actually requested.
// Extra transforms (played badges, blurs, format overrides, etc.) stay on the normal path.
internal fun artworkKey(url: Uri, basePath: String): String? {
    val path = url.encodedPath ?: return null
    if (!path.startsWith(basePath)) return null
    val match = imagePath.matchEntire(path.removePrefix(basePath)) ?: return null
    val (raw, type, index) = match.destructured
    val id = raw.replace("-", "").lowercase()
    if (!itemId.matches(id)) return null
    val params = sortedMapOf<String, String>()
    for (name in url.queryParameterNames) {
        val key = name.lowercase()
        if (key !in accepted || key in params) return null
        params[key] = url.getQueryParameters(name).singleOrNull() ?: return null
    }
    if (params["tag"].isNullOrBlank()) return null
    return "$id/${type.lowercase()}/${index.ifEmpty { "0" }}?" +
        params.entries.joinToString("&") { (key, value) -> "$key=${Uri.encode(value)}" }
}

internal fun WebView.readArtworkProfile(user: String, autoSaver: Boolean, result: (String?) -> Unit) {
    require(itemId.matches(user))
    evaluateJavascript(
        """
        (() => {
          const get = key => localStorage.getItem('$user-imageDataSaver' + key);
          const saver = ($autoSaver || get('Enabled') === 'true') && get('ArtworkEnabled') !== 'false';
          return { width: innerWidth, height: innerHeight, dpr: devicePixelRatio,
            resize: screen.availWidth - innerWidth > 20, scale: saver ? Number(get('Scale')) || 50 : 100 };
        })()
        """.trimIndent(),
    ) { result(it?.takeIf { value -> value.startsWith("{") }) }
}

// Mirrors jellyfin-web cardbuilder, itemDetails, episodeSelector and imageDataSaver.
// Snapshot these inputs at the button press so the worker never needs a live WebView.
internal class ArtworkRequests(profile: JSONObject) {
    private val width = profile.getInt("width").coerceIn(1, 8192)
    private val height = profile.getInt("height").coerceIn(1, 8192)
    private val dpr = profile.getDouble("dpr").coerceIn(0.5, 8.0)
    private val scale = profile.getInt("scale").coerceIn(10, 100)
    private val screen = if (profile.optBoolean("resize") && width >= 100) width / 100 * 100 else width
    private val landscape = width > height * 1.3
    private val backdrop = listOf(480, 720, 1280, 1440, 1920, 2560, 3840, 5120, 7680)
        .minBy { abs(it - if (height > width) height * 16.0 / 9 else width.toDouble()) }

    private fun scale(value: Int): Int = minOf(value, maxOf(16, (value * scale / 100.0).roundToInt()))

    private fun columns(shape: String): Int = when (shape) {
        "banner" -> listOf(800, 1200, 2200).count { screen >= it } + 1
        "wide" -> listOf(420, 770, 1200, 1600, 2500).count { screen >= it } + 1
        else -> if (shape == "square" && screen < 500) 2
            else listOf(700, 800, 1200, 1400, 1600, 1920, 2200).count { screen >= it } + 3
    }

    private fun homeFraction(shape: String): Double = when {
        shape == "wide" -> when {
            landscape -> if (screen >= 1700) 0.185 else 0.233
            screen >= 1800 -> 0.235
            screen >= 1400 -> 0.3
            screen >= 760 -> 0.4
            screen >= 640 -> 0.56
            else -> 0.72
        }
        landscape -> if (screen >= 1700) 0.116 else 0.155
        screen >= 1400 -> 0.15
        screen >= 1200 -> 0.18
        screen >= 760 -> 0.23
        screen >= (if (shape == "square") 540 else 400) -> 0.315
        else -> 0.42
    }

    fun variants(id: String, kind: String, image: JSONObject): Set<String> = buildSet {
        val type = image.getString("Type")
        val index = image.getInt("Index")
        val tag = image.getString("Tag")
        require(itemId.matches(id) && type in artTypes && tag.isNotBlank() && index >= 0)
        val path = "Items/$id/Images/$type" + if (index == 0) "" else "/$index"
        fun variant(quality: Int, vararg dimensions: Pair<String, Int>) {
            val params = dimensions.joinToString("&") { (key, value) -> "$key=${scale(value.coerceAtLeast(1))}" }
            val q = if (scale < 100) minOf(75, quality) else quality
            add("$path?tag=${Uri.encode(tag)}&quality=$q&$params")
        }

        fun fill(w: Double, aspect: Double) = variant(
            96, "fillWidth" to ceil(w * dpr).toInt(), "fillHeight" to ceil(w / aspect * dpr).toInt(),
        )

        val episode = kind == "Episode"
        val primary = type == "Primary"
        val shape = when {
            type == "Banner" -> "banner"
            !primary || episode || kind == "MusicVideo" -> "wide"
            kind in listOf("MusicArtist", "MusicAlbum", "Audio", "AudioBook") -> "square"
            else -> "portrait"
        }
        val aspect = when {
            primary && image.optInt("Width") > 0 && image.optInt("Height") > 0 ->
                image.getDouble("Width") / image.getDouble("Height")
            shape == "wide" -> 16.0 / 9
            shape == "banner" -> 1000.0 / 185
            shape == "square" -> 1.0
            else -> 2.0 / 3
        }
        if (type == "Logo") {
            variant(90, "height" to (40 * dpr).roundToInt())
            return@buildSet
        }
        if (type == "Backdrop") {
            variant(80, "maxWidth" to (backdrop * dpr).roundToInt())
            if (index != 0) return@buildSet
        }
        fill((screen.toDouble() / columns(shape)).roundToInt().toDouble(), aspect)
        if (shape != "banner") fill((screen * homeFraction(shape)).roundToInt().toDouble(), aspect)
        if (primary) {
            fill(width * 0.25, aspect)
            val w = if (episode) 224 else 80
            val h = if (episode) 126 else 80
            variant(90, "fillWidth" to (w * dpr).roundToInt(), "fillHeight" to (h * dpr).roundToInt())
        }
        if (episode && (primary || type == "Thumb")) variant(85, "maxWidth" to (320 * dpr).roundToInt())
    }
}
