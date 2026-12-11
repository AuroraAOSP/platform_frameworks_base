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
import android.hardware.display.DisplayManager
import android.os.Handler
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import android.view.Display
import android.view.DisplayInfo
import android.view.IWindowManager
import android.window.ScreenCapture
import android.window.ScreenCaptureInternal
import com.android.systemui.dagger.SysUISingleton
import com.android.systemui.dagger.qualifiers.Background
import com.android.systemui.dagger.qualifiers.Main
import com.android.systemui.keyguard.WakefulnessLifecycle
import com.android.systemui.statusbar.policy.KeyguardStateController
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import kotlin.math.min

/**
 * Periodically samples the active display at ultra-low resolution (~72x160) while awake and
 * unlocked, accumulating physical OLED subpixel optical dose into [OledStressStore].
 *
 * Zero screenshots are retained or persisted; FLAG_SECURE / protected windows are skipped.
 */
@SysUISingleton
class OledStressTracker @Inject constructor(
    private val context: Context,
    private val windowManager: IWindowManager,
    private val displayManager: DisplayManager,
    private val wakefulnessLifecycle: WakefulnessLifecycle,
    private val keyguardStateController: KeyguardStateController,
    @Main private val mainHandler: Handler,
    @Background private val bgExecutor: Executor,
    private val config: OledBurnInCareConfig,
    private val store: OledStressStore,
) {
    var isCompensationRunning: () -> Boolean = { false }
    var onTelemetryUpdated: (() -> Unit)? = null

    @Volatile
    var skippedSecureCount: Long = 0L
        private set

    @Volatile
    var lastSampleElapsedMs: Long = 0L
        private set

    private val captureInFlight = AtomicBoolean(false)
    private var started = false
    private var scheduled = false

    private val sampleTick = object : Runnable {
        override fun run() {
            scheduled = false
            if (!shouldTrack()) return
            triggerSampleAsync()
            scheduleNext()
        }
    }

    private val wakeObserver = object : WakefulnessLifecycle.Observer {
        override fun onFinishedWakingUp() {
            updateSchedule()
        }

        override fun onStartedGoingToSleep() {
            stopSchedule()
            store.flushAsync()
        }
    }

    private val keyguardCallback = object : KeyguardStateController.Callback {
        override fun onKeyguardShowingChanged() {
            updateSchedule()
        }
    }

    private val configListener = object : OledBurnInCareConfig.Listener {
        override fun onConfigChanged(snapshot: OledBurnInCareConfig.Snapshot) {
            updateSchedule()
        }
    }

    fun start() {
        if (started) return
        started = true
        store.loadAsync()
        config.addListener(configListener)
        wakefulnessLifecycle.addObserver(wakeObserver)
        keyguardStateController.addCallback(keyguardCallback)
        updateSchedule()
    }

    private fun shouldTrack(): Boolean {
        val snap = config.snapshot
        if (!snap.enabled) return false
        if (wakefulnessLifecycle.wakefulness != WakefulnessLifecycle.WAKEFULNESS_AWAKE) return false
        if (keyguardStateController.isShowing) return false
        if (isCompensationRunning()) return false
        return true
    }

    private fun updateSchedule() {
        if (shouldTrack()) {
            if (!scheduled) {
                scheduleNext()
            }
        } else {
            stopSchedule()
        }
    }

    private fun scheduleNext() {
        if (scheduled || !shouldTrack()) return
        scheduled = true
        mainHandler.postDelayed(sampleTick, SAMPLE_INTERVAL_MS)
    }

    private fun stopSchedule() {
        if (!scheduled) return
        scheduled = false
        mainHandler.removeCallbacks(sampleTick)
    }

    private fun triggerSampleAsync() {
        if (!captureInFlight.compareAndSet(false, true)) return
        bgExecutor.execute {
            try {
                performSample()
            } finally {
                captureInFlight.set(false)
            }
        }
    }

    private fun performSample() {
        if (!shouldTrack()) return

        val display = displayManager.getDisplay(Display.DEFAULT_DISPLAY) ?: return
        val displayInfo = DisplayInfo()
        if (!display.getDisplayInfo(displayInfo)) return

        val shortEdge = min(displayInfo.naturalWidth, displayInfo.naturalHeight).coerceAtLeast(1)
        val frameScale = (OledStressMath.GRID_W.toFloat() / shortEdge).coerceIn(0.04f, 0.25f)

        val captureArgs = ScreenCaptureInternal.CaptureArgs.Builder()
            .setFrameScale(frameScale)
            .setUseDisplayInstallationOrientation(true)
            .setIncludeSystemOverlays(true)
            .setSecureContentPolicy(
                ScreenCapture.ScreenCaptureParams.SECURE_CONTENT_POLICY_THROW_EXCEPTION
            )
            .setProtectedContentPolicy(
                ScreenCapture.ScreenCaptureParams.PROTECTED_CONTENT_POLICY_THROW_EXCEPTION
            )
            .build()

        val syncListener = ScreenCaptureInternal.createSyncCaptureListener()
        try {
            windowManager.captureDisplay(Display.DEFAULT_DISPLAY, captureArgs, syncListener)
        } catch (t: Throwable) {
            Log.d(TAG, "captureDisplay failed", t)
            return
        }

        val shb = syncListener.buffer
        if (shb == null) {
            // SurfaceFlinger returns null/error when FLAG_SECURE or protected content is active.
            skippedSecureCount++
            return
        }

        val hwBuffer = shb.hardwareBuffer
        if (hwBuffer == null || shb.containsSecureLayers()) {
            skippedSecureCount++
            hwBuffer?.close()
            return
        }

        var hwBitmap: Bitmap? = null
        var swBitmap: Bitmap? = null
        try {
            hwBitmap = shb.asBitmap() ?: return
            swBitmap = hwBitmap.copy(Bitmap.Config.ARGB_8888, false) ?: return
            val w = swBitmap.width
            val h = swBitmap.height
            if (w <= 0 || h <= 0) return

            val pixels = IntArray(w * h)
            swBitmap.getPixels(pixels, 0, w, 0, 0, w, h)

            val brightness = resolveDisplayBrightness(display)
            val totalSamples = store.recordSample(
                argbPixels = pixels,
                srcW = w,
                srcH = h,
                brightnessNorm = brightness,
                deltaSec = SAMPLE_INTERVAL_MS / 1000f,
            )
            lastSampleElapsedMs = SystemClock.elapsedRealtime()

            if (totalSamples == 1L || totalSamples % TELEMETRY_EVERY_N_SAMPLES == 0L) {
                mainHandler.post { onTelemetryUpdated?.invoke() }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Failed processing low-res sample", t)
        } finally {
            swBitmap?.recycle()
            hwBitmap?.recycle()
            hwBuffer.close()
        }
    }

    private fun resolveDisplayBrightness(display: Display): Float {
        val infoBrightness = display.brightnessInfo?.brightness
        if (infoBrightness != null && infoBrightness.isFinite() && infoBrightness > 0f) {
            return infoBrightness.coerceIn(0.05f, 1.0f)
        }
        val sys = Settings.System.getInt(
            context.contentResolver,
            Settings.System.SCREEN_BRIGHTNESS,
            100,
        )
        return (sys / 255f).coerceIn(0.05f, 1.0f)
    }

    companion object {
        private const val TAG = "OledStressTracker"
        const val SAMPLE_INTERVAL_MS = 30_000L
        private const val TELEMETRY_EVERY_N_SAMPLES = 10L
    }
}
