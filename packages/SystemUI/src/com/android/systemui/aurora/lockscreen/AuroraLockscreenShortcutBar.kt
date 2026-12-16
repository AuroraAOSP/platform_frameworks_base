// SPDX-License-Identifier: Apache-2.0
package com.android.systemui.aurora.lockscreen

import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.provider.MediaStore
import android.util.TypedValue
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.View
import android.widget.FrameLayout
import android.widget.TextView
import com.android.systemui.plugins.ActivityStarter

/**
 * Bottom-left & bottom-right corner shortcut extension bar driven by
 * `aurora_ls_shortcut_left` and `aurora_ls_shortcut_right`.
 *
 * When a side is set to `"none"`, that corner stays hidden (`View.GONE`) so stock Keyguard
 * affordances remain unobstructed. Automatically hides on AOD/Doze and unlock.
 */
class AuroraLockscreenShortcutBar(
    context: Context,
    private val activityStarter: ActivityStarter,
) : FrameLayout(context) {

    private var config: AuroraLockscreenConfig = AuroraLockscreenConfig()
    private var dozing: Boolean = false
    private var torchOn: Boolean = false
    private var torchCameraId: String? = null

    private val leftButton: TextView
    private val rightButton: TextView

    init {
        clipChildren = false
        clipToPadding = false
        val sizePx = dp(48)
        val marginH = dp(24)
        val marginB = dp(28)

        leftButton = createCornerButton().also { btn ->
            addView(
                btn,
                LayoutParams(sizePx, sizePx).apply {
                    gravity = Gravity.BOTTOM or Gravity.START
                    marginStart = marginH
                    bottomMargin = marginB
                },
            )
        }
        rightButton = createCornerButton().also { btn ->
            addView(
                btn,
                LayoutParams(sizePx, sizePx).apply {
                    gravity = Gravity.BOTTOM or Gravity.END
                    marginEnd = marginH
                    bottomMargin = marginB
                },
            )
        }
        resolveTorchCamera()
    }

    fun applyConfig(newConfig: AuroraLockscreenConfig) {
        config = newConfig
        bindButtons()
    }

    fun setDozing(isDozing: Boolean) {
        if (dozing == isDozing) return
        dozing = isDozing
        visibility = if (dozing) View.GONE else computeVisible()
    }

    private fun computeVisible(): Int {
        val hasAny = config.shortcutLeft != "none" || config.shortcutRight != "none"
        return if (!dozing && hasAny) View.VISIBLE else View.GONE
    }

    private fun bindButtons() {
        bindSingle(leftButton, config.shortcutLeft)
        bindSingle(rightButton, config.shortcutRight)
        visibility = computeVisible()
    }

    private fun bindSingle(button: TextView, actionId: String) {
        if (actionId == "none") {
            button.visibility = View.GONE
            button.setOnClickListener(null)
            return
        }
        button.visibility = View.VISIBLE
        button.text = glyphFor(actionId)
        button.setOnClickListener {
            button.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
            executeShortcut(actionId)
        }
    }

    private fun executeShortcut(actionId: String) {
        when (actionId) {
            "flashlight" -> toggleTorch()
            "mute" -> {
                val am = context.getSystemService(AudioManager::class.java) ?: return
                val next = if (am.ringerMode == AudioManager.RINGER_MODE_NORMAL) {
                    AudioManager.RINGER_MODE_VIBRATE
                } else {
                    AudioManager.RINGER_MODE_NORMAL
                }
                runCatching { am.ringerMode = next }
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
            }
            "camera" -> launchDismissingKeyguard(Intent(MediaStore.INTENT_ACTION_STILL_IMAGE_CAMERA))
            "qr_scanner" -> launchDismissingKeyguard(Intent("android.intent.action.VIEW_QR_CODE"))
            "wallet" -> launchDismissingKeyguard(Intent("android.intent.action.VIEW_WALLET"))
            "notes" -> launchDismissingKeyguard(Intent(Intent.ACTION_CREATE_NOTE))
            "calculator" -> launchDismissingKeyguard(
                Intent.makeMainSelectorActivity(Intent.ACTION_MAIN, Intent.CATEGORY_APP_CALCULATOR),
            )
            else -> Unit
        }
    }

    private fun launchDismissingKeyguard(intent: Intent) {
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        runCatching {
            activityStarter.postStartActivityDismissingKeyguard(intent, 0)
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
        val next = !torchOn
        runCatching {
            cm.setTorchMode(id, next)
            torchOn = next
        }
    }

    private fun createCornerButton(): TextView = TextView(context).apply {
        gravity = Gravity.CENTER
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
        setTextColor(Color.argb(242, 255, 255, 255))
        background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(Color.argb(56, 255, 255, 255))
            setStroke(dp(1), Color.argb(96, 255, 255, 255))
        }
        elevation = dp(2).toFloat()
        isClickable = true
        isFocusable = false
    }

    private fun glyphFor(actionId: String): String = when (actionId) {
        "flashlight" -> "✦"
        "camera" -> "◎"
        "qr_scanner" -> "◫"
        "wallet" -> "◈"
        "dnd" -> "☾"
        "mute" -> "✕"
        "notes" -> "≡"
        "calculator" -> "⊞"
        else -> "·"
    }

    private fun dp(value: Int): Int =
        (value * context.resources.displayMetrics.density).toInt()
}
