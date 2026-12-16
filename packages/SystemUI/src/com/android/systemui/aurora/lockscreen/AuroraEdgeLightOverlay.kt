// SPDX-License-Identifier: Apache-2.0
package com.android.systemui.aurora.lockscreen

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.SweepGradient
import android.view.View
import android.view.animation.AccelerateDecelerateInterpolator
import kotlin.math.PI
import kotlin.math.sin

/**
 * Fullscreen non-touch-intercepting overlay that renders new-notification / AOD edge breathing
 * light following `.prism` theme tokens, notification accent color, wallpaper accent, or a custom
 * ARGB color.
 *
 * Strictly cancels all animators and hides (`View.GONE`) on unlock, screen off, or detach.
 */
class AuroraEdgeLightOverlay(
    context: Context,
) : View(context) {

    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val boundsRect = RectF()

    private var config: AuroraLockscreenConfig = AuroraLockscreenConfig()
    private var activeColor: Int = AuroraLockscreenKeys.DEFAULT_EDGE_LIGHT_CUSTOM_COLOR
    private var progress: Float = 0f
    private var animator: ValueAnimator? = null

    init {
        isClickable = false
        isFocusable = false
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        visibility = GONE
    }

    fun applyConfig(newConfig: AuroraLockscreenConfig) {
        config = newConfig
        if (!config.edgeLightEnabled) {
            cancelAndHide()
        }
    }

    fun triggerPulse(notificationAccentColor: Int?, prismTokenColor: Int?) {
        if (!config.edgeLightEnabled) return
        activeColor = resolveColor(notificationAccentColor, prismTokenColor)
        cancelAnimatorOnly()
        visibility = VISIBLE
        animator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = PULSE_DURATION_MS
            interpolator = AccelerateDecelerateInterpolator()
            addUpdateListener { anim ->
                progress = anim.animatedValue as Float
                invalidate()
            }
            addListener(object : AnimatorListenerAdapter() {
                private var cancelled = false
                override fun onAnimationCancel(animation: Animator) {
                    cancelled = true
                }
                override fun onAnimationEnd(animation: Animator) {
                    if (!cancelled) {
                        progress = 0f
                        visibility = GONE
                    }
                }
            })
            start()
        }
    }

    fun cancelAndHide() {
        cancelAnimatorOnly()
        progress = 0f
        visibility = GONE
    }

    override fun onDetachedFromWindow() {
        cancelAndHide()
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (visibility != VISIBLE || width <= 0 || height <= 0) return

        // Two smooth breathing peaks over [0, 1] with zero alpha at boundaries
        val envelope = sin(progress * PI).toFloat().coerceIn(0f, 1f)
        val wave = (0.45f + 0.55f * sin(progress * 4.0 * PI).toFloat()).coerceIn(0f, 1f)
        val alphaScale = (envelope * wave).coerceIn(0f, 1f)
        if (alphaScale <= 0.01f) return

        val density = context.resources.displayMetrics.density
        val strokePx = when (config.edgeLightStyle) {
            "wave" -> 8f * density
            "neon_arc" -> 6.5f * density
            "prism_ribbon" -> 9f * density
            else -> 5.5f * density
        }
        val cornerPx = 36f * density
        val inset = strokePx * 0.55f
        boundsRect.set(inset, inset, width - inset, height - inset)

        val primaryAlpha = (235 * alphaScale).toInt().coerceIn(0, 255)
        val softAlpha = (95 * alphaScale).toInt().coerceIn(0, 255)
        val cPrimary = withAlpha(activeColor, primaryAlpha)
        val cSoft = withAlpha(activeColor, softAlpha)

        strokePaint.strokeWidth = strokePx
        glowPaint.strokeWidth = strokePx * 2.2f
        glowPaint.color = withAlpha(activeColor, (64 * alphaScale).toInt().coerceIn(0, 255))

        if (config.edgeLightStyle == "neon_arc") {
            val arcTop = height * 0.14f
            val arcBottom = height * 0.86f
            strokePaint.shader = LinearGradient(
                0f,
                arcTop,
                0f,
                arcBottom,
                intArrayOf(Color.TRANSPARENT, cPrimary, cPrimary, Color.TRANSPARENT),
                floatArrayOf(0f, 0.25f, 0.75f, 1f),
                Shader.TileMode.CLAMP,
            )
            // Left and right glowing neon arcs
            canvas.drawLine(inset, arcTop, inset, arcBottom, glowPaint)
            canvas.drawLine(width - inset, arcTop, width - inset, arcBottom, glowPaint)
            canvas.drawLine(inset, arcTop, inset, arcBottom, strokePaint)
            canvas.drawLine(width - inset, arcTop, width - inset, arcBottom, strokePaint)
            return
        }

        strokePaint.shader = when (config.edgeLightStyle) {
            "prism_ribbon" -> SweepGradient(
                width * 0.5f,
                height * 0.5f,
                intArrayOf(
                    cPrimary,
                    withAlpha(0xFF80DEEA.toInt(), primaryAlpha),
                    withAlpha(0xFFF48FB1.toInt(), primaryAlpha),
                    cPrimary,
                ),
                null,
            )
            "wave" -> LinearGradient(
                0f,
                height * progress,
                0f,
                height * (progress + 0.65f),
                intArrayOf(Color.TRANSPARENT, cPrimary, cSoft, Color.TRANSPARENT),
                null,
                Shader.TileMode.MIRROR,
            )
            else -> LinearGradient(
                0f,
                0f,
                0f,
                height.toFloat(),
                intArrayOf(cPrimary, cSoft, cPrimary),
                null,
                Shader.TileMode.CLAMP,
            )
        }

        // Outer soft halo pass
        canvas.drawRoundRect(boundsRect, cornerPx, cornerPx, glowPaint)

        // Crisp core edge pass
        canvas.drawRoundRect(boundsRect, cornerPx, cornerPx, strokePaint)
    }

    private fun resolveColor(notificationAccentColor: Int?, prismTokenColor: Int?): Int {
        val systemAccent = runCatching {
            context.getColor(android.R.color.system_accent1_200)
        }.getOrDefault(AuroraLockscreenKeys.DEFAULT_EDGE_LIGHT_CUSTOM_COLOR)

        return when (config.edgeLightColorMode) {
            "notification" -> notificationAccentColor?.takeIf { it != 0 } ?: prismTokenColor ?: systemAccent
            "wallpaper" -> systemAccent
            "custom" -> config.edgeLightCustomColor
            else -> prismTokenColor ?: systemAccent
        }
    }

    private fun withAlpha(color: Int, alpha: Int): Int =
        Color.argb(alpha, Color.red(color), Color.green(color), Color.blue(color))

    private fun cancelAnimatorOnly() {
        animator?.cancel()
        animator = null
    }

    companion object {
        private const val PULSE_DURATION_MS = 3_200L
    }
}
