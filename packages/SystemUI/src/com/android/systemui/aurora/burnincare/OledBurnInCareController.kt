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

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.hardware.TriggerEvent
import android.hardware.TriggerEventListener
import android.media.AudioManager
import android.os.BatteryManager
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import android.view.Display
import android.view.WindowManager
import com.android.systemui.Dumpable
import com.android.systemui.dagger.SysUISingleton
import com.android.systemui.dagger.qualifiers.Main
import com.android.systemui.doze.DozeMachine
import com.android.systemui.dump.DumpManager
import com.android.systemui.keyguard.WakefulnessLifecycle
import com.android.systemui.util.sensors.AsyncSensorManager
import java.io.PrintWriter
import java.util.Locale
import javax.inject.Inject
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import org.json.JSONObject

/**
 * State machine & safety gatekeeper for OLED Burn-In Care.
 *
 * Hooks into [DozeMachine.State.DOZE_AOD_PAUSED] (face-down AOD off), verifies prolonged flat
 * face-down stillness + power/thermal/quota guardrails, drives [OledCompensationOverlay], and
 * dismisses in <50ms upon pickup, tilt, proximity-far, touch, wake-up, or thermal/power abort.
 */
@SysUISingleton
class OledBurnInCareController @Inject constructor(
    private val context: Context,
    private val sensorManager: AsyncSensorManager,
    private val powerManager: PowerManager,
    private val audioManager: AudioManager,
    windowManager: WindowManager,
    private val wakefulnessLifecycle: WakefulnessLifecycle,
    private val dumpManager: DumpManager,
    @Main private val mainHandler: Handler,
    private val config: OledBurnInCareConfig,
    private val store: OledStressStore,
    private val stressTracker: OledStressTracker,
) : Dumpable {

    enum class State {
        IDLE,
        ARMED,
        RUNNING,
        STOPPING,
    }

    private val overlay = OledCompensationOverlay(context, windowManager, mainHandler)
    private val wakeLock: PowerManager.WakeLock = powerManager.newWakeLock(
        PowerManager.PARTIAL_WAKE_LOCK,
        "Aurora:OledBurnInCare",
    ).apply { setReferenceCounted(false) }

    private val accelSensor: Sensor? = sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
    private val proxSensor: Sensor? = sensorManager.getDefaultSensor(Sensor.TYPE_PROXIMITY)
    private val pickupSensor: Sensor? =
        sensorManager.getDefaultSensor(Sensor.TYPE_PICK_UP_GESTURE)
    private val sigMotionSensor: Sensor? =
        sensorManager.getDefaultSensor(Sensor.TYPE_SIGNIFICANT_MOTION)

    private val sensorsAvailable: Boolean
        get() = accelSensor != null && proxSensor != null

    @Volatile
    private var state: State = State.IDLE

    private var started = false
    private var activeDozeService: DozeMachine.Service? = null
    private var inDozePaused = false

    private var sensorsRegistered = false
    private var batteryReceiverRegistered = false
    private var pickupTriggerArmed = false
    private var sigMotionTriggerArmed = false

    private var stillStartMs = 0L
    private var lastAx = 0f
    private var lastAy = 0f
    private var lastAz = 0f
    private var hasLastAccel = false
    private var proxNear = true

    private var runStartMs = 0L
    private var activeCompArgb: IntArray? = null
    private var activeBrightness = 0.4f
    private var lastStopReason = "none"

    private val sessionTimeoutRunnable = Runnable {
        stopImmediate("session_limit", restoreScreenOff = true)
    }

    private val safetyTickRunnable = object : Runnable {
        override fun run() {
            if (state != State.RUNNING) return
            val failReason = checkRunningSafety()
            if (failReason != null) {
                stopImmediate(failReason, restoreScreenOff = true)
                return
            }
            mainHandler.postDelayed(this, SAFETY_TICK_MS)
        }
    }

    private val armTimeoutRunnable = Runnable {
        if (state == State.ARMED) {
            stopImmediate("arm_timeout", restoreScreenOff = false)
        }
    }

    private val accelListener = object : SensorEventListener {
        override fun onSensorChanged(event: SensorEvent) {
            if (event.values.size < 3) return
            val ax = event.values[0]
            val ay = event.values[1]
            val az = event.values[2]
            when (state) {
                State.ARMED -> handleArmedAccel(ax, ay, az)
                State.RUNNING -> handleRunningAccel(ax, ay, az)
                else -> Unit
            }
        }

        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
    }

    private val proxListener = object : SensorEventListener {
        override fun onSensorChanged(event: SensorEvent) {
            if (event.values.isEmpty()) return
            val maxRange = proxSensor?.maximumRange ?: 5f
            val dist = event.values[0]
            val isNear = dist < min(maxRange, 5f)
            proxNear = isNear
            if (!isNear) {
                when (state) {
                    State.ARMED -> stopImmediate("prox_far", restoreScreenOff = false)
                    State.RUNNING -> stopImmediate("prox_far", restoreScreenOff = false)
                    else -> Unit
                }
            }
        }

        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
    }

    private val pickupTriggerListener = object : TriggerEventListener() {
        override fun onTrigger(event: TriggerEvent?) {
            pickupTriggerArmed = false
            if (state == State.RUNNING || state == State.ARMED) {
                stopImmediate("pickup_gesture", restoreScreenOff = false)
            }
        }
    }

    private val sigMotionTriggerListener = object : TriggerEventListener() {
        override fun onTrigger(event: TriggerEvent?) {
            sigMotionTriggerArmed = false
            if (state == State.RUNNING || state == State.ARMED) {
                stopImmediate("significant_motion", restoreScreenOff = false)
            }
        }
    }

    private val batteryReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (state != State.RUNNING) return
            val reason = checkBatteryIntent(intent, isStarting = false)
            if (reason != null) {
                stopImmediate(reason, restoreScreenOff = true)
            }
        }
    }

    private val wakeObserver = object : WakefulnessLifecycle.Observer {
        override fun onStartedWakingUp() {
            if (state == State.ARMED || state == State.RUNNING) {
                stopImmediate("wake_up", restoreScreenOff = false)
            }
        }
    }

    private val configListener = object : OledBurnInCareConfig.Listener {
        override fun onConfigChanged(snapshot: OledBurnInCareConfig.Snapshot) {
            if (!snapshot.enabled && (state == State.ARMED || state == State.RUNNING)) {
                stopImmediate("disabled", restoreScreenOff = true)
            }
            publishTelemetry()
        }

        override fun onResetRequested() {
            if (state == State.RUNNING) {
                stopImmediate("reset_requested", restoreScreenOff = true)
            }
            store.resetAll()
            lastStopReason = "reset"
            publishTelemetry()
        }
    }

    fun start() {
        if (started) return
        started = true
        stressTracker.isCompensationRunning = { state == State.RUNNING }
        stressTracker.onTelemetryUpdated = { publishTelemetry() }
        dumpManager.registerNormalDumpable("OledBurnInCare", this)
        config.addListener(configListener)
        wakefulnessLifecycle.addObserver(wakeObserver)
        publishTelemetry()
    }

    fun onDozeStateChanged(
        oldState: DozeMachine.State,
        newState: DozeMachine.State,
        dozeService: DozeMachine.Service,
    ) {
        activeDozeService = dozeService
        val wasPaused = inDozePaused
        inDozePaused = (newState == DozeMachine.State.DOZE_AOD_PAUSED)

        if (newState == DozeMachine.State.DOZE_AOD_PAUSED) {
            tryArm()
        } else if (wasPaused || oldState == DozeMachine.State.DOZE_AOD_PAUSED) {
            if (state == State.ARMED || state == State.RUNNING) {
                stopImmediate("doze_exit_${newState.name.lowercase(Locale.US)}", restoreScreenOff = false)
            }
        }
    }

    fun onDozeDestroyed() {
        inDozePaused = false
        if (state == State.ARMED || state == State.RUNNING) {
            stopImmediate("doze_destroyed", restoreScreenOff = false)
        }
        activeDozeService = null
    }

    private fun tryArm() {
        val snap = config.snapshot
        if (!snap.enabled) return
        if (state != State.IDLE) return

        val precheckFail = checkPreStartSafety(snap)
        if (precheckFail != null) {
            lastStopReason = precheckFail
            publishTelemetry()
            return
        }

        state = State.ARMED
        stillStartMs = 0L
        hasLastAccel = false
        proxNear = true
        acquireWakeLock(ARM_WAKELOCK_TIMEOUT_MS)
        registerSensors(forRunning = false)
        mainHandler.removeCallbacks(armTimeoutRunnable)
        mainHandler.postDelayed(armTimeoutRunnable, ARM_MAX_WAIT_MS)
        publishTelemetry()
    }

    private fun handleArmedAccel(ax: Float, ay: Float, az: Float) {
        val now = SystemClock.elapsedRealtime()
        if (az > FACE_DOWN_AZ_ARM_ABORT) {
            stopImmediate("not_face_down", restoreScreenOff = false)
            return
        }
        val isFaceDown = az <= FACE_DOWN_AZ_ARM_THRESHOLD
        val isStill = if (!hasLastAccel) {
            true
        } else {
            abs(ax - lastAx) <= STILLNESS_DELTA_MAX &&
                abs(ay - lastAy) <= STILLNESS_DELTA_MAX &&
                abs(az - lastAz) <= STILLNESS_DELTA_MAX
        }
        lastAx = ax
        lastAy = ay
        lastAz = az
        hasLastAccel = true

        if (isFaceDown && isStill && proxNear) {
            if (stillStartMs == 0L) {
                stillStartMs = now
            } else if (now - stillStartMs >= ARM_STILLNESS_MS) {
                startRunning()
            }
        } else {
            stillStartMs = 0L
        }
    }

    private fun handleRunningAccel(ax: Float, ay: Float, az: Float) {
        if (az > FACE_DOWN_AZ_RUN_ABORT) {
            stopImmediate("tilt_abort", restoreScreenOff = false)
            return
        }
        if (hasLastAccel) {
            val maxDelta = max(
                abs(ax - lastAx),
                max(abs(ay - lastAy), abs(az - lastAz)),
            )
            if (maxDelta >= RUNNING_JERK_ABORT) {
                stopImmediate("motion_abort", restoreScreenOff = false)
                return
            }
        }
        lastAx = ax
        lastAy = ay
        lastAz = az
        hasLastAccel = true
    }

    private fun startRunning() {
        if (state != State.ARMED) return
        mainHandler.removeCallbacks(armTimeoutRunnable)

        val snap = config.snapshot
        val dozeService = activeDozeService
        if (!snap.enabled || !inDozePaused || dozeService == null) {
            stopImmediate("state_changed", restoreScreenOff = false)
            return
        }

        val failReason = checkPreStartSafety(snap)
        if (failReason != null) {
            stopImmediate(failReason, restoreScreenOff = false)
            return
        }

        val dailyLimitSec = snap.maxDailyMinutes * 60
        val remainingDailySec = dailyLimitSec - store.getTodayRunSeconds()
        if (remainingDailySec < MIN_REMAINING_QUOTA_SEC) {
            stopImmediate("daily_quota_reached", restoreScreenOff = false)
            return
        }
        val allowedSessionSec = min(snap.maxSessionMinutes * 60, remainingDailySec)

        var compArgb: IntArray? = null
        if (snap.mode == OledBurnInCareConfig.MODE_ADAPTIVE_INVERSE) {
            compArgb = store.buildCompensationArgb()
            if (compArgb == null) {
                stopImmediate("already_uniform", restoreScreenOff = false)
                return
            }
        }

        val brightness = (snap.maxBrightnessPercent / 100f).coerceIn(0.20f, 0.60f)
        state = State.RUNNING
        runStartMs = SystemClock.elapsedRealtime()
        activeCompArgb = compArgb
        activeBrightness = brightness

        acquireWakeLock((allowedSessionSec + 30L) * 1000L)
        registerSensors(forRunning = true)
        registerBatteryReceiver()

        try {
            overlay.show(
                mode = snap.mode,
                compArgb = compArgb,
                brightnessFloat = brightness,
                onTouchInterrupt = { stopImmediate("touch", restoreScreenOff = true) },
            )
            dozeService.setDozeScreenBrightness(brightness)
            dozeService.setDozeScreenState(Display.STATE_ON)
        } catch (t: Throwable) {
            Log.w(TAG, "Failed starting compensation overlay", t)
            stopImmediate("overlay_error", restoreScreenOff = true)
            return
        }

        mainHandler.removeCallbacks(sessionTimeoutRunnable)
        mainHandler.postDelayed(sessionTimeoutRunnable, allowedSessionSec * 1000L)
        mainHandler.removeCallbacks(safetyTickRunnable)
        mainHandler.postDelayed(safetyTickRunnable, SAFETY_TICK_MS)
        publishTelemetry()
    }

    private fun stopImmediate(reason: String, restoreScreenOff: Boolean) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.postAtFrontOfQueue { stopImmediate(reason, restoreScreenOff) }
            return
        }
        if (state == State.IDLE || state == State.STOPPING) return

        val wasRunning = (state == State.RUNNING)
        state = State.STOPPING

        // Step 1: Instantly dismiss the overlay (<50ms target).
        overlay.hideImmediate()

        // Step 2: Restore screen off ONLY when still inside DOZE_AOD_PAUSED.
        if (wasRunning && restoreScreenOff && inDozePaused) {
            try {
                activeDozeService?.setDozeScreenState(Display.STATE_OFF)
            } catch (t: Throwable) {
                Log.w(TAG, "Failed restoring STATE_OFF", t)
            }
        }

        // Step 3: Cancel timers, sensors, and broadcast receivers.
        mainHandler.removeCallbacks(armTimeoutRunnable)
        mainHandler.removeCallbacks(sessionTimeoutRunnable)
        mainHandler.removeCallbacks(safetyTickRunnable)
        unregisterSensors()
        unregisterBatteryReceiver()

        // Step 4: Closed-loop optical dose feedback & quota accounting.
        val compToFeedback = activeCompArgb
        val brightnessUsed = activeBrightness
        activeCompArgb = null
        if (wasRunning && runStartMs > 0L) {
            val runSec = (SystemClock.elapsedRealtime() - runStartMs) / 1000f
            runStartMs = 0L
            if (runSec >= 1f) {
                store.recordCompensationRun(compToFeedback, brightnessUsed, runSec)
            }
        }

        lastStopReason = reason
        releaseWakeLock()
        state = State.IDLE
        publishTelemetry()
    }

    private fun checkPreStartSafety(snap: OledBurnInCareConfig.Snapshot): String? {
        if (!sensorsAvailable) return "no_sensors"
        if (isAudioCallOrAlarmActive()) return "call_active"
        if (powerManager.currentThermalStatus >= PowerManager.THERMAL_STATUS_MODERATE) {
            return "thermal_throttling"
        }
        val batteryIntent = context.registerReceiver(
            null,
            IntentFilter(Intent.ACTION_BATTERY_CHANGED),
        )
        val batteryReason = checkBatteryIntent(batteryIntent, isStarting = true)
        if (batteryReason != null) return batteryReason

        val dailyLimitSec = snap.maxDailyMinutes * 60
        if (store.getTodayRunSeconds() >= dailyLimitSec) return "daily_quota_reached"
        return null
    }

    private fun checkRunningSafety(): String? {
        if (!config.snapshot.enabled) return "disabled"
        if (!inDozePaused) return "doze_exit"
        if (isAudioCallOrAlarmActive()) return "call_active"
        if (powerManager.currentThermalStatus >= PowerManager.THERMAL_STATUS_MODERATE) {
            return "thermal_throttling"
        }
        val batteryIntent = context.registerReceiver(
            null,
            IntentFilter(Intent.ACTION_BATTERY_CHANGED),
        )
        return checkBatteryIntent(batteryIntent, isStarting = false)
    }

    private fun checkBatteryIntent(intent: Intent?, isStarting: Boolean): String? {
        if (intent == null) return "battery_unknown"
        val snap = config.snapshot

        val plugged = intent.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0
        val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, 100).coerceAtLeast(1)
        val pct = if (level >= 0) (level * 100) / scale else 0
        val tempTenths = intent.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0)

        val tempLimit = if (isStarting) TEMP_START_MAX_TENTHS_C else TEMP_RUN_ABORT_TENTHS_C
        if (tempTenths >= tempLimit) return "temp_high_${tempTenths / 10}c"

        if (snap.requireCharging) {
            if (!plugged) return "not_charging"
        } else if (!plugged && pct < snap.minBatteryPercent) {
            return "low_battery_${pct}pct"
        }
        return null
    }

    private fun isAudioCallOrAlarmActive(): Boolean {
        val mode = audioManager.mode
        return mode == AudioManager.MODE_RINGTONE ||
            mode == AudioManager.MODE_IN_CALL ||
            mode == AudioManager.MODE_IN_COMMUNICATION
    }

    private fun registerSensors(forRunning: Boolean) {
        if (!sensorsRegistered) {
            accelSensor?.let {
                sensorManager.registerListener(
                    accelListener,
                    it,
                    SensorManager.SENSOR_DELAY_UI,
                    mainHandler,
                )
            }
            proxSensor?.let {
                sensorManager.registerListener(
                    proxListener,
                    it,
                    SensorManager.SENSOR_DELAY_NORMAL,
                    mainHandler,
                )
            }
            sensorsRegistered = true
        }
        if (forRunning) {
            if (!pickupTriggerArmed && pickupSensor != null) {
                pickupTriggerArmed = sensorManager.requestTriggerSensor(
                    pickupTriggerListener,
                    pickupSensor,
                )
            }
            if (!sigMotionTriggerArmed && sigMotionSensor != null) {
                sigMotionTriggerArmed = sensorManager.requestTriggerSensor(
                    sigMotionTriggerListener,
                    sigMotionSensor,
                )
            }
        }
    }

    private fun unregisterSensors() {
        if (sensorsRegistered) {
            sensorManager.unregisterListener(accelListener)
            sensorManager.unregisterListener(proxListener)
            sensorsRegistered = false
        }
        if (pickupTriggerArmed && pickupSensor != null) {
            sensorManager.cancelTriggerSensor(pickupTriggerListener, pickupSensor)
            pickupTriggerArmed = false
        }
        if (sigMotionTriggerArmed && sigMotionSensor != null) {
            sensorManager.cancelTriggerSensor(sigMotionTriggerListener, sigMotionSensor)
            sigMotionTriggerArmed = false
        }
    }

    private fun registerBatteryReceiver() {
        if (batteryReceiverRegistered) return
        context.registerReceiver(
            batteryReceiver,
            IntentFilter(Intent.ACTION_BATTERY_CHANGED),
            Context.RECEIVER_EXPORTED,
        )
        batteryReceiverRegistered = true
    }

    private fun unregisterBatteryReceiver() {
        if (!batteryReceiverRegistered) return
        try {
            context.unregisterReceiver(batteryReceiver)
        } catch (_: Throwable) {
        }
        batteryReceiverRegistered = false
    }

    private fun acquireWakeLock(timeoutMs: Long) {
        try {
            wakeLock.acquire(timeoutMs)
        } catch (t: Throwable) {
            Log.w(TAG, "Failed acquiring wakelock", t)
        }
    }

    private fun releaseWakeLock() {
        try {
            if (wakeLock.isHeld) {
                wakeLock.release()
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Failed releasing wakelock", t)
        }
    }

    private fun publishTelemetry() {
        val summary = store.getSnapshotSummary()
        val stats = summary.stats
        val maxP95 = max(stats.p95R, max(stats.p95G, stats.p95B))
        val maxVal = max(stats.maxR, max(stats.maxG, stats.maxB))
        val json = JSONObject().apply {
            put("state", state.name)
            put("todaySec", summary.todayRunSec)
            put("samples", summary.totalSamples)
            put("lastStop", lastStopReason)
            put("spread", String.format(Locale.US, "%.3f", stats.maxSpread).toDouble())
            put("p95Stress", String.format(Locale.US, "%.2f", maxP95).toDouble())
            put("maxStress", String.format(Locale.US, "%.2f", maxVal).toDouble())
            put("sensorOk", sensorsAvailable)
        }.toString()
        config.writeStatusJson(json)
        config.writePreviewBase64(store.encodePreviewBase64())
    }

    override fun dump(pw: PrintWriter, args: Array<out String>) {
        val snap = config.snapshot
        val summary = store.getSnapshotSummary()
        pw.println("OledBurnInCare:")
        pw.println("  state=$state inDozePaused=$inDozePaused sensorsAvailable=$sensorsAvailable")
        pw.println("  lastStopReason=$lastStopReason")
        pw.println(
            "  config: enabled=${snap.enabled} mode=${snap.mode} " +
                "requireCharging=${snap.requireCharging} minBattery=${snap.minBatteryPercent}% " +
                "maxDaily=${snap.maxDailyMinutes}m maxSession=${snap.maxSessionMinutes}m " +
                "maxBrightness=${snap.maxBrightnessPercent}%",
        )
        pw.println(
            "  store: todayRunSec=${summary.todayRunSec} totalSamples=${summary.totalSamples} " +
                "skippedSecure=${stressTracker.skippedSecureCount} " +
                "spread=${String.format(Locale.US, "%.3f", summary.stats.maxSpread)} " +
                "p95=(${String.format(Locale.US, "%.1f", summary.stats.p95R)}," +
                "${String.format(Locale.US, "%.1f", summary.stats.p95G)}," +
                "${String.format(Locale.US, "%.1f", summary.stats.p95B)})",
        )
    }

    companion object {
        private const val TAG = "OledBurnInCareController"

        private const val FACE_DOWN_AZ_ARM_THRESHOLD = -8.5f
        private const val FACE_DOWN_AZ_ARM_ABORT = -5.0f
        private const val FACE_DOWN_AZ_RUN_ABORT = -7.5f
        private const val STILLNESS_DELTA_MAX = 0.35f
        private const val RUNNING_JERK_ABORT = 1.5f

        private const val ARM_STILLNESS_MS = 10_000L
        private const val ARM_MAX_WAIT_MS = 20_000L
        private const val ARM_WAKELOCK_TIMEOUT_MS = 25_000L
        private const val SAFETY_TICK_MS = 30_000L
        private const val MIN_REMAINING_QUOTA_SEC = 10

        private const val TEMP_START_MAX_TENTHS_C = 380
        private const val TEMP_RUN_ABORT_TENTHS_C = 400
    }
}
