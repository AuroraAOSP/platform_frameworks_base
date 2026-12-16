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
import android.provider.Settings
import android.util.TypedValue
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.View
import android.view.WindowInsets
import android.widget.FrameLayout
import android.widget.TextView
import com.android.systemui.plugins.ActivityStarter

/**
 * Bottom-left & bottom-right corner shortcut extension bar driven by
 * `aurora_ls_shortcut_left` and `aurora_ls_shortcut_right`.
 *
 * - Respects navigation bar / gesture bar bottom safe-area insets.
 * - Highlights stateful toggles (torch, DND, mute) in sync with system state.
 * - Uses multi-intent fallback chains so actions resolve cleanly across AOSP/VoltageOS bases.
 * - When a side is set to `"none"`, that corner stays `View.GONE` so stock Keyguard affordances
 *   remain unobstructed. Automatically hides on AOD/Doze and unlock.
 */
class AuroraLockscreenShortcutBar(
    context: Context,
    private val activityStarter: ActivityStarter,
) : FrameLayout(context) {

    private var config: AuroraLockscreenConfig = AuroraLockscreenConfig()
    private var dozing: Boolean = false
    private var torchOn: Boolean = false
    private var torchCameraId: String? = null
    private var navBottomInsetPx: Int = 0

    private val leftButton: TextView
    private val rightButton: TextView

    init {
        clipChildren = false
        clipToPadding = false
        val sizePx = dp(48)
        val marginH = dp(24)
        val marginB = dp(24)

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
        setOnApplyWindowInsetsListener { _, insets ->
            val bottom = insets.getInsets(WindowInsets.Type.navigationBars()).bottom
            if (bottom != navBottomInsetPx) {
                navBottomInsetPx = bottom
                updateButtonBottomMargins()
            }
            insets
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

    fun updateTorchState(enabled: Boolean) {
        if (torchOn == enabled) return
        torchOn = enabled
        if (config.shortcutLeft == "flashlight" || config.shortcutRight == "flashlight") {
            bindButtons()
        }
    }

    fun refreshToggleVisuals() {
        if (visibility == View.VISIBLE) {
            bindButtons()
        }
    }

    private fun updateButtonBottomMargins() {
        val marginB = navBottomInsetPx + dp(18)
        (leftButton.layoutParams as? LayoutParams)?.let { lp ->
            lp.bottomMargin = marginB
            leftButton.layoutParams = lp
        }
        (rightButton.layoutParams as? LayoutParams)?.let { lp ->
            lp.bottomMargin = marginB
            rightButton.layoutParams = lp
        }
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
        styleButton(button, isActionActive(actionId))
        button.setOnClickListener {
            button.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
            executeShortcut(actionId)
        }
    }

    private fun isActionActive(actionId: String): Boolean = when (actionId) {
        "flashlight" -> torchOn
        "mute" -> runCatching {
            val am = context.getSystemService(AudioManager::class.java)
            am != null && am.ringerMode != AudioManager.RINGER_MODE_NORMAL
        }.getOrDefault(false)
        "dnd" -> runCatching {
            val nm = context.getSystemService(NotificationManager::class.java)
            nm != null && nm.currentInterruptionFilter != NotificationManager.INTERRUPTION_FILTER_ALL
        }.getOrDefault(false)
        else -> false
    }

    private fun styleButton(button: TextView, active: Boolean) {
        val accent = AuroraLockscreenKeys.readPrismPrimaryColor(context)
            ?: runCatching { context.getColor(android.R.color.system_accent1_200) }
                .getOrDefault(AuroraLockscreenKeys.DEFAULT_EDGE_LIGHT_CUSTOM_COLOR)
        button.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            if (active) {
                setColor(Color.argb(115, Color.red(accent), Color.green(accent), Color.blue(accent)))
                setStroke(dp(1), Color.argb(225, Color.red(accent), Color.green(accent), Color.blue(accent)))
            } else {
                setColor(Color.argb(56, 255, 255, 255))
                setStroke(dp(1), Color.argb(96, 255, 255, 255))
            }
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
                bindButtons()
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
                bindButtons()
            }
            "camera" -> launchFirstResolvable(
                Intent(MediaStore.INTENT_ACTION_STILL_IMAGE_CAMERA),
                Intent(MediaStore.ACTION_IMAGE_CAPTURE),
            )
            "qr_scanner" -> launchFirstResolvable(
                Intent("android.intent.action.VIEW_QR_CODE"),
                Intent("com.android.systemui.action.QR_CODE_SCANNER"),
                Intent(MediaStore.INTENT_ACTION_STILL_IMAGE_CAMERA),
            )
            "wallet" -> launchFirstResolvable(
                Intent("android.intent.action.VIEW_WALLET"),
                Intent("android.nfc.cardemulation.action.ACTION_CHANGE_DEFAULT"),
                Intent(Settings.ACTION_NFC_PAYMENT_SETTINGS),
            )
            "notes" -> launchFirstResolvable(
                Intent(Intent.ACTION_CREATE_NOTE),
                Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_APP_EMAIL),
            )
            "calculator" -> launchFirstResolvable(
                Intent.makeMainSelectorActivity(Intent.ACTION_MAIN, Intent.CATEGORY_APP_CALCULATOR),
            )
            else -> Unit
        }
    }

    private fun launchFirstResolvable(vararg intents: Intent) {
        val pm = context.packageManager
        val chosen = intents.firstOrNull { candidate ->
            runCatching { candidate.resolveActivity(pm) != null }.getOrDefault(false)
        } ?: intents.firstOrNull() ?: return
        chosen.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        runCatching {
            activityStarter.postStartActivityDismissingKeyguard(chosen, 0)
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
            bindButtons()
        }
    }

    private fun createCornerButton(): TextView = TextView(context).apply {
        gravity = Gravity.CENTER
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
        setTextColor(Color.argb(242, 255, 255, 255))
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
