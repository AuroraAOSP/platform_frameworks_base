// SPDX-License-Identifier: Apache-2.0
package com.android.systemui.lockscreen

import android.util.Log
import java.io.File
import org.json.JSONObject

/**
 * Reads the lock-screen presentation declared by the active `.prism` pack.
 *
 * The archive is staged by the privileged Prism bridge into
 * `/data/system/prism/active/lockscreen.json`; SystemUI deliberately does not link the whole
 * Prism runtime just to read seven numbers. Unknown/missing fields fall back to AOSP-compatible
 * defaults, and every value is clamped again here so a malformed file cannot break keyguard.
 */
data class PrismClockTheme(
    val clockId: String? = null,
    val seedColor: Int? = null,
    val style: Int? = null,
)

data class PrismWidgetsLayout(
    val enabled: Boolean = true,
    val gridColumns: Int = 4,
    val maxRows: Int = 2,
    val cellGapDp: Int = 4,
    val sidePaddingDp: Int = 14,
    val cornerRadiusDp: Int = 16,
    val maxHeightDp: Int = 220,
    val alignment: String = "center",
    val clock: PrismClockTheme? = null,
)

object PrismLockScreenConfig {
    private const val TAG = "PrismLockScreenConfig"
    private const val FILE = "/data/system/prism/active/lockscreen.json"

    fun load(): PrismWidgetsLayout {
        val file = File(FILE)
        if (!file.isFile) return PrismWidgetsLayout()
        return runCatching {
            val root = JSONObject(file.readText())
            val widgets = root.optJSONObject("widgets")
                ?: return PrismWidgetsLayout()
            val clock = root.optJSONObject("clock")
            PrismWidgetsLayout(
                enabled = widgets.optBoolean("enabled", true),
                gridColumns = widgets.optInt("gridColumns", 4).coerceIn(2, 6),
                maxRows = widgets.optInt("maxRows", 2).coerceIn(1, 4),
                cellGapDp = widgets.optInt("cellGapDp", 4).coerceIn(0, 24),
                sidePaddingDp = widgets.optInt("sidePaddingDp", 14).coerceIn(0, 48),
                cornerRadiusDp = widgets.optInt("cornerRadiusDp", 16).coerceIn(0, 48),
                maxHeightDp = widgets.optInt("maxHeightDp", 220).coerceIn(80, 400),
                alignment = widgets.optString("alignment", "center")
                    .takeIf { it in setOf("start", "center", "end") } ?: "center",
                clock = clock?.let {
                    PrismClockTheme(
                        clockId = it.optString("clockId").takeIf { id -> id.isNotBlank() },
                        seedColor = it.optString("seedColor").takeIf { c -> c.isNotBlank() }
                            ?.let { c -> runCatching { android.graphics.Color.parseColor(c) }.getOrNull() },
                        style = if (it.has("style")) it.optInt("style", 0).coerceIn(0, 93) else null,
                    )
                },
            )
        }.getOrElse {
            Log.w(TAG, "Invalid lockscreen.json; using AOSP defaults", it)
            PrismWidgetsLayout()
        }
    }
}
