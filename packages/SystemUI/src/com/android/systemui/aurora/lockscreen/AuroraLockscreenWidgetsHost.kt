// SPDX-License-Identifier: Apache-2.0
package com.android.systemui.aurora.lockscreen

import android.app.AlarmManager
import android.app.NotificationManager
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.net.wifi.WifiManager
import android.os.BatteryManager
import android.util.TypedValue
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 4-slot liquid-glass capsule widget bar mounted below the lockscreen clock.
 *
 * - Supports `glass_capsule`, `pill_outline`, and `minimal_mono` styles.
 * - Automatically downgrades to low-power monochrome outline when [setDozing] is `true`
 *   (AOD screen-off mode) to save battery and prevent OLED burn-in.
 */
class AuroraLockscreenWidgetsHost(
    context: Context,
) : LinearLayout(context) {

    private var config: AuroraLockscreenConfig = AuroraLockscreenConfig()
    private var dozing: Boolean = false
    private var torchEnabled: Boolean = false
    private var torchCameraId: String? = null

    init {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER
        val padH = dp(12)
        val padV = dp(4)
        setPadding(padH, padV, padH, padV)
        clipToPadding = false
        clipChildren = false
        resolveTorchCamera()
    }

    fun applyConfig(newConfig: AuroraLockscreenConfig) {
        config = newConfig
        rebuildSlots()
    }

    fun setDozing(isDozing: Boolean) {
        if (dozing == isDozing) return
        dozing = isDozing
        rebuildSlots()
    }

    fun refreshDynamicValues() {
        if (visibility != View.VISIBLE) return
        rebuildSlots()
    }

    private fun rebuildSlots() {
        removeAllViews()
        if (!config.widgetsEnabled) {
            visibility = View.GONE
            return
        }
        val activeSlots = config.widgetSlots.filter { it != "none" }.take(4)
        if (activeSlots.isEmpty()) {
            visibility = View.GONE
            return
        }
        visibility = View.VISIBLE

        val accentColor = resolveAccentColor()
        val gapPx = dp(8)

        activeSlots.forEachIndexed { idx, slotId ->
            val chip = TextView(context).apply {
                text = formatSlotLabel(slotId)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                setTextColor(
                    if (dozing) Color.argb(145, 255, 255, 255)
                    else Color.argb(238, 255, 255, 255),
                )
                gravity = Gravity.CENTER
                maxLines = 1
                setPadding(dp(12), dp(7), dp(12), dp(7))
                background = buildCapsuleBackground(accentColor)
                elevation = if (dozing || config.widgetsStyle == "minimal_mono") 0f else dp(2).toFloat()
                isClickable = !dozing
                isFocusable = false
                if (!dozing) {
                    setOnClickListener {
                        performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                        handleSlotTap(slotId)
                    }
                }
            }
            val lp = LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                if (idx > 0) marginStart = gapPx
            }
            addView(chip, lp)
        }
    }

    private fun buildCapsuleBackground(accentColor: Int): GradientDrawable {
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(20).toFloat()
            when {
                // AOD low-power downgrade: transparent fill + thin monochrome outline
                dozing -> {
                    setColor(Color.TRANSPARENT)
                    setStroke(dp(1), Color.argb(72, 255, 255, 255))
                }
                config.widgetsStyle == "glass_capsule" -> {
                    setColor(Color.argb(46, 255, 255, 255))
                    setStroke(dp(1), Color.argb(96, 255, 255, 255))
                }
                config.widgetsStyle == "pill_outline" -> {
                    setColor(Color.argb(72, 16, 18, 24))
                    val strokeColor = Color.argb(
                        185,
                        Color.red(accentColor),
                        Color.green(accentColor),
                        Color.blue(accentColor),
                    )
                    setStroke(dp(1), strokeColor)
                }
                else -> {
                    setColor(Color.TRANSPARENT)
                    setStroke(0, Color.TRANSPARENT)
                }
            }
        }
    }

    private fun formatSlotLabel(slotId: String): String = when (slotId) {
        "battery" -> {
            val bm = context.getSystemService(BatteryManager::class.java)
            val pct = bm?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
                ?.takeIf { it in 0..100 }
            if (pct != null) "⚡ $pct%" else "⚡ --%"
        }
        "torch" -> if (torchEnabled) "✦ 已开" else "✦ 手电"
        "media" -> "♪ 媒体"
        "weather" -> "☀ ${SimpleDateFormat("E", Locale.getDefault()).format(Date())}"
        "wifi" -> {
            val wm = context.getSystemService(WifiManager::class.java)
            if (wm?.isWifiEnabled == true) "⌁ Wi-Fi" else "⌁ 离线"
        }
        "bluetooth" -> "◈ 蓝牙"
        "dnd" -> {
            val nm = context.getSystemService(NotificationManager::class.java)
            val filter = nm?.currentInterruptionFilter ?: NotificationManager.INTERRUPTION_FILTER_ALL
            if (filter != NotificationManager.INTERRUPTION_FILTER_ALL) "☾ 勿扰开" else "☾ 勿扰"
        }
        "alarm" -> {
            val am = context.getSystemService(AlarmManager::class.java)
            val next = am?.nextAlarmClock?.triggerTime
            if (next != null && next > 0L) {
                "◷ ${SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(next))}"
            } else {
                "◷ 闹钟"
            }
        }
        "calendar" -> "◫ ${SimpleDateFormat("M/d", Locale.getDefault()).format(Date())}"
        else -> slotId
    }

    private fun handleSlotTap(slotId: String) {
        when (slotId) {
            "torch" -> toggleTorch()
            "media" -> {
                val am = context.getSystemService(AudioManager::class.java)
                am?.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE))
                am?.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE))
            }
            "dnd" -> {
                val nm = context.getSystemService(NotificationManager::class.java) ?: return
                val isDnd = nm.currentInterruptionFilter != NotificationManager.INTERRUPTION_FILTER_ALL
                runCatching {
                    nm.setInterruptionFilter(
                        if (isDnd) NotificationManager.INTERRUPTION_FILTER_ALL
                        else NotificationManager.INTERRUPTION_FILTER_PRIORITY,
                    )
                }
                rebuildSlots()
            }
            else -> Unit
        }
    }

    private fun resolveTorchCamera() {
        val cm = context.getSystemService(CameraManager::class.java) ?: return
        runCatching {
            torchCameraId = cm.cameraIdList.firstOrNull { id ->
                cm.getCameraCharacteristics(id)
                    .get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
            }
        }
    }

    private fun toggleTorch() {
        val cm = context.getSystemService(CameraManager::class.java) ?: return
        val id = torchCameraId ?: run {
            resolveTorchCamera()
            torchCameraId
        } ?: return
        val target = !torchEnabled
        runCatching {
            cm.setTorchMode(id, target)
            torchEnabled = target
            rebuildSlots()
        }
    }

    private fun resolveAccentColor(): Int = runCatching {
        context.getColor(android.R.color.system_accent1_200)
    }.getOrDefault(AuroraLockscreenKeys.DEFAULT_EDGE_LIGHT_CUSTOM_COLOR)

    private fun dp(value: Int): Int =
        (value * context.resources.displayMetrics.density).toInt()
}
