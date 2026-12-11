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
import android.database.ContentObserver
import android.net.Uri
import android.os.Handler
import android.os.UserHandle
import android.provider.Settings
import android.util.Log
import com.android.systemui.dagger.SysUISingleton
import com.android.systemui.dagger.qualifiers.Main
import java.util.concurrent.CopyOnWriteArrayList
import javax.inject.Inject

/** Reads and observes Settings.Secure preferences for OLED Burn-In Care. */
@SysUISingleton
class OledBurnInCareConfig @Inject constructor(
    private val context: Context,
    @Main private val mainHandler: Handler,
) {
    data class Snapshot(
        val enabled: Boolean,
        val mode: Int,
        val requireCharging: Boolean,
        val minBatteryPercent: Int,
        val maxDailyMinutes: Int,
        val maxSessionMinutes: Int,
        val maxBrightnessPercent: Int,
        val resetNonce: Long,
    )

    interface Listener {
        fun onConfigChanged(snapshot: Snapshot) {}
        fun onResetRequested() {}
    }

    private val resolver = context.contentResolver
    private val listeners = CopyOnWriteArrayList<Listener>()

    @Volatile
    var snapshot: Snapshot = readSnapshot()
        private set

    private var started = false

    private val observer = object : ContentObserver(mainHandler) {
        override fun onChange(selfChange: Boolean, uri: Uri?) {
            val prev = snapshot
            val next = readSnapshot()
            snapshot = next
            val resetTriggered = next.resetNonce != prev.resetNonce && next.resetNonce > 0L
            for (listener in listeners) {
                listener.onConfigChanged(next)
                if (resetTriggered) {
                    listener.onResetRequested()
                }
            }
        }
    }

    fun start() {
        if (started) return
        started = true
        snapshot = readSnapshot()
        for (key in INPUT_KEYS) {
            resolver.registerContentObserver(
                Settings.Secure.getUriFor(key),
                false,
                observer,
                UserHandle.USER_ALL,
            )
        }
    }

    fun addListener(listener: Listener) {
        listeners.addIfAbsent(listener)
    }

    fun removeListener(listener: Listener) {
        listeners.remove(listener)
    }

    fun writeStatusJson(json: String) {
        try {
            Settings.Secure.putStringForUser(
                resolver,
                KEY_STATUS_JSON,
                json,
                UserHandle.USER_CURRENT,
            )
        } catch (t: Throwable) {
            Log.w(TAG, "Failed writing status json", t)
        }
    }

    fun writePreviewBase64(b64: String) {
        try {
            Settings.Secure.putStringForUser(
                resolver,
                KEY_PREVIEW_B64,
                b64,
                UserHandle.USER_CURRENT,
            )
        } catch (t: Throwable) {
            Log.w(TAG, "Failed writing preview base64", t)
        }
    }

    private fun readSnapshot(): Snapshot {
        val enabled = getInt(KEY_ENABLED, 0) == 1
        val mode = getInt(KEY_MODE, MODE_ADAPTIVE_INVERSE)
            .coerceIn(MODE_ADAPTIVE_INVERSE, MODE_TRANSIENT_REFRESH)
        val requireCharging = getInt(KEY_REQUIRE_CHARGING, 1) == 1
        val minBattery = getInt(KEY_MIN_BATTERY, DEFAULT_MIN_BATTERY).coerceIn(30, 95)
        val maxDailyMin = getInt(KEY_MAX_DAILY_MIN, DEFAULT_MAX_DAILY_MIN).coerceIn(5, 60)
        val maxSessionMin = getInt(KEY_MAX_SESSION_MIN, DEFAULT_MAX_SESSION_MIN).coerceIn(2, 30)
        val maxBrightness = getInt(KEY_MAX_BRIGHTNESS, DEFAULT_MAX_BRIGHTNESS).coerceIn(20, 60)
        val resetNonce = getLong(KEY_RESET_NONCE, 0L)
        return Snapshot(
            enabled = enabled,
            mode = mode,
            requireCharging = requireCharging,
            minBatteryPercent = minBattery,
            maxDailyMinutes = maxDailyMin,
            maxSessionMinutes = maxSessionMin,
            maxBrightnessPercent = maxBrightness,
            resetNonce = resetNonce,
        )
    }

    private fun getInt(key: String, def: Int): Int {
        return try {
            Settings.Secure.getIntForUser(resolver, key, def, UserHandle.USER_CURRENT)
        } catch (t: Throwable) {
            def
        }
    }

    private fun getLong(key: String, def: Long): Long {
        return try {
            Settings.Secure.getLongForUser(resolver, key, def, UserHandle.USER_CURRENT)
        } catch (t: Throwable) {
            def
        }
    }

    companion object {
        private const val TAG = "OledBurnInCareConfig"

        const val KEY_ENABLED = "aurora_oled_burnin_care_enabled"
        const val KEY_MODE = "aurora_oled_burnin_care_mode"
        const val KEY_REQUIRE_CHARGING = "aurora_oled_burnin_care_require_charging"
        const val KEY_MIN_BATTERY = "aurora_oled_burnin_care_min_battery"
        const val KEY_MAX_DAILY_MIN = "aurora_oled_burnin_care_max_daily_min"
        const val KEY_MAX_SESSION_MIN = "aurora_oled_burnin_care_max_session_min"
        const val KEY_MAX_BRIGHTNESS = "aurora_oled_burnin_care_max_brightness"
        const val KEY_RESET_NONCE = "aurora_oled_burnin_care_reset_nonce"
        const val KEY_STATUS_JSON = "aurora_oled_burnin_care_status"
        const val KEY_PREVIEW_B64 = "aurora_oled_burnin_care_preview"

        const val MODE_ADAPTIVE_INVERSE = 0
        const val MODE_TRANSIENT_REFRESH = 1

        const val DEFAULT_MIN_BATTERY = 60
        const val DEFAULT_MAX_DAILY_MIN = 20
        const val DEFAULT_MAX_SESSION_MIN = 10
        const val DEFAULT_MAX_BRIGHTNESS = 40

        private val INPUT_KEYS = listOf(
            KEY_ENABLED,
            KEY_MODE,
            KEY_REQUIRE_CHARGING,
            KEY_MIN_BATTERY,
            KEY_MAX_DAILY_MIN,
            KEY_MAX_SESSION_MIN,
            KEY_MAX_BRIGHTNESS,
            KEY_RESET_NONCE,
        )
    }
}
