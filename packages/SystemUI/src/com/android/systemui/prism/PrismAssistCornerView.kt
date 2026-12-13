// SPDX-License-Identifier: Apache-2.0
package com.android.systemui.prism

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.view.View
import android.view.ViewGroup
import android.view.animation.OvershootInterpolator
import android.widget.FrameLayout

/**
 * Android 10-style Lockscreen Assist Corner Hints ported from PixelMotionSuite v2.6
 * (`ClassicAssistCorners`) and parameterized via Prism `system.motion.v1` (`assistCorners`).
 */
class PrismAssistCornerView(context: Context) : View(context) {
    private val paint =
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
            color = Color.WHITE
        }
    private val leftPath = Path()
    private val rightPath = Path()

    private var strokePx = 3f * resources.displayMetrics.density
    private var lengthPx = 22f * resources.displayMetrics.density
    private var targetAlpha = 0.72f
    private var animProgress = 0f
    private var animator: ValueAnimator? = null

    init {
        isClickable = false
        isFocusable = false
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        visibility = GONE
    }

    fun updateForKeyguard(visibleOnLockscreen: Boolean) {
        val cfg = PrismSystemTheme.assistCorners(context)
        val shouldShow = visibleOnLockscreen && cfg.enabled && cfg.showOnLockscreen
        if (!shouldShow) {
            hide()
            return
        }
        val density = resources.displayMetrics.density
        strokePx = cfg.strokeWidthDp * density
        lengthPx = cfg.lengthDp * density
        targetAlpha = cfg.alpha
        paint.strokeWidth = strokePx
        visibility = VISIBLE
        animateTo(1f)
    }

    fun hide() {
        animator?.cancel()
        animProgress = 0f
        visibility = GONE
    }

    private fun animateTo(target: Float) {
        animator?.cancel()
        animator =
            ValueAnimator.ofFloat(animProgress, target).apply {
                duration = 320L
                interpolator = OvershootInterpolator(1.25f)
                addUpdateListener {
                    animProgress = it.animatedValue as Float
                    invalidate()
                }
                start()
            }
    }

    override fun onDraw(canvas: Canvas) {
        if (animProgress <= 0.01f) return
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val density = resources.displayMetrics.density
        val inset = 14f * density
        val radius = 20f * density
        val arm = lengthPx * animProgress.coerceIn(0f, 1.15f)
        paint.alpha = (targetAlpha * animProgress.coerceIn(0f, 1f) * 255f).toInt().coerceIn(0, 255)

        // Bottom-left arc
        leftPath.reset()
        leftPath.moveTo(inset, h - inset - arm)
        leftPath.lineTo(inset, h - inset - radius * 0.45f)
        leftPath.quadTo(inset, h - inset, inset + radius * 0.45f, h - inset)
        leftPath.lineTo(inset + arm, h - inset)
        canvas.drawPath(leftPath, paint)

        // Bottom-right arc
        rightPath.reset()
        rightPath.moveTo(w - inset - arm, h - inset)
        rightPath.lineTo(w - inset - radius * 0.45f, h - inset)
        rightPath.quadTo(w - inset, h - inset, w - inset, h - inset - radius * 0.45f)
        rightPath.lineTo(w - inset, h - inset - arm)
        canvas.drawPath(rightPath, paint)
    }

    companion object {
        private const val TAG_VIEW = "prism_assist_corner_view"

        @JvmStatic
        fun attachTo(host: ViewGroup?): PrismAssistCornerView? {
            if (host == null) return null
            val existing = host.findViewWithTag<View>(TAG_VIEW)
            if (existing is PrismAssistCornerView) return existing
            val view = PrismAssistCornerView(host.context).apply { tag = TAG_VIEW }
            host.addView(
                view,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT,
                ),
            )
            return view
        }
    }
}
