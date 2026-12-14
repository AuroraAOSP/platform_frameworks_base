// SPDX-License-Identifier: Apache-2.0
package com.android.systemui.prism

import android.graphics.Outline
import android.graphics.Path
import android.view.View
import android.view.ViewOutlineProvider
import kotlin.math.min

/**
 * G2 continuous-curvature (superellipse-like capsule) corner geometry for SystemUI surfaces
 * (Volume Dialog, Notifications, QS Tiles), ported from PixelMotionSuite v2.6 CapsulePath
 * (Kyant, Apache-2.0) and driven by Prism `system.motion.v1` (`appearance`).
 */
object PrismCapsulePath {
    private const val EXTENSION = 0.5286651f
    private const val ARC_FRACTION = 5f / 9f
    private const val ARC_CURVATURE = 1.0732051f

    @JvmStatic
    fun build(out: Path, width: Float, height: Float, radiusPx: Float, smoothness: Float) {
        out.reset()
        if (width <= 0f || height <= 0f) return
        val maxR = min(width, height) * 0.5f
        val r = radiusPx.coerceIn(0f, maxR)
        val s = smoothness.coerceIn(0f, 1f)
        if (r <= 0.5f) {
            out.addRect(0f, 0f, width, height, Path.Direction.CW)
            return
        }
        if (s <= 0.01f) {
            out.addRoundRect(0f, 0f, width, height, r, r, Path.Direction.CW)
            return
        }
        val ext = min(r * (1f + EXTENSION * s), maxR)
        val arc = r * ARC_FRACTION
        val c = r * (1f - 0.5522848f * (1f + (ARC_CURVATURE - 1f) * s))
        val bez = ext - (ext - r) * 0.5f

        out.moveTo(ext, 0f)
        out.lineTo(width - ext, 0f)
        out.cubicTo(width - bez, 0f, width - r + arc * 0.25f, 0f, width - c, c)
        out.cubicTo(width, r - arc * 0.25f, width, bez, width, ext)

        out.lineTo(width, height - ext)
        out.cubicTo(width, height - bez, width, height - r + arc * 0.25f, width - c, height - c)
        out.cubicTo(width - r + arc * 0.25f, height, width - bez, height, width - ext, height)

        out.lineTo(ext, height)
        out.cubicTo(bez, height, r - arc * 0.25f, height, c, height - c)
        out.cubicTo(0f, height - r + arc * 0.25f, 0f, height - bez, 0f, height - ext)

        out.lineTo(0f, ext)
        out.cubicTo(0f, bez, 0f, r - arc * 0.25f, c, c)
        out.cubicTo(r - arc * 0.25f, 0f, bez, 0f, ext, 0f)
        out.close()
    }

    @JvmStatic
    fun applyOutline(view: View?, radiusPx: Float, smoothness: Float) {
        if (view == null) return
        val s = smoothness.coerceIn(0f, 1f)
        view.outlineProvider =
            object : ViewOutlineProvider() {
                private val path = Path()

                override fun getOutline(v: View, outline: Outline) {
                    val w = v.width
                    val h = v.height
                    if (w <= 0 || h <= 0) return
                    val r = radiusPx.coerceIn(0f, min(w, h) * 0.5f)
                    if (s <= 0.01f) {
                        outline.setRoundRect(0, 0, w, h, r)
                        return
                    }
                    build(path, w.toFloat(), h.toFloat(), r, s)
                    try {
                        outline.setPath(path)
                    } catch (_: Throwable) {
                        outline.setRoundRect(0, 0, w, h, r)
                    }
                }
            }
        view.clipToOutline = true
        view.invalidateOutline()
    }
}
