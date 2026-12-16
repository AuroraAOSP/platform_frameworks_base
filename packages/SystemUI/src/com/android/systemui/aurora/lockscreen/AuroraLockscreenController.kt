// SPDX-License-Identifier: Apache-2.0
package com.android.systemui.aurora.lockscreen

import android.app.Notification
import android.content.Context
import android.content.Intent
import android.graphics.PixelFormat
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.service.notification.NotificationListenerService.RankingMap
import android.service.notification.StatusBarNotification
import android.util.Log
import android.view.Choreographer
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.InputEvent
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import com.android.systemui.CoreStartable
import com.android.systemui.dagger.SysUISingleton
import com.android.systemui.dagger.qualifiers.Main
import com.android.systemui.plugins.ActivityStarter
import com.android.systemui.plugins.statusbar.StatusBarStateController
import com.android.systemui.settings.DisplayTracker
import com.android.systemui.settings.UserTracker
import com.android.systemui.shared.system.InputChannelCompat
import com.android.systemui.shared.system.InputMonitorCompat
import com.android.systemui.statusbar.NotificationListener
import com.android.systemui.statusbar.policy.KeyguardStateController
import java.util.concurrent.Executor
import javax.inject.Inject
import kotlin.math.hypot

/**
 * Decoupled CoreStartable orchestrating AuroraAOSP lockscreen extensions with minimal native
 * Keyguard footprint (designed for clean porting across AOSP 17 / VoltageOS 17 bases):
 *
 * 1. [AuroraLockscreenWidgetsHost] — 4-slot liquid-glass widget bar below the lockscreen clock
 *    with automatic AOD low-power downgrade.
 * 2. [AuroraEdgeLightOverlay] — new-notification / AOD edge breathing light following `.prism`
 *    tokens or notification accent color, cleanly cancelled on unlock/screen-off.
 * 3. [AuroraLockscreenShortcutBar] — bottom-left / bottom-right corner shortcut extensions.
 * 4. Long-press empty lockscreen region to launch [AuroraLockscreenKeys.ACTION_LOCKSCREEN_STUDIO].
 */
@SysUISingleton
class AuroraLockscreenController
@Inject
constructor(
    private val context: Context,
    private val windowManager: WindowManager,
    private val keyguardStateController: KeyguardStateController,
    private val statusBarStateController: StatusBarStateController,
    private val notificationListener: NotificationListener,
    private val activityStarter: ActivityStarter,
    private val displayTracker: DisplayTracker,
    private val userTracker: UserTracker,
    private val powerManager: PowerManager,
    @Main private val mainExecutor: Executor,
) : CoreStartable {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val settingsObserver = AuroraLockscreenSettingsObserver(context) {
        mainHandler.post { reloadConfig() }
    }

    private var config: AuroraLockscreenConfig = AuroraLockscreenConfig()
    private var widgetsHost: AuroraLockscreenWidgetsHost? = null
    private var shortcutBar: AuroraLockscreenShortcutBar? = null
    private var edgeLightOverlay: AuroraEdgeLightOverlay? = null

    private var inputMonitor: InputMonitorCompat? = null
    private var inputReceiver: InputChannelCompat.InputEventReceiver? = null
    private var longPressDownX = 0f
    private var longPressDownY = 0f
    private var longPressPending = false
    private val longPressRunnable = Runnable {
        if (!longPressPending) return@Runnable
        longPressPending = false
        if (isKeyguardInteractiveVisible() && config.longPressEdit) {
            widgetsHost?.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            launchLockscreenStudio()
        }
    }

    private val keyguardCallback = object : KeyguardStateController.Callback {
        override fun onKeyguardShowingChanged() {
            mainHandler.post { syncOverlayVisibility() }
        }

        override fun onUnlockedChanged() {
            mainHandler.post { syncOverlayVisibility() }
        }
    }

    private val statusBarStateListener = object : StatusBarStateController.StateListener {
        override fun onDozingChanged(isDozing: Boolean) {
            mainHandler.post { syncOverlayVisibility() }
        }

        override fun onStateChanged(newState: Int) {
            mainHandler.post { syncOverlayVisibility() }
        }
    }

    private val userCallback = object : UserTracker.Callback {
        override fun onUserChanged(newUser: Int, userContext: Context) {
            mainHandler.post { reloadConfig() }
        }
    }

    private val notificationHandler = object : NotificationListener.NotificationHandler {
        override fun onNotificationPosted(sbn: StatusBarNotification, rankingMap: RankingMap) {
            val n = sbn.notification ?: return
            if (sbn.isOngoing || (n.flags and Notification.FLAG_GROUP_SUMMARY) != 0) return
            mainHandler.post {
                val shouldPulse = keyguardStateController.isShowing ||
                    statusBarStateController.isDozing ||
                    !powerManager.isInteractive
                if (shouldPulse && config.edgeLightEnabled) {
                    ensureEdgeLightOverlay()
                    edgeLightOverlay?.triggerPulse(
                        notificationAccentColor = n.color,
                        prismTokenColor = resolvePrismTokenColor(),
                    )
                }
            }
        }

        override fun onNotificationRemoved(sbn: StatusBarNotification, rankingMap: RankingMap) = Unit
        override fun onNotificationRankingUpdate(rankingMap: RankingMap) = Unit
        override fun onNotificationsInitialized() = Unit
    }

    override fun start() {
        settingsObserver.register()
        userTracker.addCallback(userCallback, mainExecutor)
        keyguardStateController.addCallback(keyguardCallback)
        statusBarStateController.addCallback(statusBarStateListener)
        notificationListener.addNotificationHandler(notificationHandler)
        reloadConfig()
    }

    fun destroy() {
        cancelLongPress()
        stopLongPressMonitor()
        settingsObserver.unregister()
        userTracker.removeCallback(userCallback)
        keyguardStateController.removeCallback(keyguardCallback)
        statusBarStateController.removeCallback(statusBarStateListener)
        notificationListener.removeNotificationHandler(notificationHandler)
        detachAllOverlays()
    }

    private fun reloadConfig() {
        config = AuroraLockscreenConfig.read(context, userTracker.userId)
        widgetsHost?.applyConfig(config)
        shortcutBar?.applyConfig(config)
        edgeLightOverlay?.applyConfig(config)
        syncOverlayVisibility()
    }

    private fun isKeyguardInteractiveVisible(): Boolean =
        keyguardStateController.isShowing &&
            !keyguardStateController.isOccluded &&
            !statusBarStateController.isDozing

    private fun syncOverlayVisibility() {
        val showing = keyguardStateController.isShowing && !keyguardStateController.isOccluded
        val dozing = statusBarStateController.isDozing

        if (!showing) {
            // Cleanly fall back on unlock: hide widgets/shortcuts, cancel edge light, stop gesture monitor
            cancelLongPress()
            stopLongPressMonitor()
            edgeLightOverlay?.cancelAndHide()
            widgetsHost?.visibility = View.GONE
            shortcutBar?.visibility = View.GONE
            return
        }

        // Widgets host (visible on lockscreen and low-power downgraded on AOD)
        if (config.widgetsEnabled) {
            ensureWidgetsHost()
            widgetsHost?.applyConfig(config)
            widgetsHost?.setDozing(dozing)
            widgetsHost?.refreshDynamicValues()
        } else {
            widgetsHost?.visibility = View.GONE
        }

        // Bottom corner shortcuts (hidden on AOD)
        if (!dozing && (config.shortcutLeft != "none" || config.shortcutRight != "none")) {
            ensureShortcutBar()
            shortcutBar?.applyConfig(config)
            shortcutBar?.setDozing(false)
        } else {
            shortcutBar?.setDozing(true)
            shortcutBar?.visibility = View.GONE
        }

        // Long-press monitor (active only when interactive on lockscreen)
        if (!dozing && config.longPressEdit) {
            startLongPressMonitor()
        } else {
            cancelLongPress()
            stopLongPressMonitor()
        }
    }

    private fun ensureWidgetsHost() {
        if (widgetsHost != null) return
        val host = AuroraLockscreenWidgetsHost(context).apply {
            applyConfig(config)
        }
        val dm = context.resources.displayMetrics
        val topOffset = (dm.heightPixels * 0.30f).toInt()
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            y = topOffset
            title = "AuroraLockscreenWidgets"
        }
        runCatching {
            windowManager.addView(host, lp)
            widgetsHost = host
        }.onFailure { Log.w(TAG, "Unable to attach widgets host overlay", it) }
    }

    private fun ensureShortcutBar() {
        if (shortcutBar != null) return
        val bar = AuroraLockscreenShortcutBar(context, activityStarter).apply {
            applyConfig(config)
        }
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            (112 * context.resources.displayMetrics.density).toInt(),
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.BOTTOM or Gravity.FILL_HORIZONTAL
            title = "AuroraLockscreenShortcuts"
        }
        runCatching {
            windowManager.addView(bar, lp)
            shortcutBar = bar
        }.onFailure { Log.w(TAG, "Unable to attach shortcut bar overlay", it) }
    }

    private fun ensureEdgeLightOverlay() {
        if (edgeLightOverlay != null) return
        val overlay = AuroraEdgeLightOverlay(context).apply {
            applyConfig(config)
        }
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            title = "AuroraEdgeLightOverlay"
        }
        runCatching {
            windowManager.addView(overlay, lp)
            edgeLightOverlay = overlay
        }.onFailure { Log.w(TAG, "Unable to attach edge light overlay", it) }
    }

    private fun detachAllOverlays() {
        widgetsHost?.let { runCatching { windowManager.removeViewImmediate(it) } }
        shortcutBar?.let { runCatching { windowManager.removeViewImmediate(it) } }
        edgeLightOverlay?.let {
            it.cancelAndHide()
            runCatching { windowManager.removeViewImmediate(it) }
        }
        widgetsHost = null
        shortcutBar = null
        edgeLightOverlay = null
    }

    private fun startLongPressMonitor() {
        if (inputMonitor != null) return
        runCatching {
            val monitor = InputMonitorCompat(TAG, displayTracker.defaultDisplayId)
            inputMonitor = monitor
            inputReceiver = monitor.getInputReceiver(
                Looper.getMainLooper(),
                Choreographer.getInstance(),
                ::onLockscreenInputEvent,
            )
        }.onFailure { Log.w(TAG, "Unable to start lockscreen long-press monitor", it) }
    }

    private fun stopLongPressMonitor() {
        inputReceiver?.dispose()
        inputReceiver = null
        inputMonitor?.dispose()
        inputMonitor = null
    }

    private fun onLockscreenInputEvent(event: InputEvent) {
        if (event !is MotionEvent || !event.isTouchEvent) return
        if (!isKeyguardInteractiveVisible() || !config.longPressEdit) {
            cancelLongPress()
            return
        }
        val dm = context.resources.displayMetrics
        val slopPx = 18f * dm.density
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                val yFrac = event.rawY / dm.heightPixels.coerceAtLeast(1).toFloat()
                // Only arm long-press in the central empty lockscreen band (avoid status bar & bottom shortcuts)
                if (yFrac in 0.16f..0.76f) {
                    longPressDownX = event.rawX
                    longPressDownY = event.rawY
                    longPressPending = true
                    mainHandler.removeCallbacks(longPressRunnable)
                    mainHandler.postDelayed(longPressRunnable, LONG_PRESS_TIMEOUT_MS)
                }
            }
            MotionEvent.ACTION_MOVE -> {
                if (longPressPending) {
                    val dist = hypot(event.rawX - longPressDownX, event.rawY - longPressDownY)
                    if (dist > slopPx) cancelLongPress()
                }
            }
            MotionEvent.ACTION_POINTER_DOWN,
            MotionEvent.ACTION_UP,
            MotionEvent.ACTION_CANCEL -> cancelLongPress()
        }
    }

    private fun cancelLongPress() {
        longPressPending = false
        mainHandler.removeCallbacks(longPressRunnable)
    }

    private fun launchLockscreenStudio() {
        val intent = Intent(AuroraLockscreenKeys.ACTION_LOCKSCREEN_STUDIO).apply {
            addCategory(Intent.CATEGORY_DEFAULT)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }
        runCatching {
            activityStarter.postStartActivityDismissingKeyguard(intent, 0)
        }.onFailure { Log.w(TAG, "Unable to launch Lockscreen Studio", it) }
    }

    private fun resolvePrismTokenColor(): Int = runCatching {
        context.getColor(android.R.color.system_accent1_200)
    }.getOrDefault(AuroraLockscreenKeys.DEFAULT_EDGE_LIGHT_CUSTOM_COLOR)

    companion object {
        private const val TAG = "AuroraLockscreen"
        private const val LONG_PRESS_TIMEOUT_MS = 650L
    }
}
