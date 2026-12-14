// SPDX-License-Identifier: Apache-2.0
package com.android.systemui.prism

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import com.android.systemui.res.R
import com.android.systemui.statusbar.phone.PhoneStatusBarView
import com.android.systemui.statusbar.policy.Clock
import kotlin.math.roundToInt

class PrismStatusBarController(private val statusBarView: PhoneStatusBarView) {

    companion object {
        private const val TAG = "PrismStatusBar"
        private const val ACTION_THEME_CHANGED = "org.prismengine.action.THEME_CHANGED"
    }

    private data class OriginalPlacement(
        val view: View, val parent: ViewGroup, val index: Int, val layoutParams: ViewGroup.LayoutParams,
    )

    private val context: Context = statusBarView.context
    private val originalPlacements = linkedMapOf<String, OriginalPlacement>()
    private var originalClockTextSizePx: Float = 0f
    private var originalClockTypeface: Typeface? = null
    private var originalClockLetterSpacing: Float = 0f
    private var originalClockFontFeatureSettings: String? = null
    private var originalClockAllCaps: Boolean = false
    private var originalClockBackground: Drawable? = null
    private var originalClockPadding: IntArray? = null
    private var originalCaptured: Boolean = false
    private var appliedGeneration: Long = Long.MIN_VALUE
    private var receiverRegistered: Boolean = false

    private val themeReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) { statusBarView.post { applyIfChanged(force = true) } }
    }

    fun attach() {
        captureOriginalsIfNeeded()
        if (!receiverRegistered) {
            runCatching {
                context.registerReceiver(themeReceiver, IntentFilter(ACTION_THEME_CHANGED), Context.RECEIVER_EXPORTED)
                receiverRegistered = true
            }
        }
        applyIfChanged(force = true)
    }

    fun detach() {
        if (receiverRegistered) {
            runCatching { context.unregisterReceiver(themeReceiver) }
            receiverRegistered = false
        }
        restoreOriginals()
    }

    fun applyIfChanged(force: Boolean = false) {
        val gen = if (PrismSystemTheme.isActive()) PrismSystemTheme.generation() else Long.MIN_VALUE
        if (!force && gen == appliedGeneration) return
        appliedGeneration = gen
        val spec = PrismSystemTheme.statusBar()
        if (spec == null || !spec.enabled) { restoreOriginals(); return }
        captureOriginalsIfNeeded()
        runCatching {
            applySurface(spec.surface)
            applyLayoutTopology(spec.layout)
            applyClockStyle(spec.clock)
            applyCarrierStyle(spec.carrier)
            applyNetworkTrafficStyle(spec.networkTraffic)
        }.onFailure { err ->
            Log.w(TAG, "Failed to apply Prism status bar spec; restoring native layout", err)
            restoreOriginals()
        }
    }

    private fun captureOriginalsIfNeeded() {
        if (originalCaptured) return
        originalCaptured = true
        val slotViews = mapOf(
            "clock" to statusBarView.findViewById<View>(R.id.clock),
            "carrier" to statusBarView.findViewById<View>(R.id.operator_name_frame),
            "notifications" to statusBarView.findViewById<View>(R.id.start_side_notif_and_chip_container),
            "network_traffic" to statusBarView.findViewById<View>(R.id.network_traffic_holder),
            "system_icons" to statusBarView.findViewById<View>(R.id.system_icons),
            "status_icons_only" to statusBarView.findViewById<View>(R.id.statusIcons),
        )
        for ((slot, view) in slotViews) {
            val parent = view?.parent as? ViewGroup ?: continue
            originalPlacements[slot] = OriginalPlacement(view, parent, parent.indexOfChild(view), view.layoutParams)
        }
        (statusBarView.findViewById<View>(R.id.clock) as? Clock)?.let { clock ->
            originalClockTextSizePx = clock.textSize; originalClockTypeface = clock.typeface
            originalClockLetterSpacing = clock.letterSpacing; originalClockFontFeatureSettings = clock.fontFeatureSettings
            originalClockAllCaps = clock.isAllCaps; originalClockBackground = clock.background
            originalClockPadding = intArrayOf(clock.paddingStart, clock.paddingTop, clock.paddingEnd, clock.paddingBottom)
        }
    }

    private fun restoreOriginals() {
        if (!originalCaptured) return
        statusBarView.setPrismStatusBarMetrics(null, null, null, null, null)
        statusBarView.background = null
        val centerContainer = statusBarView.findViewById<ViewGroup>(R.id.status_bar_center_side_container)
        centerContainer?.removeAllViews(); centerContainer?.visibility = View.GONE
        for ((_, placement) in originalPlacements) {
            val v = placement.view
            val currentParent = v.parent as? ViewGroup
            if (currentParent != placement.parent) {
                currentParent?.removeView(v)
                placement.parent.addView(v, placement.index.coerceIn(0, placement.parent.childCount), placement.layoutParams)
            }
        }
        (statusBarView.findViewById<View>(R.id.clock) as? Clock)?.let { clock ->
            clock.setTextSize(TypedValue.COMPLEX_UNIT_PX, originalClockTextSizePx)
            clock.typeface = originalClockTypeface; clock.letterSpacing = originalClockLetterSpacing
            clock.fontFeatureSettings = originalClockFontFeatureSettings; clock.isAllCaps = originalClockAllCaps
            clock.background = originalClockBackground
            originalClockPadding?.let { p -> clock.setPaddingRelative(p[0], p[1], p[2], p[3]) }
        }
    }

    private fun applySurface(surface: PrismSystemTheme.StatusBarSurface) {
        statusBarView.setPrismStatusBarMetrics(
            surface.heightDp, surface.paddingStartDp, surface.paddingTopDp, surface.paddingEndDp, surface.paddingBottomDp
        )
        val isNight = (context.resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK) ==
            android.content.res.Configuration.UI_MODE_NIGHT_YES
        val bgStart = if (isNight) surface.backgroundDark else surface.backgroundLight
        val bgEnd = if (isNight) surface.gradientEndDark else surface.gradientEndLight
        val borderColor = if (isNight) surface.bottomBorderColorDark else surface.bottomBorderColorLight
        if (surface.mode == "transparent" && (surface.bottomBorderWidthDp <= 0f || borderColor == null)) {
            statusBarView.background = null; return
        }
        statusBarView.background = StatusBarSurfaceDrawable(surface.mode, bgStart, bgEnd ?: bgStart, dp(surface.bottomBorderWidthDp), borderColor)
    }

    private fun applyLayoutTopology(layout: PrismSystemTheme.StatusBarLayout) {
        val startContainer = statusBarView.findViewById<LinearLayout>(R.id.status_bar_start_side_except_heads_up) ?: return
        val centerContainer = statusBarView.findViewById<LinearLayout>(R.id.status_bar_center_side_container)
        val endContainer = statusBarView.findViewById<LinearLayout>(R.id.status_bar_end_side_content) ?: return

        val hasCenterCutout = statusBarView.hasCenterDisplayCutout()
        val effectiveStart = layout.startSlots.toMutableList()
        val effectiveCenter = layout.centerSlots.toMutableList()
        val effectiveEnd = layout.endSlots.toMutableList()

        if (hasCenterCutout && effectiveCenter.isNotEmpty() && layout.cutoutPolicy != "allow_overlap") {
            if (layout.cutoutPolicy == "shift_end") effectiveEnd.addAll(0, effectiveCenter)
            else effectiveStart.addAll(0, effectiveCenter)
            effectiveCenter.clear()
        }

        captureBatterySlotIfNeeded()
        val splitBatteryFromIcons =
            (effectiveStart.contains("battery") != effectiveStart.contains("system_icons")) ||
                (effectiveCenter.contains("battery") != effectiveCenter.contains("system_icons")) ||
                (effectiveEnd.contains("battery") != effectiveEnd.contains("system_icons"))
        val gapPx = dp(layout.itemSpacingDp).roundToInt()
        reparentSlots(startContainer, effectiveStart, gapPx, splitBatteryFromIcons)
        if (centerContainer != null) {
            if (effectiveCenter.isEmpty()) { centerContainer.removeAllViews(); centerContainer.visibility = View.GONE }
            else { centerContainer.visibility = View.VISIBLE; reparentSlots(centerContainer, effectiveCenter, gapPx, splitBatteryFromIcons) }
        }
        reparentSlots(endContainer, effectiveEnd, gapPx, splitBatteryFromIcons)
    }

    private fun captureBatterySlotIfNeeded() {
        if (originalPlacements.containsKey("battery")) return
        val systemIcons = statusBarView.findViewById<ViewGroup>(R.id.system_icons) ?: return
        for (i in 0 until systemIcons.childCount) {
            val child = systemIcons.getChildAt(i)
            if (child.id != R.id.statusIcons) {
                originalPlacements["battery"] = OriginalPlacement(child, systemIcons, i, child.layoutParams)
                break
            }
        }
    }

    private fun reparentSlots(target: LinearLayout, slots: List<String>, gapPx: Int, splitBatteryFromIcons: Boolean) {
        for ((idx, slot) in slots.withIndex()) {
            val resolvedKey = when {
                slot == "system_icons" && splitBatteryFromIcons -> "status_icons_only"
                slot == "battery" && !splitBatteryFromIcons -> continue
                else -> slot
            }
            val view = originalPlacements[resolvedKey]?.view ?: continue
            (view.parent as? ViewGroup)?.removeView(view)
            val lp = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.MATCH_PARENT).apply {
                gravity = Gravity.CENTER_VERTICAL
                if (idx > 0 && gapPx > 0) marginStart = gapPx
            }
            target.addView(view, lp)
        }
    }

    private fun applyClockStyle(clockSpec: PrismSystemTheme.StatusBarClock) {
        val clock = statusBarView.findViewById<View>(R.id.clock) as? Clock ?: return
        if (!clockSpec.enabled) { clock.visibility = View.GONE; return }
        clock.setTextSize(TypedValue.COMPLEX_UNIT_SP, clockSpec.textSizeSp)
        clock.typeface = Typeface.create(originalClockTypeface ?: Typeface.DEFAULT, clockSpec.fontWeight, false)
        clock.letterSpacing = clockSpec.letterSpacingEm
        clock.fontFeatureSettings = if (clockSpec.tabularNums) "tnum" else null
        clock.isAllCaps = clockSpec.casing == "uppercase"
        if (clockSpec.chipBackgroundColor != null || clockSpec.chipBorderWidthDp > 0f) {
            clock.background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE; cornerRadius = dp(clockSpec.chipCornerRadiusDp)
                setColor(clockSpec.chipBackgroundColor ?: Color.TRANSPARENT)
                if (clockSpec.chipBorderWidthDp > 0f && clockSpec.chipBorderColor != null) {
                    setStroke(dp(clockSpec.chipBorderWidthDp).roundToInt(), clockSpec.chipBorderColor)
                }
            }
            val hPad = dp(clockSpec.chipHorizontalPaddingDp).roundToInt()
            clock.setPaddingRelative(hPad, dp(1f).roundToInt(), hPad, dp(1f).roundToInt())
        } else {
            clock.background = null; clock.setPaddingRelative(dp(2f).roundToInt(), 0, dp(2f).roundToInt(), 0)
        }
    }

    private fun applyCarrierStyle(carrierSpec: PrismSystemTheme.StatusBarCarrier) {
        val carrierFrame = statusBarView.findViewById<View>(R.id.operator_name_frame) ?: return
        val textView = carrierFrame.findViewById<TextView>(R.id.operator_name)
        if (!carrierSpec.enabled) { carrierFrame.visibility = View.GONE; return }
        textView?.let { tv ->
            tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, carrierSpec.textSizeSp)
            tv.typeface = Typeface.create(Typeface.DEFAULT, carrierSpec.fontWeight, false)
            tv.maxWidth = dp(carrierSpec.maxWidthDp.toFloat()).roundToInt()
            if (!carrierSpec.customText.isNullOrBlank()) { tv.text = carrierSpec.customText; carrierFrame.visibility = View.VISIBLE }
        }
    }

    private fun applyNetworkTrafficStyle(netSpec: PrismSystemTheme.StatusBarNetworkTraffic) {
        val holder = statusBarView.findViewById<View>(R.id.network_traffic_holder) ?: return
        if (!netSpec.enabled) holder.visibility = View.GONE
    }

    private fun dp(value: Float): Float = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value, context.resources.displayMetrics)

    private class StatusBarSurfaceDrawable(
        private val mode: String, private val startColor: Int?, private val endColor: Int?,
        private val borderWidthPx: Float, private val borderColor: Int?,
    ) : Drawable() {
        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        override fun draw(canvas: Canvas) {
            if (bounds.width() <= 0 || bounds.height() <= 0) return
            if (mode == "solid" && startColor != null) { fillPaint.shader = null; fillPaint.color = startColor; canvas.drawRect(bounds, fillPaint) }
            else if ((mode == "gradient" || mode == "glass") && startColor != null) {
                fillPaint.shader = LinearGradient(0f, bounds.top.toFloat(), 0f, bounds.bottom.toFloat(), startColor, endColor ?: Color.TRANSPARENT, Shader.TileMode.CLAMP)
                canvas.drawRect(bounds, fillPaint)
            }
            if (borderWidthPx > 0f && borderColor != null) {
                borderPaint.color = borderColor
                canvas.drawRect(bounds.left.toFloat(), bounds.bottom - borderWidthPx, bounds.right.toFloat(), bounds.bottom.toFloat(), borderPaint)
            }
        }
        override fun setAlpha(alpha: Int) { fillPaint.alpha = alpha; borderPaint.alpha = alpha }
        override fun setColorFilter(colorFilter: ColorFilter?) { fillPaint.colorFilter = colorFilter; borderPaint.colorFilter = colorFilter }
        @Deprecated("Deprecated in Java") override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
    }
}
