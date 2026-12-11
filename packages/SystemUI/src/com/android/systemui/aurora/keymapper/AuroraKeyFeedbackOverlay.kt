/*
 * Copyright (C) 2026 The AuroraAOSP Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.android.systemui.aurora.keymapper

import android.content.Context
import android.graphics.BlurMaskFilter
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.RuntimeShader
import android.graphics.Shader
import android.os.Handler
import android.util.Log
import android.view.Surface
import android.view.View
import android.view.WindowManager
import androidx.dynamicanimation.animation.FloatValueHolder
import androidx.dynamicanimation.animation.SpringAnimation
import androidx.dynamicanimation.animation.SpringForce
import kotlin.math.max
import kotlin.math.min

/**
 * Full-screen non-touchable edge-deformation overlay for physical hardware keys.
 *
 * Supports three visual styles:
 * - `bulge`: iOS-style physical concave edge indentation pushing inward from the screen edge.
 * - `prism`: Prism Liquid Glass optical edge refraction + specular rim.
 * - `lightbar`: Minimal glowing edge capsule / breathing light bar.
 *
 * Automatically maps portrait side/yFraction to the current display rotation (0/90/180/270) and
 * detaches itself cleanly when idle (zero GPU/battery cost when no key is being pressed).
 */
class AuroraKeyFeedbackOverlay(
    private val context: Context,
    private val windowManager: WindowManager,
    private val mainHandler: Handler,
) {
    private var overlayView: EdgeFeedbackView? = null
    private var attached = false
    private val autoHideRunnable = Runnable { detachIfIdle() }

    fun onKeyPhase(keyCode: Int, phase: String, config: AuroraKeyVisualConfig) {
        if (!config.enabled || config.triggerMode == "off") {
            detachImmediate()
            return
        }
        mainHandler.post {
            val view = ensureAttached() ?: return@post
            val pos = config.positionFor(keyCode)
            when (phase) {
                "down" -> {
                    mainHandler.removeCallbacks(autoHideRunnable)
                    view.pressIn(pos, config, boost = 1.0f)
                }
                "trigger", "repeat" -> {
                    mainHandler.removeCallbacks(autoHideRunnable)
                    view.pulseTrigger(pos, config)
                    mainHandler.postDelayed(autoHideRunnable, AUTO_RELEASE_MS)
                }
                "up" -> {
                    view.releaseOut(config)
                    mainHandler.removeCallbacks(autoHideRunnable)
                    mainHandler.postDelayed(autoHideRunnable, DETACH_DELAY_MS)
                }
            }
        }
    }

    fun showPreview(keyCode: Int, config: AuroraKeyVisualConfig) {
        mainHandler.post {
            val view = ensureAttached() ?: return@post
            val pos = config.positionFor(keyCode)
            mainHandler.removeCallbacks(autoHideRunnable)
            view.pressIn(pos, config, boost = 1.0f)
            mainHandler.postDelayed({
                view.releaseOut(config)
                mainHandler.postDelayed(autoHideRunnable, DETACH_DELAY_MS)
            }, PREVIEW_HOLD_MS)
        }
    }

    fun detachImmediate() {
        mainHandler.removeCallbacks(autoHideRunnable)
        val view = overlayView ?: return
        overlayView = null
        view.cancelAnimations()
        if (attached) {
            attached = false
            runCatching { windowManager.removeViewImmediate(view) }
        }
    }

    private fun detachIfIdle() {
        val view = overlayView ?: return
        if (view.isIdle) {
            detachImmediate()
        } else {
            mainHandler.postDelayed(autoHideRunnable, DETACH_DELAY_MS)
        }
    }

    private fun ensureAttached(): EdgeFeedbackView? {
        overlayView?.let { return it }
        val view = EdgeFeedbackView(context)
        val lp = WindowManager.LayoutParams().apply {
            width = WindowManager.LayoutParams.MATCH_PARENT
            height = WindowManager.LayoutParams.MATCH_PARENT
            type = WindowManager.LayoutParams.TYPE_DISPLAY_OVERLAY
            format = PixelFormat.TRANSLUCENT
            title = "AuroraKeyFeedbackOverlay"
            layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            fitInsetsTypes = 0
            flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED
            setTrustedOverlay()
            packageName = context.opPackageName
        }
        return runCatching {
            windowManager.addView(view, lp)
            overlayView = view
            attached = true
            view
        }.onFailure {
            Log.w(TAG, "Failed to attach key feedback overlay", it)
        }.getOrNull()
    }

    private class EdgeFeedbackView(context: Context) : View(context) {
        private var config = AuroraKeyVisualConfig()
        private var position = AuroraKeyVisualConfig.KeyPosition()

        private val progressHolder = FloatValueHolder(0f)
        private var springAnim: SpringAnimation? = null
        private var progress = 0f

        private val path = Path()
        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val rimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
        }
        private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private var prismShader: RuntimeShader? = null

        val isIdle: Boolean
            get() = progress <= 0.005f && (springAnim?.isRunning != true)

        fun pressIn(
            pos: AuroraKeyVisualConfig.KeyPosition,
            cfg: AuroraKeyVisualConfig,
            boost: Float,
        ) {
            position = pos
            config = cfg
            animateTo(boost.coerceIn(0.2f, 1.35f), cfg.stiffness, cfg.dampingRatio)
        }

        fun pulseTrigger(pos: AuroraKeyVisualConfig.KeyPosition, cfg: AuroraKeyVisualConfig) {
            position = pos
            config = cfg
            animateTo(1.22f, cfg.stiffness * 1.15f, (cfg.dampingRatio * 0.85f).coerceIn(0.35f, 1f))
        }

        fun releaseOut(cfg: AuroraKeyVisualConfig) {
            config = cfg
            animateTo(0f, cfg.stiffness * 0.9f, cfg.dampingRatio)
        }

        fun cancelAnimations() {
            springAnim?.cancel()
            springAnim = null
            progress = 0f
        }

        private fun animateTo(target: Float, stiffness: Float, damping: Float) {
            springAnim?.cancel()
            progressHolder.value = progress
            val force = SpringForce(target).apply {
                this.stiffness = stiffness.coerceIn(120f, 1600f)
                this.dampingRatio = damping.coerceIn(0.35f, 1f)
            }
            springAnim = SpringAnimation(progressHolder).apply {
                spring = force
                setMinimumVisibleChange(0.003f)
                addUpdateListener { _, value, _ ->
                    progress = value.coerceAtLeast(0f)
                    invalidate()
                }
                start()
            }
        }

        override fun onDraw(canvas: Canvas) {
            if (progress <= 0.005f || width <= 0 || height <= 0) return
            val density = resources.displayMetrics.density
            val depthPx = config.depthDp * density * progress
            val lengthPx = config.lengthDp * density
            val cornerPx = config.cornerRadiusDp * density
            val rotation = display?.rotation ?: Surface.ROTATION_0
            val edge = resolveRotatedEdge(position, rotation)

            when (config.style) {
                "prism" -> drawPrismGlassBulge(canvas, edge, depthPx, lengthPx, density)
                "lightbar" -> drawLightBar(canvas, edge, depthPx, lengthPx, cornerPx, density)
                else -> drawEdgeBulge(canvas, edge, depthPx, lengthPx, density)
            }
        }

        private enum class PhysicalEdge { LEFT, RIGHT, TOP, BOTTOM }

        private data class ResolvedEdge(val edge: PhysicalEdge, val fraction: Float)

        private fun resolveRotatedEdge(
            pos: AuroraKeyVisualConfig.KeyPosition,
            rotation: Int,
        ): ResolvedEdge {
            val isRight = !pos.side.equals("left", ignoreCase = true)
            val y = pos.yFraction.coerceIn(0.05f, 0.95f)
            return when (rotation) {
                Surface.ROTATION_90 -> if (isRight) {
                    ResolvedEdge(PhysicalEdge.TOP, y)
                } else {
                    ResolvedEdge(PhysicalEdge.BOTTOM, y)
                }
                Surface.ROTATION_180 -> if (isRight) {
                    ResolvedEdge(PhysicalEdge.LEFT, 1f - y)
                } else {
                    ResolvedEdge(PhysicalEdge.RIGHT, 1f - y)
                }
                Surface.ROTATION_270 -> if (isRight) {
                    ResolvedEdge(PhysicalEdge.BOTTOM, 1f - y)
                } else {
                    ResolvedEdge(PhysicalEdge.TOP, 1f - y)
                }
                else -> ResolvedEdge(if (isRight) PhysicalEdge.RIGHT else PhysicalEdge.LEFT, y)
            }
        }

        private fun buildBulgePath(edge: ResolvedEdge, depth: Float, length: Float) {
            path.reset()
            val halfLen = length * 0.5f
            val shoulder = length * 0.32f
            val w = width.toFloat()
            val h = height.toFloat()
            when (edge.edge) {
                PhysicalEdge.RIGHT -> {
                    val cy = h * edge.fraction
                    val top = cy - halfLen
                    val bot = cy + halfLen
                    path.moveTo(w, top - shoulder)
                    path.cubicTo(w, top, w - depth, cy - halfLen * 0.55f, w - depth, cy)
                    path.cubicTo(w - depth, cy + halfLen * 0.55f, w, bot, w, bot + shoulder)
                    path.close()
                }
                PhysicalEdge.LEFT -> {
                    val cy = h * edge.fraction
                    val top = cy - halfLen
                    val bot = cy + halfLen
                    path.moveTo(0f, top - shoulder)
                    path.cubicTo(0f, top, depth, cy - halfLen * 0.55f, depth, cy)
                    path.cubicTo(depth, cy + halfLen * 0.55f, 0f, bot, 0f, bot + shoulder)
                    path.close()
                }
                PhysicalEdge.TOP -> {
                    val cx = w * edge.fraction
                    val l = cx - halfLen
                    val r = cx + halfLen
                    path.moveTo(l - shoulder, 0f)
                    path.cubicTo(l, 0f, cx - halfLen * 0.55f, depth, cx, depth)
                    path.cubicTo(cx + halfLen * 0.55f, depth, r, 0f, r + shoulder, 0f)
                    path.close()
                }
                PhysicalEdge.BOTTOM -> {
                    val cx = w * edge.fraction
                    val l = cx - halfLen
                    val r = cx + halfLen
                    path.moveTo(l - shoulder, h)
                    path.cubicTo(l, h, cx - halfLen * 0.55f, h - depth, cx, h - depth)
                    path.cubicTo(cx + halfLen * 0.55f, h - depth, r, h, r + shoulder, h)
                    path.close()
                }
            }
        }

        private fun drawEdgeBulge(
            canvas: Canvas,
            edge: ResolvedEdge,
            depth: Float,
            length: Float,
            density: Float,
        ) {
            buildBulgePath(edge, depth, length)
            val baseAlpha = (Color.alpha(config.color) / 255f * config.alpha * min(progress, 1f))
                .coerceIn(0f, 1f)
            fillPaint.shader = null
            fillPaint.color = Color.argb(
                (baseAlpha * 255f).toInt(),
                Color.red(config.color),
                Color.green(config.color),
                Color.blue(config.color),
            )
            canvas.drawPath(path, fillPaint)

            rimPaint.strokeWidth = 1.0f * density
            rimPaint.color = Color.argb((baseAlpha * 72f).toInt(), 255, 255, 255)
            canvas.drawPath(path, rimPaint)
        }

        private fun drawPrismGlassBulge(
            canvas: Canvas,
            edge: ResolvedEdge,
            depth: Float,
            length: Float,
            density: Float,
        ) {
            buildBulgePath(edge, depth, length)
            val effAlpha = (config.alpha * min(progress, 1f)).coerceIn(0f, 1f)
            val sh = obtainPrismShader()
            if (sh != null) {
                sh.setFloatUniform("uSize", width.toFloat(), height.toFloat())
                sh.setFloatUniform("uRefraction", config.prismRefraction)
                sh.setFloatUniform("uAlpha", effAlpha)
                fillPaint.shader = sh
                fillPaint.alpha = 255
                canvas.drawPath(path, fillPaint)
                fillPaint.shader = null
            } else {
                drawEdgeBulge(canvas, edge, depth, length, density)
                return
            }

            // Specular optical highlight along the inner edge
            rimPaint.strokeWidth = 1.4f * density
            rimPaint.color = Color.argb((effAlpha * 165f).toInt(), 255, 255, 255)
            canvas.drawPath(path, rimPaint)
        }

        private fun drawLightBar(
            canvas: Canvas,
            edge: ResolvedEdge,
            depth: Float,
            length: Float,
            cornerRadius: Float,
            density: Float,
        ) {
            val thickness = max(3f * density, depth * 0.42f)
            val inset = 3f * density
            val halfLen = length * 0.5f
            val w = width.toFloat()
            val h = height.toFloat()
            val rect = when (edge.edge) {
                PhysicalEdge.RIGHT -> RectF(
                    w - inset - thickness, h * edge.fraction - halfLen,
                    w - inset, h * edge.fraction + halfLen,
                )
                PhysicalEdge.LEFT -> RectF(
                    inset, h * edge.fraction - halfLen,
                    inset + thickness, h * edge.fraction + halfLen,
                )
                PhysicalEdge.TOP -> RectF(
                    w * edge.fraction - halfLen, inset,
                    w * edge.fraction + halfLen, inset + thickness,
                )
                PhysicalEdge.BOTTOM -> RectF(
                    w * edge.fraction - halfLen, h - inset - thickness,
                    w * edge.fraction + halfLen, h - inset,
                )
            }
            val effAlpha = (config.alpha * min(progress, 1f)).coerceIn(0f, 1f)
            val r = Color.red(config.color)
            val g = Color.green(config.color)
            val b = Color.blue(config.color)
            val glowColor = if (r + g + b < 90) Color.rgb(180, 215, 255) else config.color

            glowPaint.color = Color.argb((effAlpha * 140f).toInt(), Color.red(glowColor), Color.green(glowColor), Color.blue(glowColor))
            glowPaint.maskFilter = BlurMaskFilter(thickness * 1.8f, BlurMaskFilter.Blur.NORMAL)
            canvas.drawRoundRect(rect, cornerRadius, cornerRadius, glowPaint)

            fillPaint.shader = LinearGradient(
                rect.left, rect.top, rect.right, rect.bottom,
                Color.argb((effAlpha * 235f).toInt(), 255, 255, 255),
                Color.argb((effAlpha * 220f).toInt(), Color.red(glowColor), Color.green(glowColor), Color.blue(glowColor)),
                Shader.TileMode.CLAMP,
            )
            canvas.drawRoundRect(rect, cornerRadius, cornerRadius, fillPaint)
            fillPaint.shader = null
        }

        private fun obtainPrismShader(): RuntimeShader? =
            prismShader ?: runCatching {
                RuntimeShader(PRISM_EDGE_SHADER).also { prismShader = it }
            }.getOrNull()
    }

    companion object {
        private const val TAG = "AuroraKeyFeedbackOverlay"
        private const val DETACH_DELAY_MS = 450L
        private const val AUTO_RELEASE_MS = 900L
        private const val PREVIEW_HOLD_MS = 380L

        private val PRISM_EDGE_SHADER = """
            uniform float2 uSize;
            uniform float uRefraction;
            uniform float uAlpha;

            half4 main(float2 coord) {
                float2 uv = coord / max(uSize, float2(1.0));
                float wave = sin(uv.y * 18.0 + uv.x * 12.0) * 0.5 + 0.5;
                half3 tintA = half3(0.82, 0.90, 1.00);
                half3 tintB = half3(0.95, 0.86, 1.00);
                half3 glass = mix(tintA, tintB, half(wave * uRefraction));
                half a = half(uAlpha * (0.48 + 0.22 * uRefraction));
                return half4(glass * a, a);
            }
        """.trimIndent()
    }
}
