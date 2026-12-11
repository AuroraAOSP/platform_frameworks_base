/*
 * Copyright (C) 2026 AuroraAOSP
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

package com.android.systemui.aurora.burnincare

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RectF
import android.os.Handler
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import java.util.Random

/**
 * Full-screen Doze compensation overlay capable of <50ms instant dismissal on pickup or touch.
 */
class OledCompensationOverlay(
    private val context: Context,
    private val windowManager: WindowManager,
    private val mainHandler: Handler,
) {
    private var overlayView: CompensationView? = null
    private var attached = false

    fun show(
        mode: Int,
        compArgb: IntArray?,
        brightnessFloat: Float,
        onTouchInterrupt: () -> Unit,
    ) {
        hideImmediate()

        val view = CompensationView(context, mode, compArgb, onTouchInterrupt)
        val lp = WindowManager.LayoutParams().apply {
            width = WindowManager.LayoutParams.MATCH_PARENT
            height = WindowManager.LayoutParams.MATCH_PARENT
            type = WindowManager.LayoutParams.TYPE_DISPLAY_OVERLAY
            format = PixelFormat.OPAQUE
            title = "AuroraOledBurnInCare"
            layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            fitInsetsTypes = 0
            flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
            screenBrightness = brightnessFloat.coerceIn(0.05f, 0.70f)
            setTrustedOverlay()
            packageName = context.opPackageName
        }

        overlayView = view
        try {
            windowManager.addView(view, lp)
            attached = true
            view.startLoop(mainHandler)
        } catch (t: Throwable) {
            attached = false
            view.release()
            overlayView = null
            throw t
        }
    }

    fun hideImmediate() {
        val view = overlayView ?: return
        overlayView = null
        view.visibility = View.GONE
        view.stopLoop(mainHandler)
        if (attached) {
            attached = false
            try {
                windowManager.removeViewImmediate(view)
            } catch (_: Throwable) {
                // Window might already be detached during display teardown.
            }
        }
        view.release()
    }

    private class CompensationView(
        context: Context,
        private val mode: Int,
        compArgb: IntArray?,
        private val onTouchInterrupt: () -> Unit,
    ) : View(context) {
        private val paint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.DITHER_FLAG)
        private val dstRect = RectF()
        private var compBitmap: Bitmap? = null

        private var shiftIndex = 0
        private var phaseStep = 0
        private val random = Random(0xA020A5L)

        private val loopRunnable = object : Runnable {
            override fun run() {
                if (visibility != VISIBLE) return
                if (mode == OledBurnInCareConfig.MODE_ADAPTIVE_INVERSE) {
                    shiftIndex = (shiftIndex + 1) % ORBIT_OFFSETS.size
                    invalidate()
                    handlerRef?.postDelayed(this, ORBIT_STEP_MS)
                } else {
                    phaseStep++
                    invalidate()
                    handlerRef?.postDelayed(this, REFRESH_STEP_MS)
                }
            }
        }

        private var handlerRef: Handler? = null

        init {
            if (mode == OledBurnInCareConfig.MODE_ADAPTIVE_INVERSE &&
                compArgb != null &&
                compArgb.size == OledStressMath.CELL_COUNT
            ) {
                compBitmap = Bitmap.createBitmap(
                    compArgb,
                    OledStressMath.GRID_W,
                    OledStressMath.GRID_H,
                    Bitmap.Config.ARGB_8888,
                )
            }
        }

        fun startLoop(handler: Handler) {
            handlerRef = handler
            val delay = if (mode == OledBurnInCareConfig.MODE_ADAPTIVE_INVERSE) {
                ORBIT_STEP_MS
            } else {
                REFRESH_STEP_MS
            }
            handler.postDelayed(loopRunnable, delay)
        }

        fun stopLoop(handler: Handler) {
            handler.removeCallbacks(loopRunnable)
            handlerRef = null
        }

        fun release() {
            compBitmap?.recycle()
            compBitmap = null
        }

        override fun onTouchEvent(event: MotionEvent?): Boolean {
            onTouchInterrupt()
            return true
        }

        override fun onDraw(canvas: Canvas) {
            val w = width.toFloat()
            val h = height.toFloat()
            if (w <= 0f || h <= 0f) return

            val bmp = compBitmap
            if (mode == OledBurnInCareConfig.MODE_ADAPTIVE_INVERSE && bmp != null) {
                canvas.drawColor(Color.BLACK)
                val off = ORBIT_OFFSETS[shiftIndex]
                dstRect.set(off[0], off[1], w + off[0], h + off[1])
                canvas.drawBitmap(bmp, null, dstRect, paint)
            } else {
                drawTransientRefreshFrame(canvas, w, h)
            }
        }

        private fun drawTransientRefreshFrame(canvas: Canvas, w: Float, h: Float) {
            // Gentle low-contrast alternating color/grayscale sweep + subtle spatial dither
            // to relax transient TFT threshold drift without harsh full-white peak current.
            val stage = phaseStep % 12
            val baseColor = when (stage) {
                0 -> Color.rgb(160, 48, 48)
                1 -> Color.rgb(48, 160, 48)
                2 -> Color.rgb(48, 48, 160)
                3 -> Color.rgb(140, 140, 140)
                4 -> Color.rgb(110, 145, 145)
                5 -> Color.rgb(145, 110, 145)
                6 -> Color.rgb(145, 145, 110)
                7 -> Color.rgb(96, 96, 96)
                8 -> Color.rgb(180, 180, 180)
                9 -> Color.rgb(120, 64, 64)
                10 -> Color.rgb(64, 120, 64)
                else -> Color.rgb(64, 64, 120)
            }
            canvas.drawColor(baseColor)

            // Subtle micro-noise bands across rows to break static line-driver bias.
            val bands = 16
            val bandH = h / bands
            for (i in 0 until bands) {
                val delta = random.nextInt(25) - 12
                val r = (Color.red(baseColor) + delta).coerceIn(0, 255)
                val g = (Color.green(baseColor) + delta).coerceIn(0, 255)
                val b = (Color.blue(baseColor) + delta).coerceIn(0, 255)
                paint.color = Color.rgb(r, g, b)
                canvas.drawRect(0f, i * bandH, w, (i + 1) * bandH, paint)
            }
        }

        companion object {
            private const val ORBIT_STEP_MS = 10_000L
            private const val REFRESH_STEP_MS = 500L
            private val ORBIT_OFFSETS = arrayOf(
                floatArrayOf(0f, 0f),
                floatArrayOf(2f, 0f),
                floatArrayOf(2f, 2f),
                floatArrayOf(0f, 2f),
                floatArrayOf(-2f, 2f),
                floatArrayOf(-2f, 0f),
                floatArrayOf(-2f, -2f),
                floatArrayOf(0f, -2f),
                floatArrayOf(2f, -2f),
            )
        }
    }
}
