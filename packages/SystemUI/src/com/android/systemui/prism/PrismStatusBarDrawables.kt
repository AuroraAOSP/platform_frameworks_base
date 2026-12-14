// SPDX-License-Identifier: Apache-2.0
package com.android.systemui.prism

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.drawable.Drawable
import android.util.TypedValue
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

class PrismParametricSignalDrawable(
    private val context: Context,
    private val spec: PrismSystemTheme.StatusBarSignal,
) : Drawable() {

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(1f)
    }
    private val rect = RectF()
    private val path = Path()

    private var activeTint: Int = Color.WHITE
    private var signalLevel: Int = 0
    private var maxLevel: Int = 4
    private var showExclamation: Boolean = false

    fun updateState(level: Int, numLevels: Int, exclamation: Boolean) {
        val safeMax = max(1, numLevels - 1)
        val clampedLevel = level.coerceIn(0, safeMax)
        if (signalLevel == clampedLevel && maxLevel == safeMax && showExclamation == exclamation) return
        signalLevel = clampedLevel
        maxLevel = safeMax
        showExclamation = exclamation
        invalidateSelf()
    }

    override fun setTint(tintColor: Int) {
        if (activeTint != tintColor) { activeTint = tintColor; invalidateSelf() }
    }

    override fun setTintList(tint: android.content.res.ColorStateList?) = setTint(tint?.defaultColor ?: Color.WHITE)

    override fun getIntrinsicWidth(): Int {
        val count = spec.barCount.coerceIn(3, 6)
        val totalDp = when (spec.style) {
            "dots" -> count * (spec.barWidthDp * 1.45f) + (count - 1) * spec.barGapDp
            "wedge" -> spec.heightDp * 1.15f
            else -> count * spec.barWidthDp + (count - 1) * spec.barGapDp
        }
        return ceil(dp(totalDp + 1f)).toInt()
    }

    override fun getIntrinsicHeight(): Int = ceil(dp(spec.heightDp)).toInt()

    override fun draw(canvas: Canvas) {
        val w = bounds.width().toFloat()
        val h = bounds.height().toFloat()
        if (w <= 0f || h <= 0f) return
        val count = spec.barCount.coerceIn(3, 6)
        val fraction = if (maxLevel > 0) signalLevel.toFloat() / maxLevel.toFloat() else 0f
        val activeBars = (fraction * count).roundToInt().coerceIn(0, count)
        val inactiveColor = applyAlpha(activeTint, spec.inactiveAlpha)
        when (spec.style) {
            "dots" -> drawDots(canvas, w, h, count, activeBars, inactiveColor)
            "wedge" -> drawWedge(canvas, w, h, fraction, inactiveColor)
            else -> drawBars(canvas, w, h, count, activeBars, inactiveColor)
        }
        if (showExclamation) drawExclamationBadge(canvas, w, h)
    }

    private fun drawBars(canvas: Canvas, w: Float, h: Float, count: Int, activeBars: Int, inactiveColor: Int) {
        val barW = dp(spec.barWidthDp)
        val gap = dp(spec.barGapDp)
        val totalW = count * barW + (count - 1) * gap
        val startX = bounds.left + (w - totalW) / 2f
        val bottomY = bounds.bottom.toFloat()
        val radius = dp(spec.cornerRadiusDp)
        val minFrac = spec.minHeightFraction.coerceIn(0.15f, 0.55f)

        for (i in 0 until count) {
            val stepFrac = if (count == 1) 1f else minFrac + (1f - minFrac) * (i.toFloat() / (count - 1))
            val barH = max(dp(1.5f), h * stepFrac)
            val left = startX + i * (barW + gap)
            val top = bottomY - barH
            if (i < activeBars) {
                fillPaint.color = activeTint
                rect.set(left, top, left + barW, bottomY)
                if (radius > 0f) canvas.drawRoundRect(rect, radius, radius, fillPaint) else canvas.drawRect(rect, fillPaint)
            } else {
                when (spec.inactiveStyle) {
                    "hidden" -> Unit
                    "dot_baseline" -> {
                        fillPaint.color = inactiveColor
                        rect.set(left, bottomY - min(barW, dp(2f)), left + barW, bottomY)
                        if (radius > 0f) canvas.drawRoundRect(rect, radius, radius, fillPaint) else canvas.drawRect(rect, fillPaint)
                    }
                    "outlined" -> {
                        strokePaint.color = inactiveColor
                        val hs = strokePaint.strokeWidth / 2f
                        rect.set(left + hs, top + hs, left + barW - hs, bottomY - hs)
                        if (radius > 0f) canvas.drawRoundRect(rect, radius, radius, strokePaint) else canvas.drawRect(rect, strokePaint)
                    }
                    else -> {
                        fillPaint.color = inactiveColor
                        rect.set(left, top, left + barW, bottomY)
                        if (radius > 0f) canvas.drawRoundRect(rect, radius, radius, fillPaint) else canvas.drawRect(rect, fillPaint)
                    }
                }
            }
        }
    }

    private fun drawDots(canvas: Canvas, w: Float, h: Float, count: Int, activeBars: Int, inactiveColor: Int) {
        val diameter = min(h * 0.52f, dp(spec.barWidthDp * 1.45f))
        val radius = diameter / 2f
        val gap = dp(spec.barGapDp)
        val startX = bounds.left + (w - (count * diameter + (count - 1) * gap)) / 2f
        val cy = bounds.top + h / 2f
        for (i in 0 until count) {
            val cx = startX + radius + i * (diameter + gap)
            if (i < activeBars) {
                fillPaint.color = activeTint
                canvas.drawCircle(cx, cy, radius, fillPaint)
            } else if (spec.inactiveStyle == "outlined") {
                strokePaint.color = inactiveColor
                strokePaint.strokeWidth = dp(0.9f)
                canvas.drawCircle(cx, cy, max(1f, radius - strokePaint.strokeWidth / 2f), strokePaint)
            } else if (spec.inactiveStyle != "hidden") {
                fillPaint.color = inactiveColor
                canvas.drawCircle(cx, cy, radius, fillPaint)
            }
        }
    }

    private fun drawWedge(canvas: Canvas, w: Float, h: Float, fraction: Float, inactiveColor: Int) {
        val pad = dp(0.5f)
        val left = bounds.left + pad; val right = bounds.right - pad
        val top = bounds.top + pad; val bottom = bounds.bottom - pad
        path.reset(); path.moveTo(left, bottom); path.lineTo(right, bottom); path.lineTo(right, top); path.close()
        fillPaint.color = inactiveColor; canvas.drawPath(path, fillPaint)
        if (fraction > 0f) {
            val c = fraction.coerceIn(0f, 1f)
            path.reset(); path.moveTo(left, bottom); path.lineTo(left + (right - left) * c, bottom)
            path.lineTo(left + (right - left) * c, bottom - (bottom - top) * c); path.close()
            fillPaint.color = activeTint; canvas.drawPath(path, fillPaint)
        }
    }

    private fun drawExclamationBadge(canvas: Canvas, w: Float, h: Float) {
        val barW = dp(1.4f); val cx = bounds.right - barW
        fillPaint.color = activeTint
        canvas.drawRect(cx - barW / 2f, bounds.bottom - h * 0.55f, cx + barW / 2f, bounds.bottom - dp(2.4f), fillPaint)
        canvas.drawRect(cx - barW / 2f, bounds.bottom - dp(1.4f), cx + barW / 2f, bounds.bottom, fillPaint)
    }

    override fun setAlpha(alpha: Int) { fillPaint.alpha = alpha; strokePaint.alpha = alpha }
    override fun setColorFilter(colorFilter: ColorFilter?) { fillPaint.colorFilter = colorFilter; strokePaint.colorFilter = colorFilter }
    @Deprecated("Deprecated in Java") override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
    private fun dp(value: Float): Float = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value, context.resources.displayMetrics)
    private fun applyAlpha(color: Int, alphaFraction: Float): Int =
        (color and 0x00FFFFFF) or (((Color.alpha(color) * alphaFraction.coerceIn(0f, 1f)).roundToInt().coerceIn(0, 255)) shl 24)
}

class PrismParametricWifiDrawable(
    private val context: Context,
    private val spec: PrismSystemTheme.StatusBarWifi,
) : Drawable() {

    private val arcPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = if (spec.cornerCap == "butt") Paint.Cap.BUTT else Paint.Cap.ROUND
    }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val oval = RectF()

    private var activeTint: Int = Color.WHITE
    private var wifiLevel: Int = 4
    private var noInternet: Boolean = false

    fun updateState(level: Int, isNoInternet: Boolean) {
        val clamped = level.coerceIn(0, 4)
        if (wifiLevel == clamped && noInternet == isNoInternet) return
        wifiLevel = clamped; noInternet = isNoInternet; invalidateSelf()
    }

    override fun setTint(tintColor: Int) { if (activeTint != tintColor) { activeTint = tintColor; invalidateSelf() } }
    override fun setTintList(tint: android.content.res.ColorStateList?) = setTint(tint?.defaultColor ?: Color.WHITE)
    override fun getIntrinsicWidth(): Int = ceil(dp(spec.sizeDp * 1.15f)).toInt()
    override fun getIntrinsicHeight(): Int = ceil(dp(spec.sizeDp)).toInt()

    override fun draw(canvas: Canvas) {
        val w = bounds.width().toFloat(); val h = bounds.height().toFloat()
        if (w <= 0f || h <= 0f) return
        val inactiveColor = applyAlpha(activeTint, spec.inactiveAlpha)
        when (spec.style) {
            "sector" -> drawSector(canvas, w, h, inactiveColor)
            else -> drawArcs(canvas, w, h, inactiveColor)
        }
    }

    private fun drawArcs(canvas: Canvas, w: Float, h: Float, inactiveColor: Int) {
        val arcs = spec.arcCount.coerceIn(3, 4)
        val stroke = dp(spec.strokeWidthDp)
        arcPaint.strokeWidth = stroke
        val cx = bounds.left + w / 2f; val cy = bounds.bottom - stroke * 0.9f
        val maxRadius = min(w * 0.56f, h - stroke * 1.2f)
        val activeRings = if (wifiLevel <= 0) 0 else ceil((wifiLevel / 4f) * arcs).toInt().coerceIn(1, arcs)
        fillPaint.color = if (activeRings >= 1) activeTint else inactiveColor
        canvas.drawCircle(cx, cy, max(dp(1.1f), stroke * 0.72f), fillPaint)
        val sweep = 86f; val startAngle = -90f - sweep / 2f; val ringCount = arcs - 1
        for (i in 1..ringCount) {
            val r = maxRadius * (i.toFloat() / ringCount.toFloat())
            oval.set(cx - r, cy - r, cx + r, cy + r)
            arcPaint.color = if (i < activeRings) activeTint else inactiveColor
            canvas.drawArc(oval, startAngle, sweep, false, arcPaint)
        }
    }

    private fun drawSector(canvas: Canvas, w: Float, h: Float, inactiveColor: Int) {
        val cx = bounds.left + w / 2f; val cy = bounds.bottom - dp(0.5f)
        val maxRadius = min(w * 0.58f, h - dp(1f))
        val sweep = 84f; val startAngle = -90f - sweep / 2f
        oval.set(cx - maxRadius, cy - maxRadius, cx + maxRadius, cy + maxRadius)
        fillPaint.color = inactiveColor; canvas.drawArc(oval, startAngle, sweep, true, fillPaint)
        if (wifiLevel > 0) {
            val r = maxRadius * (wifiLevel / 4f).coerceIn(0.25f, 1f)
            oval.set(cx - r, cy - r, cx + r, cy + r)
            fillPaint.color = activeTint; canvas.drawArc(oval, startAngle, sweep, true, fillPaint)
        }
    }

    override fun setAlpha(alpha: Int) { arcPaint.alpha = alpha; fillPaint.alpha = alpha }
    override fun setColorFilter(colorFilter: ColorFilter?) { arcPaint.colorFilter = colorFilter; fillPaint.colorFilter = colorFilter }
    @Deprecated("Deprecated in Java") override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
    private fun dp(value: Float): Float = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value, context.resources.displayMetrics)
    private fun applyAlpha(color: Int, alphaFraction: Float): Int =
        (color and 0x00FFFFFF) or (((Color.alpha(color) * alphaFraction.coerceIn(0f, 1f)).roundToInt().coerceIn(0, 255)) shl 24)
}
