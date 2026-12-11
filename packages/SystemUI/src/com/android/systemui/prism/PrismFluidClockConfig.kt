// SPDX-License-Identifier: Apache-2.0
package com.android.systemui.prism

import android.os.SystemClock
import android.util.Log
import java.io.File
import org.json.JSONObject

/**
 * Runtime parameters for the ColorOS-style continuous lockscreen-to-home clock unlock animation,
 * read from `/data/system/prism/active/motion.json` (`fluidClock` object).
 */
data class PrismFluidClockParams(
    val enabled: Boolean = true,
    val useFluidDigits: Boolean = true,
    val followHandFactor: Float = 0.24f,
    val clockResponse: Float = 0.42f,
    val clockDamping: Float = 0.92f,
    val iconResponse: Float = 0.40f,
    val iconBounce: Float = 0.06f,
    val fadeEnd: Float = 0.33f,
    val largeStretch: Float = 450f,
    val smallStretch: Float = 80f,
    val homeStretch: Float = 330f,
    val glassDigits: Boolean = true,
)

object PrismFluidClockConfig {
    private const val TAG = "PrismFluidClockConfig"
    private val PATHS = arrayOf(
        "/data/system/prism/active/motion.json",
        "/data/system/prism/active/system/motion.json",
    )
    private const val CHECK_INTERVAL_MS = 500L

    @Volatile private var lastCheckMs = 0L
    @Volatile private var lastModified = -1L
    @Volatile private var cached = PrismFluidClockParams()
    private val listeners = mutableSetOf<() -> Unit>()

    fun params(): PrismFluidClockParams {
        val now = SystemClock.uptimeMillis()
        if (now - lastCheckMs < CHECK_INTERVAL_MS && lastModified != -1L) return cached
        lastCheckMs = now
        val file = PATHS.map(::File).firstOrNull { it.isFile }
        if (file == null) {
            cached = PrismFluidClockParams()
            lastModified = 0L
            return cached
        }
        val mtime = file.lastModified()
        if (mtime == lastModified) return cached
        cached = runCatching {
            val root = JSONObject(file.readText())
            val fc = root.optJSONObject("fluidClock") ?: return@runCatching PrismFluidClockParams()
            PrismFluidClockParams(
                enabled = fc.optBoolean("enabled", true),
                useFluidDigits = fc.optBoolean("useFluidDigits", true),
                followHandFactor = fc.optDouble("followHandFactor", 0.24).toFloat().coerceIn(0f, 1f),
                clockResponse = fc.optDouble("clockResponse", 0.42).toFloat().coerceIn(0.15f, 1f),
                clockDamping = fc.optDouble("clockDamping", 0.92).toFloat().coerceIn(0.5f, 1f),
                iconResponse = fc.optDouble("iconResponse", 0.40).toFloat().coerceIn(0.15f, 1f),
                iconBounce = fc.optDouble("iconBounce", 0.06).toFloat().coerceIn(0f, 0.4f),
                fadeEnd = fc.optDouble("fadeEnd", 0.33).toFloat().coerceIn(0.1f, 0.8f),
                largeStretch = fc.optDouble("largeStretch", 450.0).toFloat().coerceIn(50f, 1000f),
                smallStretch = fc.optDouble("smallStretch", 80.0).toFloat().coerceIn(1f, 500f),
                homeStretch = fc.optDouble("homeStretch", 330.0).toFloat().coerceIn(50f, 1000f),
                glassDigits = fc.optBoolean("glassDigits", true),
            )
        }.onFailure {
            Log.w(TAG, "Invalid motion.json fluidClock section, using defaults", it)
        }.getOrDefault(PrismFluidClockParams())
        lastModified = mtime
        return cached
    }

    fun registerListener(listener: () -> Unit) {
        synchronized(listeners) { listeners.add(listener) }
    }

    fun reload() {
        lastCheckMs = 0L
        lastModified = -1L
        params()
        val snapshot = synchronized(listeners) { listeners.toList() }
        snapshot.forEach {
            runCatching(it).onFailure { e -> Log.w(TAG, "FluidClock listener failed", e) }
        }
    }
}
