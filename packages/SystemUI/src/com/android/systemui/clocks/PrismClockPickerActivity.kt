/*
 * SPDX-License-Identifier: Apache-2.0
 */
package com.android.systemui.clocks

import android.app.Activity
import android.content.Context
import android.graphics.Typeface
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.UserHandle
import android.provider.Settings
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.AdapterView
import android.widget.BaseAdapter
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import com.android.systemui.res.R

/**
 * Picker for the bundled lock-screen clock styles.
 *
 * The Penguin clock library ships [ClockStyle.STYLE_COUNT] layouts and persists the selection in
 * [ClockStyle.CLOCK_STYLE_KEY]. Until now the only writer was a Prism theme package, so a user
 * without a .prism bundle could never change the clock. This activity is that missing entry point:
 * it lists every bundled layout, previews the selected one live and writes the setting, which the
 * lock-screen host picks up through its TunerService tunable.
 *
 * It lives in SystemUI because previewing a style means inflating the real ClockStyle resources;
 * Settings only needs to launch it, protected by a signature permission.
 */
class PrismClockPickerActivity : Activity() {

    private lateinit var previewHost: FrameLayout
    private lateinit var list: ListView
    private var currentStyle = DEFAULT_STYLE
    private var preview: ClockStyle? = null

    /** Style the preview currently shows, so a repeated pick does not inflate a second clock. */
    private var renderedStyle = Int.MIN_VALUE
    private val previewHandler = Handler(Looper.getMainLooper())
    private val previewRunnable = Runnable { renderPreviewNow() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.setBackgroundDrawableResource(android.R.color.black)
        currentStyle = readStyle()
        setResult(RESULT_CANCELED)

        val root =
            LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setBackgroundColor(BACKGROUND)
                setPadding(dp(16), dp(8), dp(16), dp(8))
            }

        previewHost =
            FrameLayout(this).apply {
                setBackgroundColor(PREVIEW_BACKGROUND)
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(180))
            }
        root.addView(previewHost)

        list =
            ListView(this).apply {
                adapter = StyleAdapter(this@PrismClockPickerActivity)
                dividerHeight = dp(1)
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
                onItemClickListener =
                    AdapterView.OnItemClickListener { _, _, position, _ -> applyStyle(position) }
            }
        root.addView(list)

        setContentView(root)
        renderPreviewNow()
        list.setSelection(currentStyle)
    }

    override fun onDestroy() {
        previewHandler.removeCallbacks(previewRunnable)
        preview = null
        super.onDestroy()
    }

    private fun readStyle(): Int =
        runCatching {
                Settings.Secure.getIntForUser(
                    contentResolver,
                    ClockStyle.CLOCK_STYLE_KEY,
                    DEFAULT_STYLE,
                    UserHandle.USER_CURRENT,
                )
            }
            .getOrDefault(DEFAULT_STYLE)
            .coerceIn(0, (ClockStyle.STYLE_COUNT - 1).coerceAtLeast(0))

    private fun applyStyle(style: Int) {
        if (style !in 0 until ClockStyle.STYLE_COUNT) return
        currentStyle = style
        runCatching {
            Settings.Secure.putIntForUser(
                contentResolver,
                ClockStyle.CLOCK_STYLE_KEY,
                style,
                UserHandle.USER_CURRENT,
            )
        }
        // A manual pick owns the style from now on; PrismClockThemeStartable reads this marker
        // and stops applying the clock section of the active pack.
        getSharedPreferences(CLOCK_THEME_PREFS, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_USER_PICKED_STYLE, true)
            .apply()
        (list.adapter as? BaseAdapter)?.notifyDataSetChanged()
        list.setSelection(style)
        // Inflation is the expensive part; coalesce fast taps into one preview.
        schedulePreview()
        setResult(RESULT_OK)
    }

    /**
     * The preview is a detached-then-added [ClockStyle]; it reads the persisted style on inflation,
     * so it must be re-created after the setting changes instead of being flipped in place.
     */
    private fun schedulePreview() {
        previewHandler.removeCallbacks(previewRunnable)
        previewHandler.postDelayed(previewRunnable, PREVIEW_DEBOUNCE_MS)
    }

    private fun renderPreviewNow() {
        previewHandler.removeCallbacks(previewRunnable)
        if (currentStyle == renderedStyle) return
        renderedStyle = currentStyle
        previewHost.removeAllViews()
        preview = null

        if (currentStyle == DEFAULT_STYLE) {
            previewHost.addView(
                TextView(this).apply {
                    text = getString(R.string.prism_clock_picker_default_preview)
                    gravity = Gravity.CENTER
                    setTextColor(TEXT_COLOR)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                }
            )
            return
        }

        val view =
            layoutInflater.inflate(R.layout.keyguard_clock_style, previewHost, false)
                as? ClockStyle ?: return
        previewHost.addView(
            view,
            FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    Gravity.CENTER,
                )
                .apply { topMargin = dp(8); bottomMargin = dp(8) },
        )
        preview = view
    }

    private fun label(style: Int): String {
        if (style == DEFAULT_STYLE) return getString(R.string.prism_clock_picker_default)
        val entry =
            runCatching { resources.getResourceEntryName(ClockStyle.layoutForStyle(style)) }
                .getOrNull() ?: return "Style $style"
        return entry.removePrefix("keyguard_clock_").replace('_', ' ').uppercase()
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private inner class StyleAdapter(private val host: Context) : BaseAdapter() {
        override fun getCount(): Int = ClockStyle.STYLE_COUNT

        override fun getItem(position: Int): Any = position

        override fun getItemId(position: Int): Long = position.toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
            val row =
                (convertView as? TextView)
                    ?: TextView(host).apply {
                        setPadding(dp(12), dp(14), dp(12), dp(14))
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
                    }
            row.text = label(position)
            if (position == currentStyle) {
                row.setTypeface(Typeface.DEFAULT_BOLD)
                row.setTextColor(ACCENT)
            } else {
                row.setTypeface(Typeface.DEFAULT)
                row.setTextColor(TEXT_COLOR)
            }
            return row
        }
    }

    companion object {
        private const val DEFAULT_STYLE = 0
        private const val PREVIEW_DEBOUNCE_MS = 120L
        internal const val CLOCK_THEME_PREFS = "prism_clock_theme"
        internal const val KEY_USER_PICKED_STYLE = "user_picked_style"
        private val BACKGROUND = 0xFF101014.toInt()
        private val PREVIEW_BACKGROUND = 0xFF050507.toInt()
        private val TEXT_COLOR = 0xFFE6E6E6.toInt()
        private val ACCENT = 0xFF8AB4F8.toInt()
    }
}
