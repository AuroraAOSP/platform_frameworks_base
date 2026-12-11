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

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.CRC32
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * Pure-math OLED cumulative subpixel stress model and inverse compensation generator.
 *
 * Models differential OLED aging via a low-resolution RGB cumulative optical-dose grid
 * (72x160x3), weighting the blue sub-pixel higher due to its wider bandgap and faster
 * coulombic efficiency decay. Intentionally free of Android framework dependencies so it
 * can be verified directly by host unit tests.
 */
object OledStressMath {
    const val GRID_W = 72
    const val GRID_H = 160
    const val CHANNELS = 3
    const val CELL_COUNT = GRID_W * GRID_H
    const val ARRAY_SIZE = CELL_COUNT * CHANNELS

    const val PREVIEW_W = 18
    const val PREVIEW_H = 40
    const val PREVIEW_BLOCK = 4
    const val PREVIEW_BYTES = PREVIEW_W * PREVIEW_H * CHANNELS

    const val WEIGHT_R = 1.0f
    const val WEIGHT_G = 1.0f
    const val WEIGHT_B = 1.5f

    private const val MAGIC_0: Byte = 'A'.code.toByte()
    private const val MAGIC_1: Byte = 'U'.code.toByte()
    private const val MAGIC_2: Byte = 'R'.code.toByte()
    private const val MAGIC_3: Byte = 'B'.code.toByte()
    private const val FORMAT_VERSION = 1

    private const val RESCALE_THRESHOLD = 5_000_000f
    private const val INV_GAMMA = 1f / 2.2f

    private val SRGB_TO_LINEAR = FloatArray(256) { i ->
        (i / 255.0).pow(2.2).toFloat()
    }

    private val BLUR_KERNEL = floatArrayOf(1f / 16f, 4f / 16f, 6f / 16f, 4f / 16f, 1f / 16f)

    data class StressStats(
        val p50R: Float,
        val p95R: Float,
        val maxR: Float,
        val p50G: Float,
        val p95G: Float,
        val maxG: Float,
        val p50B: Float,
        val p95B: Float,
        val maxB: Float,
        val maxSpread: Float,
    )

    data class StoreData(
        val stress: FloatArray,
        val dayKey: Long,
        val todayRunSec: Int,
        val totalSamples: Long,
    )

    /**
     * Accumulates a sampled ARGB frame into the cumulative RGB stress matrix.
     *
     * @param stress mutable 72*160*3 stress buffer in natural portrait coordinates
     * @param argbPixels ARGB_8888 pixel array of dimensions [srcW] x [srcH]
     * @param srcW sampled buffer width in pixels
     * @param srcH sampled buffer height in pixels
     * @param brightnessNorm normalized display brightness in (0, 1]
     * @param deltaSec elapsed sampling interval in seconds
     */
    fun accumulateFrame(
        stress: FloatArray,
        argbPixels: IntArray,
        srcW: Int,
        srcH: Int,
        brightnessNorm: Float,
        deltaSec: Float,
    ) {
        require(stress.size == ARRAY_SIZE) { "stress size ${stress.size} != $ARRAY_SIZE" }
        if (srcW <= 0 || srcH <= 0 || argbPixels.size < srcW * srcH) return
        if (!brightnessNorm.isFinite() || brightnessNorm <= 0f) return
        if (!deltaSec.isFinite() || deltaSec <= 0f) return

        val doseR = WEIGHT_R * brightnessNorm * deltaSec
        val doseG = WEIGHT_G * brightnessNorm * deltaSec
        val doseB = WEIGHT_B * brightnessNorm * deltaSec

        var maxSeen = 0f
        for (gy in 0 until GRID_H) {
            val yStart = (gy * srcH) / GRID_H
            val yEnd = max(yStart + 1, ((gy + 1) * srcH) / GRID_H).coerceAtMost(srcH)
            for (gx in 0 until GRID_W) {
                val xStart = (gx * srcW) / GRID_W
                val xEnd = max(xStart + 1, ((gx + 1) * srcW) / GRID_W).coerceAtMost(srcW)

                var sumR = 0f
                var sumG = 0f
                var sumB = 0f
                var count = 0
                for (sy in yStart until yEnd) {
                    val rowOff = sy * srcW
                    for (sx in xStart until xEnd) {
                        val px = argbPixels[rowOff + sx]
                        sumR += SRGB_TO_LINEAR[(px ushr 16) and 0xFF]
                        sumG += SRGB_TO_LINEAR[(px ushr 8) and 0xFF]
                        sumB += SRGB_TO_LINEAR[px and 0xFF]
                        count++
                    }
                }
                val invCount = 1f / count
                val base = (gy * GRID_W + gx) * CHANNELS
                val nr = stress[base] + (sumR * invCount) * doseR
                val ng = stress[base + 1] + (sumG * invCount) * doseG
                val nb = stress[base + 2] + (sumB * invCount) * doseB
                stress[base] = nr
                stress[base + 1] = ng
                stress[base + 2] = nb
                val localMax = max(nr, max(ng, nb))
                if (localMax > maxSeen) maxSeen = localMax
            }
        }

        if (maxSeen >= RESCALE_THRESHOLD) {
            for (i in stress.indices) {
                stress[i] *= 0.5f
            }
        }
    }

    /** Computes per-channel P50, P95, max, and normalized spread across the grid. */
    fun computeStats(stress: FloatArray): StressStats {
        require(stress.size == ARRAY_SIZE) { "stress size ${stress.size} != $ARRAY_SIZE" }
        val rVals = FloatArray(CELL_COUNT)
        val gVals = FloatArray(CELL_COUNT)
        val bVals = FloatArray(CELL_COUNT)
        for (i in 0 until CELL_COUNT) {
            val base = i * CHANNELS
            rVals[i] = stress[base]
            gVals[i] = stress[base + 1]
            bVals[i] = stress[base + 2]
        }
        rVals.sort()
        gVals.sort()
        bVals.sort()

        val p50Idx = (CELL_COUNT - 1) / 2
        val p95Idx = ((CELL_COUNT - 1) * 95) / 100
        val lastIdx = CELL_COUNT - 1

        val p50R = rVals[p50Idx]
        val p95R = rVals[p95Idx]
        val maxR = rVals[lastIdx]
        val p50G = gVals[p50Idx]
        val p95G = gVals[p95Idx]
        val maxG = gVals[lastIdx]
        val p50B = bVals[p50Idx]
        val p95B = bVals[p95Idx]
        val maxB = bVals[lastIdx]

        val spreadR = (p95R - p50R) / max(p95R, 1e-3f)
        val spreadG = (p95G - p50G) / max(p95G, 1e-3f)
        val spreadB = (p95B - p50B) / max(p95B, 1e-3f)
        val maxSpread = max(spreadR, max(spreadG, spreadB)).coerceAtLeast(0f)

        return StressStats(
            p50R = p50R, p95R = p95R, maxR = maxR,
            p50G = p50G, p95G = p95G, maxG = maxG,
            p50B = p50B, p95B = p95B, maxB = maxB,
            maxSpread = maxSpread,
        )
    }

    /**
     * Generates a Gaussian-smoothed inverse-wear compensation ARGB texture (72x160).
     * Returns null when cumulative wear is too small or already sufficiently uniform.
     */
    fun generateCompensationArgb(
        stress: FloatArray,
        minSpread: Float = 0.06f,
        minP95: Float = 5.0f,
    ): IntArray? {
        val stats = computeStats(stress)
        val maxP95 = max(stats.p95R, max(stats.p95G, stats.p95B))
        if (maxP95 < minP95 || stats.maxSpread < minSpread) {
            return null
        }

        val refs = floatArrayOf(stats.p95R, stats.p95G, stats.p95B)
        val normDeficit = FloatArray(ARRAY_SIZE)
        val maxDeficit = FloatArray(CHANNELS)
        for (i in 0 until CELL_COUNT) {
            val base = i * CHANNELS
            for (c in 0 until CHANNELS) {
                val d = max(0f, refs[c] - stress[base + c])
                normDeficit[base + c] = d
                if (d > maxDeficit[c]) maxDeficit[c] = d
            }
        }
        for (i in 0 until CELL_COUNT) {
            val base = i * CHANNELS
            for (c in 0 until CHANNELS) {
                val denom = max(maxDeficit[c], max(refs[c], 1e-4f))
                normDeficit[base + c] = (normDeficit[base + c] / denom).coerceIn(0f, 1f)
            }
        }

        // 2-pass separable 5-tap Gaussian blur to prevent hard grid boundaries.
        val horiz = FloatArray(ARRAY_SIZE)
        for (y in 0 until GRID_H) {
            val rowOff = y * GRID_W
            for (x in 0 until GRID_W) {
                var ar = 0f
                var ag = 0f
                var ab = 0f
                for (k in -2..2) {
                    val sx = (x + k).coerceIn(0, GRID_W - 1)
                    val w = BLUR_KERNEL[k + 2]
                    val sBase = (rowOff + sx) * CHANNELS
                    ar += normDeficit[sBase] * w
                    ag += normDeficit[sBase + 1] * w
                    ab += normDeficit[sBase + 2] * w
                }
                val dstBase = (rowOff + x) * CHANNELS
                horiz[dstBase] = ar
                horiz[dstBase + 1] = ag
                horiz[dstBase + 2] = ab
            }
        }

        val blurred = FloatArray(ARRAY_SIZE)
        for (y in 0 until GRID_H) {
            for (x in 0 until GRID_W) {
                var ar = 0f
                var ag = 0f
                var ab = 0f
                for (k in -2..2) {
                    val sy = (y + k).coerceIn(0, GRID_H - 1)
                    val w = BLUR_KERNEL[k + 2]
                    val sBase = (sy * GRID_W + x) * CHANNELS
                    ar += horiz[sBase] * w
                    ag += horiz[sBase + 1] * w
                    ab += horiz[sBase + 2] * w
                }
                val dstBase = (y * GRID_W + x) * CHANNELS
                blurred[dstBase] = ar.coerceIn(0f, 1f)
                blurred[dstBase + 1] = ag.coerceIn(0f, 1f)
                blurred[dstBase + 2] = ab.coerceIn(0f, 1f)
            }
        }

        val argb = IntArray(CELL_COUNT)
        for (i in 0 until CELL_COUNT) {
            val base = i * CHANNELS
            val r = (blurred[base].pow(INV_GAMMA) * 255f).roundToInt().coerceIn(0, 255)
            val g = (blurred[base + 1].pow(INV_GAMMA) * 255f).roundToInt().coerceIn(0, 255)
            val b = (blurred[base + 2].pow(INV_GAMMA) * 255f).roundToInt().coerceIn(0, 255)
            argb[i] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
        }
        return argb
    }

    /**
     * Closed-loop feedback: records the optical wear emitted during a compensation run
     * back into [stress] so less-worn pixels catch up without overshooting.
     */
    fun applyCompensationFeedback(
        stress: FloatArray,
        compArgb: IntArray,
        brightnessNorm: Float,
        runSeconds: Float,
    ) {
        require(stress.size == ARRAY_SIZE) { "stress size ${stress.size} != $ARRAY_SIZE" }
        if (compArgb.size != CELL_COUNT) return
        if (!brightnessNorm.isFinite() || brightnessNorm <= 0f) return
        if (!runSeconds.isFinite() || runSeconds <= 0f) return

        val doseR = WEIGHT_R * brightnessNorm * runSeconds
        val doseG = WEIGHT_G * brightnessNorm * runSeconds
        val doseB = WEIGHT_B * brightnessNorm * runSeconds

        for (i in 0 until CELL_COUNT) {
            val px = compArgb[i]
            val base = i * CHANNELS
            stress[base] += SRGB_TO_LINEAR[(px ushr 16) and 0xFF] * doseR
            stress[base + 1] += SRGB_TO_LINEAR[(px ushr 8) and 0xFF] * doseG
            stress[base + 2] += SRGB_TO_LINEAR[px and 0xFF] * doseB
        }
    }

    /**
     * Downsamples the 72x160 stress grid by 4x4 block averaging into an 18x40x3 byte grid
     * normalized to [0, 255] for abstract heatmap preview in Settings.
     */
    fun encodePreviewGrid(stress: FloatArray): ByteArray {
        require(stress.size == ARRAY_SIZE) { "stress size ${stress.size} != $ARRAY_SIZE" }
        val raw = FloatArray(PREVIEW_BYTES)
        var maxVal = 0f
        for (py in 0 until PREVIEW_H) {
            for (px in 0 until PREVIEW_W) {
                var sr = 0f
                var sg = 0f
                var sb = 0f
                val gy0 = py * PREVIEW_BLOCK
                val gx0 = px * PREVIEW_BLOCK
                for (dy in 0 until PREVIEW_BLOCK) {
                    val rowOff = (gy0 + dy) * GRID_W
                    for (dx in 0 until PREVIEW_BLOCK) {
                        val base = (rowOff + gx0 + dx) * CHANNELS
                        sr += stress[base]
                        sg += stress[base + 1]
                        sb += stress[base + 2]
                    }
                }
                val inv = 1f / (PREVIEW_BLOCK * PREVIEW_BLOCK)
                val outBase = (py * PREVIEW_W + px) * CHANNELS
                val r = sr * inv
                val g = sg * inv
                val b = sb * inv
                raw[outBase] = r
                raw[outBase + 1] = g
                raw[outBase + 2] = b
                val m = max(r, max(g, b))
                if (m > maxVal) maxVal = m
            }
        }

        val out = ByteArray(PREVIEW_BYTES)
        if (maxVal <= 1e-6f) return out
        val scale = 255f / maxVal
        for (i in raw.indices) {
            out[i] = min(255, max(0, (raw[i] * scale).roundToInt())).toByte()
        }
        return out
    }

    /** Serializes the stress state with header metadata and trailing CRC32 checksum. */
    fun serialize(
        stress: FloatArray,
        dayKey: Long,
        todayRunSec: Int,
        totalSamples: Long,
    ): ByteArray {
        require(stress.size == ARRAY_SIZE) { "stress size ${stress.size} != $ARRAY_SIZE" }
        val payloadBytes = 4 + 4 + 4 + 4 + 8 + 4 + 8 + ARRAY_SIZE * 4
        val baos = ByteArrayOutputStream(payloadBytes + 8)
        val dos = DataOutputStream(baos)
        dos.writeByte(MAGIC_0.toInt())
        dos.writeByte(MAGIC_1.toInt())
        dos.writeByte(MAGIC_2.toInt())
        dos.writeByte(MAGIC_3.toInt())
        dos.writeInt(FORMAT_VERSION)
        dos.writeInt(GRID_W)
        dos.writeInt(GRID_H)
        dos.writeLong(dayKey)
        dos.writeInt(todayRunSec)
        dos.writeLong(totalSamples)
        for (v in stress) {
            dos.writeFloat(v)
        }
        dos.flush()
        val payload = baos.toByteArray()
        val crc = CRC32().apply { update(payload) }.value

        val full = ByteArray(payload.size + 8)
        System.arraycopy(payload, 0, full, 0, payload.size)
        ByteBuffer.wrap(full, payload.size, 8).order(ByteOrder.BIG_ENDIAN).putLong(crc)
        return full
    }

    /** Deserializes and validates CRC32 checksum; returns null on any corruption or mismatch. */
    fun deserialize(bytes: ByteArray): StoreData? {
        val expectedBytes = 4 + 4 + 4 + 4 + 8 + 4 + 8 + ARRAY_SIZE * 4 + 8
        if (bytes.size != expectedBytes) return null

        val payloadLen = bytes.size - 8
        val expectedCrc = ByteBuffer.wrap(bytes, payloadLen, 8).order(ByteOrder.BIG_ENDIAN).long
        val actualCrc = CRC32().apply { update(bytes, 0, payloadLen) }.value
        if (expectedCrc != actualCrc) return null

        val dis = DataInputStream(ByteArrayInputStream(bytes, 0, payloadLen))
        if (dis.readByte() != MAGIC_0 ||
            dis.readByte() != MAGIC_1 ||
            dis.readByte() != MAGIC_2 ||
            dis.readByte() != MAGIC_3
        ) {
            return null
        }
        if (dis.readInt() != FORMAT_VERSION) return null
        if (dis.readInt() != GRID_W || dis.readInt() != GRID_H) return null

        val dayKey = dis.readLong()
        val todayRunSec = dis.readInt().coerceAtLeast(0)
        val totalSamples = dis.readLong().coerceAtLeast(0L)
        val stress = FloatArray(ARRAY_SIZE)
        for (i in stress.indices) {
            val v = dis.readFloat()
            stress[i] = if (v.isFinite() && v >= 0f) v else 0f
        }
        return StoreData(
            stress = stress,
            dayKey = dayKey,
            todayRunSec = todayRunSec,
            totalSamples = totalSamples,
        )
    }
}
