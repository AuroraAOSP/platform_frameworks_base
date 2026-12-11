// SPDX-License-Identifier: Apache-2.0
package com.android.systemui.prism

import android.graphics.Bitmap
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Generates a Kyant0-compatible 4-channel Signed Distance Field texture (`sdfTex`) at runtime
 * from ANY clock glyph alpha bitmap (AOSP FlexClock, ColorOS FluidDigits, or all 94 Penguin
 * ClockStyle faces):
 *
 * - R: continuous sub-pixel signed distance normalized to [0, 1] (< 0.5 inside, 0.5 = edge, > 0.5 outside)
 * - G: smooth outward unit normal X normalized to [0, 1]
 * - B: smooth outward unit normal Y normalized to [0, 1]
 * - A: ALWAYS 255 (fully opaque) so standard premultiplied `ARGB_8888` -> `Bitmap.Config.HARDWARE`
 *      upload succeeds 100% of the time with ZERO premultiplication quantization loss!
 *
 * The fragment shader reconstructs resolution-independent, silky-smooth anti-aliased glyph edges
 * directly from `sd = R * 2.0 - 1.0`, completely eliminating jagged edges ("毛刺") at any scale.
 */
internal object PrismGlyphSdf {
    private const val INF = 1e12f

    data class SdfResult(
        val bitmap: Bitmap,
        val maxRangePx: Float,
        val glyphColorRgb: Int,
    )

    fun buildSdfTexture(alphaBitmap: Bitmap): SdfResult {
        val w = alphaBitmap.width
        val h = alphaBitmap.height
        val n = w * h
        val pixels = IntArray(n)
        alphaBitmap.getPixels(pixels, 0, w, 0, 0, w, h)

        val alpha = IntArray(n)
        val fIn = FloatArray(n)
        val fOut = FloatArray(n)
        var sumR = 0L
        var sumG = 0L
        var sumB = 0L
        var opaqueCount = 0L
        for (i in 0 until n) {
            val px = pixels[i]
            val a = (px ushr 24) and 0xFF
            alpha[i] = a
            if (a >= 128) {
                fIn[i] = INF
                fOut[i] = 0f
                sumR += (px ushr 16) and 0xFF
                sumG += (px ushr 8) and 0xFF
                sumB += px and 0xFF
                opaqueCount++
            } else {
                fIn[i] = 0f
                fOut[i] = INF
            }
        }
        val avgColor = if (opaqueCount > 0L) {
            val r = (sumR / opaqueCount).toInt().coerceIn(0, 255)
            val g = (sumG / opaqueCount).toInt().coerceIn(0, 255)
            val b = (sumB / opaqueCount).toInt().coerceIn(0, 255)
            (0xFF shl 24) or (r shl 16) or (g shl 8) or b
        } else {
            0xFFFFFFFF.toInt()
        }

        val dInSq = edt2d(fIn, w, h)
        val dOutSq = edt2d(fOut, w, h)

        val sdRaw = FloatArray(n)
        var maxInside = 0f
        for (i in 0 until n) {
            val din = sqrt(dInSq[i].coerceAtLeast(0f))
            val dout = sqrt(dOutSq[i].coerceAtLeast(0f))
            if (din > maxInside) maxInside = din
            // Continuous sub-pixel edge refinement using anti-aliased glyph coverage.
            val cov = alpha[i] / 255f
            val subPixelOffset = 0.5f - cov
            sdRaw[i] = (dout - din) + subPixelOffset
        }

        val maxR = (maxInside * 0.95f).coerceIn(6f, 44f)

        val outPixels = IntArray(n)
        for (y in 0 until h) {
            val ym = max(y - 1, 0) * w
            val y0 = y * w
            val yp = min(y + 1, h - 1) * w
            for (x in 0 until w) {
                val xm = max(x - 1, 0)
                val xp = min(x + 1, w - 1)
                val idx = y0 + x
                val sdNorm = (sdRaw[idx] / maxR).coerceIn(-1f, 1f)
                val gx = (sdRaw[ym + xp] + 2f * sdRaw[y0 + xp] + sdRaw[yp + xp]) -
                    (sdRaw[ym + xm] + 2f * sdRaw[y0 + xm] + sdRaw[yp + xm])
                val gy = (sdRaw[yp + xm] + 2f * sdRaw[yp + x] + sdRaw[yp + xp]) -
                    (sdRaw[ym + xm] + 2f * sdRaw[ym + x] + sdRaw[ym + xp])
                val len = hypot(gx, gy)
                val nx = if (len > 1e-4f) gx / len else 0f
                val ny = if (len > 1e-4f) gy / len else -1f

                val r = ((sdNorm * 0.5f + 0.5f) * 255f).roundToInt().coerceIn(0, 255)
                val g = ((nx * 0.5f + 0.5f) * 255f).roundToInt().coerceIn(0, 255)
                val b = ((ny * 0.5f + 0.5f) * 255f).roundToInt().coerceIn(0, 255)
                // Alpha is ALWAYS 255 so premultiplication is an identity no-op and HardwareBuffer
                // upload succeeds 100% of the time.
                outPixels[idx] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
            }
        }

        val result = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        result.setPixels(outPixels, 0, w, 0, 0, w, h)
        return SdfResult(result, maxR, avgColor)
    }

    private fun edt2d(grid: FloatArray, w: Int, h: Int): FloatArray {
        val temp = FloatArray(w * h)
        val out = FloatArray(w * h)
        val maxDim = max(w, h)
        val f = FloatArray(maxDim)
        val d = FloatArray(maxDim)
        val v = IntArray(maxDim)
        val z = FloatArray(maxDim + 1)

        for (x in 0 until w) {
            for (y in 0 until h) f[y] = grid[y * w + x]
            edt1d(f, h, d, v, z)
            for (y in 0 until h) temp[y * w + x] = d[y]
        }
        for (y in 0 until h) {
            val row = y * w
            for (x in 0 until w) f[x] = temp[row + x]
            edt1d(f, w, d, v, z)
            for (x in 0 until w) out[row + x] = d[x]
        }
        return out
    }

    private fun edt1d(
        f: FloatArray,
        n: Int,
        d: FloatArray,
        v: IntArray,
        z: FloatArray,
    ) {
        var k = 0
        v[0] = 0
        z[0] = Float.NEGATIVE_INFINITY
        z[1] = Float.POSITIVE_INFINITY
        for (q in 1 until n) {
            var s = ((f[q] + q * q) - (f[v[k]] + v[k] * v[k])) / (2f * (q - v[k]))
            while (s <= z[k]) {
                k--
                s = ((f[q] + q * q) - (f[v[k]] + v[k] * v[k])) / (2f * (q - v[k]))
            }
            k++
            v[k] = q
            z[k] = s
            z[k + 1] = Float.POSITIVE_INFINITY
        }
        k = 0
        for (q in 0 until n) {
            while (z[k + 1] < q) k++
            val diff = q - v[k]
            d[q] = diff * diff + f[v[k]]
        }
    }
}
