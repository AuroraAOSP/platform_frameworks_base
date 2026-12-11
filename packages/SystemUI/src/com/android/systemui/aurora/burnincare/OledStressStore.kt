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
import android.util.Base64
import android.util.Log
import com.android.systemui.dagger.SysUISingleton
import com.android.systemui.dagger.qualifiers.Background
import java.io.File
import java.io.FileOutputStream
import java.time.LocalDate
import java.util.concurrent.Executor
import javax.inject.Inject

/**
 * Thread-safe persistent store for the OLED cumulative stress matrix and daily runtime quota.
 *
 * Stores only an abstract 72x160x3 float matrix (never raw screenshots) in device-protected
 * SystemUI private storage with atomic temp-file replacement and CRC32 integrity verification.
 */
@SysUISingleton
class OledStressStore @Inject constructor(
    context: Context,
    @Background private val bgExecutor: Executor,
) {
    data class SnapshotSummary(
        val todayRunSec: Int,
        val totalSamples: Long,
        val stats: OledStressMath.StressStats,
    )

    private val lock = Any()
    private val storeDir: File = File(
        context.createDeviceProtectedStorageContext().filesDir,
        DIR_NAME,
    )
    private val storeFile: File = File(storeDir, FILE_NAME)

    private var loaded = false
    private var dirty = false
    private val stress = FloatArray(OledStressMath.ARRAY_SIZE)
    private var dayKey: Long = currentDayKey()
    private var todayRunSec: Int = 0
    private var totalSamples: Long = 0L

    fun loadAsync() {
        bgExecutor.execute {
            synchronized(lock) {
                ensureLoadedLocked()
            }
        }
    }

    fun recordSample(
        argbPixels: IntArray,
        srcW: Int,
        srcH: Int,
        brightnessNorm: Float,
        deltaSec: Float,
    ): Long {
        val sampleCount: Long
        var shouldFlush = false
        synchronized(lock) {
            ensureLoadedLocked()
            rolloverDayIfNeededLocked()
            OledStressMath.accumulateFrame(
                stress = stress,
                argbPixels = argbPixels,
                srcW = srcW,
                srcH = srcH,
                brightnessNorm = brightnessNorm,
                deltaSec = deltaSec,
            )
            totalSamples++
            sampleCount = totalSamples
            dirty = true
            if (totalSamples % FLUSH_EVERY_N_SAMPLES == 0L) {
                shouldFlush = true
            }
        }
        if (shouldFlush) {
            flushAsync()
        }
        return sampleCount
    }

    fun buildCompensationArgb(): IntArray? {
        synchronized(lock) {
            ensureLoadedLocked()
            return OledStressMath.generateCompensationArgb(stress)
        }
    }

    fun recordCompensationRun(
        compArgb: IntArray?,
        brightnessNorm: Float,
        runSeconds: Float,
    ) {
        if (!runSeconds.isFinite() || runSeconds <= 0f) return
        synchronized(lock) {
            ensureLoadedLocked()
            rolloverDayIfNeededLocked()
            val addedSec = runSeconds.toInt().coerceAtLeast(1)
            todayRunSec += addedSec
            if (compArgb != null) {
                OledStressMath.applyCompensationFeedback(
                    stress = stress,
                    compArgb = compArgb,
                    brightnessNorm = brightnessNorm,
                    runSeconds = runSeconds,
                )
            }
            dirty = true
        }
        flushAsync()
    }

    fun getTodayRunSeconds(): Int {
        synchronized(lock) {
            ensureLoadedLocked()
            rolloverDayIfNeededLocked()
            return todayRunSec
        }
    }

    fun getSnapshotSummary(): SnapshotSummary {
        synchronized(lock) {
            ensureLoadedLocked()
            rolloverDayIfNeededLocked()
            return SnapshotSummary(
                todayRunSec = todayRunSec,
                totalSamples = totalSamples,
                stats = OledStressMath.computeStats(stress),
            )
        }
    }

    fun encodePreviewBase64(): String {
        val grid = synchronized(lock) {
            ensureLoadedLocked()
            OledStressMath.encodePreviewGrid(stress)
        }
        return Base64.encodeToString(grid, Base64.NO_WRAP)
    }

    fun resetAll() {
        synchronized(lock) {
            loaded = true
            stress.fill(0f)
            dayKey = currentDayKey()
            todayRunSec = 0
            totalSamples = 0L
            dirty = true
        }
        flushAsync()
    }

    fun flushAsync() {
        bgExecutor.execute {
            val payload: ByteArray?
            synchronized(lock) {
                if (!loaded || !dirty) return@execute
                payload = OledStressMath.serialize(
                    stress = stress,
                    dayKey = dayKey,
                    todayRunSec = todayRunSec,
                    totalSamples = totalSamples,
                )
                dirty = false
            }
            if (payload != null) {
                writeAtomic(payload)
            }
        }
    }

    private fun ensureLoadedLocked() {
        if (loaded) return
        loaded = true
        if (!storeFile.isFile) {
            dayKey = currentDayKey()
            return
        }
        try {
            val bytes = storeFile.readBytes()
            val parsed = OledStressMath.deserialize(bytes)
            if (parsed != null) {
                System.arraycopy(parsed.stress, 0, stress, 0, OledStressMath.ARRAY_SIZE)
                dayKey = parsed.dayKey
                todayRunSec = parsed.todayRunSec
                totalSamples = parsed.totalSamples
                rolloverDayIfNeededLocked()
            } else {
                Log.w(TAG, "Corrupt or incompatible stress store file; resetting cleanly")
                stress.fill(0f)
                dayKey = currentDayKey()
                todayRunSec = 0
                totalSamples = 0L
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Failed reading stress store", t)
        }
    }

    private fun rolloverDayIfNeededLocked() {
        val nowDay = currentDayKey()
        if (nowDay != dayKey) {
            dayKey = nowDay
            todayRunSec = 0
            dirty = true
        }
    }

    private fun writeAtomic(payload: ByteArray) {
        try {
            if (!storeDir.exists() && !storeDir.mkdirs()) {
                Log.w(TAG, "Unable to create store directory: $storeDir")
                return
            }
            val tmpFile = File(storeDir, "$FILE_NAME.tmp")
            FileOutputStream(tmpFile).use { fos ->
                fos.write(payload)
                fos.flush()
                fos.fd.sync()
            }
            if (!tmpFile.renameTo(storeFile)) {
                Log.w(TAG, "Atomic rename failed for $storeFile")
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Failed writing stress store", t)
        }
    }

    private fun currentDayKey(): Long = LocalDate.now().toEpochDay()

    companion object {
        private const val TAG = "OledStressStore"
        private const val DIR_NAME = "aurora_oled_burnin_care"
        private const val FILE_NAME = "stress_v1.bin"
        private const val FLUSH_EVERY_N_SAMPLES = 10L
    }
}
