package org.jellyfin.mobile.webapp.nativeui

import android.app.Activity
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Paint
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.util.TypedValue
import android.view.ContextThemeWrapper
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowInsets
import android.webkit.WebView
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.graphics.applyCanvas
import androidx.core.graphics.createBitmap
import androidx.core.graphics.drawable.toDrawable
import androidx.core.view.doOnPreDraw
import androidx.core.view.isVisible
import androidx.core.widget.NestedScrollView
import com.google.android.material.bottomsheet.BottomSheetDialog
import org.jellyfin.mobile.R
import org.json.JSONObject
import kotlin.math.roundToInt

internal class MaterialControls(
    activity: Activity,
    private val web: WebView,
    private val uiHost: FrameLayout,
    private val reply: (String, Int, Int) -> Unit,
) {
    private val context = ContextThemeWrapper(activity, R.style.AppTheme_Settings)
    private var bar: LinearLayout? = null
    private var nav: JSONObject? = null
    private var dialog: BottomSheetDialog? = null
    private var sheetId = 0
    private var mini: FrameLayout? = null
    private val detail = web.parent as DetailSheetLayout
    private fun dp(n: Int) = (n * context.resources.displayMetrics.density).roundToInt()

    // The page draws its original acrylic backdrop, symbols and animated selection indicator.
    // Keep the native touch and accessibility targets transparent, including while pressed.
    private fun createBar() = LinearLayout(context).apply {
        repeat(3) { index ->
            val button = android.widget.Button(context).apply {
                background = null
                minimumWidth = 0
                minimumHeight = 0
                setOnClickListener {
                    nav?.let { reply("navigate", it.getInt("id"), index) }
                }
            }
            addView(button, LinearLayout.LayoutParams(0, MATCH_PARENT, 1f))
        }
        uiHost.addView(this)
    }

    fun navigation(data: JSONObject) {
        val labels = data.getJSONArray("labels")
        val active = data.getInt("active")
        require(labels.length() == 3 && active in 0..2 && data.getDouble("width") > 0)
        val view = bar ?: createBar().also { bar = it }
        nav = data
        view.layoutDirection = if (data.optBoolean("rtl")) View.LAYOUT_DIRECTION_RTL else View.LAYOUT_DIRECTION_LTR
        for (index in 0..2) {
            val button = view.getChildAt(index)
            button.contentDescription = labels.getString(index).take(60)
            button.isSelected = active == index
        }
        reposition()
        view.isVisible = true
        reply("bar", data.getInt("id"), 0)
    }

    fun reposition() {
        val data = nav ?: return
        val view = bar ?: return
        val scale = web.width / data.getDouble("width")
        fun pixels(key: String) = (data.optDouble(key, 0.0) * scale).roundToInt().coerceAtLeast(0)
        val height = pixels("height").coerceIn(dp(32), dp(128))
        view.layoutParams = FrameLayout.LayoutParams(web.width, height)
        view.x = web.x
        view.y = web.y + pixels("top").coerceAtMost((web.height - height).coerceAtLeast(0))
        view.setPadding(pixels("left"), 0, pixels("right"), 0)
    }

    fun hideNavigation() {
        bar?.isVisible = false
        nav = null
    }

    // Follow the measured controls, leaving the seek track and the acrylic
    // surface in the WebView. TalkBack continues to use the original DOM.
    fun miniPlayer(data: JSONObject) {
        hideMiniPlayer()
        val id = data.getInt("id")
        val scale = web.width / data.getDouble("width")
        val items = data.getJSONArray("items")
        if (items.length() !in 1..8 || !scale.isFinite() || scale <= 0) return
        val tint = data.getInt("tint")
        val layer = FrameLayout(context).apply {
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        }
        for (index in 0 until items.length()) {
            val bounds = items.getJSONArray(index)
            fun px(i: Int) = (bounds.getDouble(i) * scale).roundToInt()
            val left = px(0)
            val top = px(1)
            val right = px(2)
            val bottom = px(3)
            if (left < 0 || top < 0 || right > web.width || bottom > web.height ||
                right <= left || bottom <= top || bottom - top > dp(100)
            ) continue
            val indexInPlayer = bounds.getInt(4)
            val button = object : View(context) {
                private var downY = 0f
                override fun onTouchEvent(event: MotionEvent): Boolean {
                    if (event.actionMasked == MotionEvent.ACTION_DOWN) downY = event.rawY
                    if (indexInPlayer == 0 && event.actionMasked == MotionEvent.ACTION_UP && downY - event.rawY > dp(32)) {
                        isPressed = false
                        performClick()
                        return true
                    }
                    return super.onTouchEvent(event)
                }
            }
            button.background = android.graphics.drawable.RippleDrawable(
                ColorStateList.valueOf((tint and 0xffffff) or 0x28000000), null,
                GradientDrawable().apply {
                    cornerRadius = dp(16).toFloat()
                    setColor(Color.WHITE)
                },
            )
            button.setOnClickListener { if (mini === layer) reply("mini.click", id, indexInPlayer) }
            layer.addView(button, FrameLayout.LayoutParams(right - left, bottom - top).apply {
                gravity = Gravity.LEFT or Gravity.TOP
                leftMargin = left + web.left
                topMargin = top + web.top
            })
        }
        detail.miniPlayerTop = (data.getDouble("top") * scale).roundToInt().coerceIn(0, web.height)
        mini = layer
        uiHost.addView(layer, MATCH_PARENT, MATCH_PARENT)
    }

    fun hideMiniPlayer() {
        mini?.let { uiHost.removeView(it) }
        mini = null
        detail.miniPlayerTop = null
    }

    fun sheet(data: JSONObject) {
        val items = data.getJSONArray("items")
        require(items.length() in 1..64)
        val theme = data.getJSONObject("theme")
        val grid = data.optBoolean("library")
        val id = data.getInt("id")
        dismiss()
        val sheet = BottomSheetDialog(context)
        val surface = GradientDrawable().apply {
            setColor(theme.getInt("container"))
            val r = dp(28).toFloat()
            if (grid) {
                cornerRadius = r
                setStroke(dp(1), theme.getInt("outlineVariant"))
            } else {
                cornerRadii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f)
            }
        }
        val column = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            val side = dp(if (grid) 14 else 12)
            setPadding(side, dp(10), side, dp(if (grid) 14 else 20))
            layoutDirection = if (data.optBoolean("rtl")) View.LAYOUT_DIRECTION_RTL else View.LAYOUT_DIRECTION_LTR
        }
        column.addView(View(context).apply {
            background = GradientDrawable().apply {
                setColor(theme.getInt("muted"))
                cornerRadius = dp(2).toFloat()
            }
        }, LinearLayout.LayoutParams(dp(if (grid) 32 else 36), dp(4)).apply {
            gravity = Gravity.CENTER_HORIZONTAL
            if (grid) bottomMargin = dp(14)
        })
        val title = data.optString("title").take(200)
        if (title.isNotBlank()) sheet.setTitle(title)
        if (!grid && title.isNotBlank()) {
            column.addView(TextView(context).apply {
                text = title
                textSize = 20f
                setTextColor(theme.getInt("text"))
                setPadding(dp(16), dp(18), dp(16), dp(12))
                isAccessibilityHeading = true
            })
        }
        var selection = -1
        var row = column
        for (index in 0 until items.length()) {
            if (grid && index % 3 == 0) {
                row = libraryRow()
                column.addView(row, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
                    if (index > 0) topMargin = dp(10)
                })
            }
            val item = items.getJSONObject(index)
            val cell = choice(item, theme, grid)
            cell.setOnClickListener {
                selection = index
                sheet.dismiss()
            }
            if (grid) {
                row.addView(cell, LinearLayout.LayoutParams(0, 0).apply {
                    if (row.childCount > 0) marginStart = dp(10)
                })
            } else {
                row.addView(cell, MATCH_PARENT, WRAP_CONTENT)
            }
        }
        val scroll = NestedScrollView(context).apply {
            background = surface
            clipToOutline = true
            addView(column, MATCH_PARENT, WRAP_CONTENT)
        }
        if (grid) {
            // The dialog already reserves Android's navigation inset. Align the
            // floating panel to the actual Web bar, including custom CSS scaling.
            val systemBottom = uiHost.rootWindowInsets?.getInsets(WindowInsets.Type.navigationBars())?.bottom ?: 0
            val barTop = bar?.takeIf { it.isVisible }?.y?.roundToInt()
                ?: (uiHost.height - systemBottom - dp(64))
            val gap = (uiHost.height - barTop - systemBottom).coerceAtLeast(0) + dp(10)
            val side = maxOf(dp(12), (web.width - dp(640)) / 2)
            sheet.setContentView(FrameLayout(context).apply {
                setPadding(side, 0, side, gap)
                addView(scroll, MATCH_PARENT, WRAP_CONTENT)
                setOnClickListener { sheet.cancel() }
            })
        } else {
            sheet.setContentView(scroll)
        }
        // BottomSheetBehavior installs its own opaque shape during the first layout.
        // Clear it afterwards so the live navigation bar shows through the spacer.
        sheet.findViewById<View>(com.google.android.material.R.id.design_bottom_sheet)?.doOnPreDraw {
            it.background = null
            it.elevation = 0f
        }
        sheet.behavior.maxHeight = (web.height * 0.85f).roundToInt()
        sheet.behavior.peekHeight = (web.height * 0.65f).roundToInt()
        sheet.setOnDismissListener {
            if (dialog === sheet) {
                dialog = null
                reply("selected", id, selection)
            }
        }
        dialog = sheet
        sheetId = id
        sheet.show()
        reply("shown", id, 0)
    }

    // Keep all three columns centered, including the empty slots in the last row.
    private fun libraryRow() = object : LinearLayout(context) {
        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val rowWidth = MeasureSpec.getSize(widthMeasureSpec)
            val gaps = 2 * dp(10)
            val size = ((rowWidth - gaps) / 3).coerceIn(0, dp(104))
            val inset = ((rowWidth - 3 * size - gaps) / 2).coerceAtLeast(0)
            setPadding(inset, 0, inset, 0)
            for (index in 0 until childCount) {
                getChildAt(index).layoutParams.apply {
                    width = size
                    height = size
                }
            }
            super.onMeasure(widthMeasureSpec, heightMeasureSpec)
        }
    }

    // Use the same ligatures and FILL axis as the Web Material 3 library sheet.
    private fun libraryIcon(name: String, selected: Boolean, tint: Int): Drawable? {
        val symbol = when (name) {
            "album", "audiotrack" -> "music_note"
            "book", "folder", "live_tv", "menu_book", "movie", "music_note", "music_video",
            "photo", "queue", "quiz", "theaters", "tv", "video_library", "videocam" -> name
            else -> return context.getDrawable(R.drawable.ic_native_media)?.mutate()?.apply { setTint(tint) }
        }
        val size = dp(24)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            typeface = context.resources.getFont(R.font.material_navigation_symbols)
            if (selected) fontVariationSettings = "'FILL' 1"
            textSize = size.toFloat()
            textAlign = Paint.Align.CENTER
            color = tint
        }
        return createBitmap(size, size).applyCanvas {
            val baseline = (size - paint.ascent() - paint.descent()) / 2f
            drawText(symbol, size / 2f, baseline, paint)
        }.toDrawable(context.resources)
    }

    private fun choice(item: JSONObject, theme: JSONObject, grid: Boolean): View {
        val selected = item.optBoolean("selected")
        val tint = theme.getInt(if (grid || selected) "onAccent" else "text")
        val label = TextView(context).apply {
            text = (if (selected && !grid) "✓  " else "") + item.getString("label").take(400)
            setTextColor(tint)
            if (grid) {
                gravity = Gravity.CENTER
                textSize = 13f
                includeFontPadding = false
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
                setAutoSizeTextTypeUniformWithConfiguration(10, 13, 1, TypedValue.COMPLEX_UNIT_SP)
                val icon = libraryIcon(item.optString("icon"), selected, tint)
                icon?.setBounds(0, 0, dp(24), dp(24))
                setCompoundDrawables(null, icon, null, null)
                compoundDrawablePadding = dp(6)
            } else {
                gravity = Gravity.START or Gravity.CENTER_VERTICAL
                textSize = 16f
                minHeight = dp(52)
                setPadding(dp(16), dp(10), dp(8), dp(10))
            }
        }
        val cell = if (grid) {
            FrameLayout(context).apply {
                setPadding(dp(6), dp(6), dp(6), dp(6))
                addView(label, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.CENTER))
            }
        } else {
            label
        }
        cell.isSelected = selected
        val fill = GradientDrawable().apply {
            cornerRadius = dp(if (grid) 16 else 20).toFloat()
            setColor(if (grid || selected) theme.getInt("accent") else Color.TRANSPARENT)
            if (grid) setStroke(dp(1), theme.getInt(if (selected) "primary" else "outlineVariant"))
        }
        cell.background = android.graphics.drawable.RippleDrawable(
            ColorStateList.valueOf((tint and 0xffffff) or 0x25000000), fill, null,
        )
        return cell
    }

    fun dismiss(id: Int? = null) {
        if (id != null && id != sheetId) return
        val current = dialog
        dialog = null
        current?.dismiss()
    }

    fun clear() {
        hideMiniPlayer()
        dismiss()
        hideNavigation()
    }
}
