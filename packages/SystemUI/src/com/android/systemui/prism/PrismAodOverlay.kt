// SPDX-License-Identifier: Apache-2.0
package com.android.systemui.prism

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.os.SystemClock
import android.service.dreams.DreamService
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import java.io.File

/**
 * Lightweight Always-On Display (AOD) graphic/animation overlay driven by Prism's `system.aod.v1`
 * (`/data/system/prism/active/aod/config.json`).
 *
 * Attaches a non-touchable view to the DozeService Dream window when entering Doze, plays the
 * staged animation frames once (or loops if declared) to preserve OLED longevity and battery, and
 * releases all decoded bitmaps immediately on wake.
 */
object PrismAodOverlay {
    private const val TAG = "PrismAodOverlay"
    private const val VIEW_TAG = "prism_aod_graphic_overlay"

    private var attachedHost: ViewGroup? = null
    private var attachedView: PrismAodGraphicView? = null

    fun attach(context: Context?) {
        detach()
        val dream = context as? DreamService ?: return
        val spec = PrismSystemTheme.aodGraphic() ?: return
        if (spec.image == null && spec.frames.isEmpty()) return
        val decor = runCatching { dream.window?.decorView as? ViewGroup }.getOrNull() ?: return
        val view = PrismAodGraphicView(dream, spec).apply {
            tag = VIEW_TAG
            isClickable = false
            isFocusable = false
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        val lp = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT,
            Gravity.CENTER,
        )
        runCatching {
            decor.addView(view, lp)
            attachedHost = decor
            attachedView = view
        }.onFailure {
            Log.w(TAG, "Failed to attach Prism AOD overlay", it)
            view.release()
        }
    }

    fun detach() {
        val view = attachedView
        val host = attachedHost
        attachedView = null
        attachedHost = null
        if (view != null) {
            runCatching { host?.removeView(view) }
            view.release()
        }
    }

    private class PrismAodGraphicView(
        context: Context,
        private val spec: PrismSystemTheme.AodGraphic,
    ) : View(context) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        private val dstRect = RectF()
        private val targetPx = (spec.imageSizeDp * resources.displayMetrics.density).toInt().coerceIn(96, 1080)
        private val bitmaps: List<Bitmap> = decodeFrames()
        private var startTimeMs = 0L

        private fun decodeFrames(): List<Bitmap> {
            val files: List<File> = when {
                spec.frames.size >= 2 -> spec.frames
                spec.image != null -> listOf(spec.image)
                spec.frames.isNotEmpty() -> listOf(spec.frames.first())
                else -> emptyList()
            }
            return files.mapNotNull { file -> decodeSampled(file, targetPx) }
        }

        override fun onAttachedToWindow() {
            super.onAttachedToWindow()
            startTimeMs = SystemClock.uptimeMillis()
        }

        override fun onDraw(canvas: Canvas) {
            if (bitmaps.isEmpty()) return
            val elapsed = (SystemClock.uptimeMillis() - startTimeMs).coerceAtLeast(0L)
            val rawIndex = (elapsed / spec.frameDurationMs.toLong()).toInt()
            val index = if (spec.loop) {
                rawIndex % bitmaps.size
            } else {
                rawIndex.coerceAtMost(bitmaps.lastIndex)
            }
            val bmp = bitmaps[index]
            if (bmp.isRecycled) return

            val aspect = bmp.width.toFloat() / bmp.height.coerceAtLeast(1).toFloat()
            val drawW: Float
            val drawH: Float
            if (aspect >= 1f) {
                drawW = targetPx.toFloat()
                drawH = targetPx / aspect
            } else {
                drawH = targetPx.toFloat()
                drawW = targetPx * aspect
            }
            val cx = width * 0.5f
            val cy = height * spec.positionYFraction
            dstRect.set(cx - drawW / 2f, cy - drawH / 2f, cx + drawW / 2f, cy + drawH / 2f)
            canvas.drawBitmap(bmp, null, dstRect, paint)

            if (bitmaps.size >= 2 && (spec.loop || index < bitmaps.lastIndex)) {
                postInvalidateDelayed(spec.frameDurationMs.toLong())
            }
        }

        fun release() {
            bitmaps.forEach { bmp ->
                if (!bmp.isRecycled) bmp.recycle()
            }
        }

        private fun decodeSampled(file: File, maxDim: Int): Bitmap? {
            return runCatching {
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeFile(file.absolutePath, bounds)
                if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
                var sample = 1
                while (bounds.outWidth / (sample * 2) >= maxDim && bounds.outHeight / (sample * 2) >= maxDim) {
                    sample *= 2
                }
                val opts = BitmapFactory.Options().apply {
                    inSampleSize = sample.coerceAtMost(8)
                    inPreferredConfig = Bitmap.Config.ARGB_8888
                }
                BitmapFactory.decodeFile(file.absolutePath, opts)
            }.getOrNull()
        }
    }
}
