// SPDX-License-Identifier: Apache-2.0
package com.android.systemui.aurora.lockscreen

import android.app.Notification
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.PixelFormat
import android.hardware.camera2.CameraManager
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
import com.android.systemui.statusbar.StatusBarState
import com.android.systemui.statusbar.policy.KeyguardStateController
import java.util.concurrent.Executor
import javax.inject.Inject
import kotlin.math.hypot

/**
 * Decoupled CoreStartable orchestrating AuroraAOSP lockscreen extensions with minimal native
 * Keyguard footprint (designed for clean porting across AOSP 17 / VoltageOS 17 bases):
 *
 * 1. [AuroraLockscreenWidgetsHost] — 4-slot liquid-glass widget bar below the lockscreen clock
 *    with automatic AOD low-power downgrade & OLED burn-in shift.
 * 2. [AuroraLockscreenSignatureView] — custom lockscreen signature (4 styles, 3 positions,
 *    optional AOD low-power display with burn-in shift).
 * 3. [AuroraEdgeLightOverlay] — new-notification / AOD edge breathing light following `.prism`
 *    tokens or notification accent color, cleanly cancelled on unlock/screen-off.
 * 4. [AuroraLockscreenShortcutBar] — bottom-left / bottom-right corner shortcut extensions.
 * 5. Long-press empty lockscreen region to launch [AuroraLockscreenKeys.ACTION_LOCKSCREEN_STUDIO]
 *    (with hit-test exclusion for widgets/shortcuts and `pilferPointers()` on trigger).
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
    private var signatureView: AuroraLockscreenSignatureView? = null
    private var lastSignaturePosition: String = AuroraLockscreenKeys.DEFAULT_SIGNATURE_POSITION
    private var shortcutBar: AuroraLockscreenShortcutBar? = null
    private var edgeLightOverlay: AuroraEdgeLightOverlay? = null

    private var inputMonitor: InputMonitorCompat? = null
    private var inputReceiver: InputChannelCompat.InputEventReceiver? = null
    private var longPressDownX = 0f
    private var longPressDownY = 0f
    private var longPressPending = false
    private val hitTestLoc = IntArray(2)
    private var burnInTick = 0
    private var keyguardReceiverRegistered = false

    private val longPressRunnable = Runnable {
        if (!longPressPending) return@Runnable
        longPressPending = false
        if (isKeyguardInteractiveVisible() && config.longPressEdit) {
            inputMonitor?.pilferPointers()
            widgetsHost?.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            launchLockscreenStudio()
        }
    }

    private val torchCallback = object : CameraManager.TorchCallback() {
        override fun onTorchModeChanged(cameraId: String, enabled: Boolean) {
            mainHandler.post {
                widgetsHost?.updateTorchState(enabled)
                shortcutBar?.updateTorchState(enabled)
            }
        }
    }

    private val keyguardDynamicReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context?, intent: Intent?) {
            val action = intent?.action ?: return
            if (action == Intent.ACTION_TIME_TICK && statusBarStateController.isDozing) {
                burnInTick = (burnInTick + 1) % BURN_IN_OFFSETS_DP.size
                val density = context.resources.displayMetrics.density
                val (dxDp, dyDp) = BURN_IN_OFFSETS_DP[burnInTick]
                widgetsHost?.applyAodBurnInOffset(dxDp * density, dyDp * density)
                signatureView?.applyAodBurnInOffset(dxDp * density, dyDp * density)
            }
            widgetsHost?.refreshDynamicValues()
            shortcutBar?.refreshToggleVisuals()
        }
    }

    private val keyguardCallback = object : KeyguardStateController.Callback {
        override fun onKeyguardShowingChanged() {
            mainHandler.post { syncOverlayVisibility() }
        }

        override fun onUnlockedChanged() {
            mainHandler.post { syncOverlayVisibility() }
        }

        override fun onKeyguardGoingAwayChanged() {
            mainHandler.post { syncOverlayVisibility() }
        }

        override fun onKeyguardFadingAwayChanged() {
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
        runCatching {
            context.getSystemService(CameraManager::class.java)
                ?.registerTorchCallback(torchCallback, mainHandler)
        }
        reloadConfig()
    }

    fun destroy() {
        cancelLongPress()
        stopLongPressMonitor()
        setKeyguardReceiverRegistered(false)
        settingsObserver.unregister()
        userTracker.removeCallback(userCallback)
        keyguardStateController.removeCallback(keyguardCallback)
        statusBarStateController.removeCallback(statusBarStateListener)
        notificationListener.removeNotificationHandler(notificationHandler)
        runCatching {
            context.getSystemService(CameraManager::class.java)
                ?.unregisterTorchCallback(torchCallback)
        }
        detachAllOverlays()
    }

    private fun reloadConfig() {
        config = AuroraLockscreenConfig.read(context, userTracker.userId)
        widgetsHost?.applyConfig(config)
        signatureView?.let { view ->
            view.applyConfig(config)
            if (lastSignaturePosition != config.signaturePosition) {
                lastSignaturePosition = config.signaturePosition
                runCatching {
                    windowManager.updateViewLayout(view, buildSignatureLayoutParams(config.signaturePosition))
                }
            }
        }
        shortcutBar?.applyConfig(config)
        edgeLightOverlay?.applyConfig(config)
        syncOverlayVisibility()
    }

    /**
     * True only when the pure Keyguard lockscreen surface is visible (not occluded by an app,
     * not transitioning away to home, and not covered by expanded Quick Settings / `SHADE_LOCKED`).
     */
    private fun isOnPureKeyguardSurface(): Boolean =
        keyguardStateController.isShowing &&
            !keyguardStateController.isOccluded &&
            !keyguardStateController.isKeyguardGoingAway &&
            !keyguardStateController.isKeyguardFadingAway &&
            statusBarStateController.state == StatusBarState.KEYGUARD

    private fun isKeyguardInteractiveVisible(): Boolean =
        isOnPureKeyguardSurface() && !statusBarStateController.isDozing

    private fun syncOverlayVisibility() {
        val onKeyguard = isOnPureKeyguardSurface()
        val dozing = statusBarStateController.isDozing

        if (!onKeyguard) {
            // Cleanly fall back on unlock / shade expansion / occlusion
            cancelLongPress()
            stopLongPressMonitor()
            setKeyguardReceiverRegistered(false)
            if (!keyguardStateController.isShowing) {
                edgeLightOverlay?.cancelAndHide()
            }
            widgetsHost?.visibility = View.GONE
            signatureView?.visibility = View.GONE
            shortcutBar?.visibility = View.GONE
            return
        }

        setKeyguardReceiverRegistered(true)

        // 1. Widgets host (visible on lockscreen and low-power downgraded on AOD)
        if (config.widgetsEnabled) {
            ensureWidgetsHost()
            widgetsHost?.applyConfig(config)
            widgetsHost?.setDozing(dozing)
            widgetsHost?.refreshDynamicValues()
        } else {
            widgetsHost?.visibility = View.GONE
        }

        // 2. Custom lockscreen signature (supports 3 vertical slots & optional AOD display)
        if (config.hasVisibleSignature && (!dozing || config.signatureShowAod)) {
            ensureSignatureView()
            signatureView?.applyConfig(config)
            signatureView?.setDozing(dozing)
        } else {
            signatureView?.setDozing(dozing)
            signatureView?.visibility = View.GONE
        }

        // 3. Bottom corner shortcuts (hidden on AOD)
        if (!dozing && (config.shortcutLeft != "none" || config.shortcutRight != "none")) {
            ensureShortcutBar()
            shortcutBar?.applyConfig(config)
            shortcutBar?.setDozing(false)
        } else {
            shortcutBar?.setDozing(true)
            shortcutBar?.visibility = View.GONE
        }

        // 4. Long-press monitor (active only when interactive on pure Keyguard)
        if (!dozing && config.longPressEdit) {
            startLongPressMonitor()
        } else {
            cancelLongPress()
            stopLongPressMonitor()
        }
    }

    private fun setKeyguardReceiverRegistered(shouldRegister: Boolean) {
        if (shouldRegister == keyguardReceiverRegistered) return
        if (shouldRegister) {
            val filter = IntentFilter().apply {
                addAction(Intent.ACTION_BATTERY_CHANGED)
                addAction(Intent.ACTION_TIME_TICK)
            }
            runCatching {
                context.registerReceiver(keyguardDynamicReceiver, filter, Context.RECEIVER_EXPORTED)
                keyguardReceiverRegistered = true
            }
        } else {
            keyguardReceiverRegistered = false
            runCatching { context.unregisterReceiver(keyguardDynamicReceiver) }
        }
    }

    private fun addSystemOverlayView(view: View, lp: WindowManager.LayoutParams, fallbackType: Int): Boolean {
        val addedPrimary = runCatching {
            windowManager.addView(view, lp)
            true
        }.getOrDefault(false)
        if (addedPrimary) return true
        lp.type = fallbackType
        return runCatching {
            windowManager.addView(view, lp)
            true
        }.onFailure { Log.w(TAG, "Unable to attach overlay ${lp.title}", it) }
            .getOrDefault(false)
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
            WindowManager.LayoutParams.TYPE_STATUS_BAR_SUB_PANEL,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED,
            PixelFormat.TRANSLUCENT,
        ).apply {
            privateFlags = privateFlags or
                WindowManager.LayoutParams.PRIVATE_FLAG_TRUSTED_OVERLAY or
                WindowManager.LayoutParams.PRIVATE_FLAG_SHOW_FOR_ALL_USERS
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            y = topOffset
            title = "AuroraLockscreenWidgets"
        }
        if (addSystemOverlayView(host, lp, WindowManager.LayoutParams.TYPE_KEYGUARD_DIALOG)) {
            widgetsHost = host
        }
    }

    private fun buildSignatureLayoutParams(position: String): WindowManager.LayoutParams {
        val dm = context.resources.displayMetrics
        val (grav, yOffset) = when (position) {
            "above_clock" -> (Gravity.TOP or Gravity.CENTER_HORIZONTAL) to (dm.heightPixels * 0.11f).toInt()
            "bottom_hint" -> (Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL) to (86 * dm.density).toInt()
            else -> (Gravity.TOP or Gravity.CENTER_HORIZONTAL) to (dm.heightPixels * 0.375f).toInt()
        }
        return WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_SECURE_SYSTEM_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED,
            PixelFormat.TRANSLUCENT,
        ).apply {
            privateFlags = privateFlags or
                WindowManager.LayoutParams.PRIVATE_FLAG_TRUSTED_OVERLAY or
                WindowManager.LayoutParams.PRIVATE_FLAG_SHOW_FOR_ALL_USERS
            gravity = grav
            y = yOffset
            title = "AuroraLockscreenSignature"
        }
    }

    private fun ensureSignatureView() {
        if (signatureView != null) return
        val view = AuroraLockscreenSignatureView(context).apply {
            applyConfig(config)
        }
        lastSignaturePosition = config.signaturePosition
        val lp = buildSignatureLayoutParams(config.signaturePosition)
        if (addSystemOverlayView(view, lp, WindowManager.LayoutParams.TYPE_STATUS_BAR_SUB_PANEL)) {
            signatureView = view
        }
    }

    private fun ensureShortcutBar() {
        if (shortcutBar != null) return
        val bar = AuroraLockscreenShortcutBar(context, activityStarter).apply {
            applyConfig(config)
        }
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            (120 * context.resources.displayMetrics.density).toInt(),
            WindowManager.LayoutParams.TYPE_STATUS_BAR_SUB_PANEL,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED,
            PixelFormat.TRANSLUCENT,
        ).apply {
            privateFlags = privateFlags or
                WindowManager.LayoutParams.PRIVATE_FLAG_TRUSTED_OVERLAY or
                WindowManager.LayoutParams.PRIVATE_FLAG_SHOW_FOR_ALL_USERS
            gravity = Gravity.BOTTOM or Gravity.FILL_HORIZONTAL
            title = "AuroraLockscreenShortcuts"
        }
        if (addSystemOverlayView(bar, lp, WindowManager.LayoutParams.TYPE_KEYGUARD_DIALOG)) {
            shortcutBar = bar
        }
    }

    private fun ensureEdgeLightOverlay() {
        if (edgeLightOverlay != null) return
        val overlay = AuroraEdgeLightOverlay(context).apply {
            applyConfig(config)
        }
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_SECURE_SYSTEM_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED,
            PixelFormat.TRANSLUCENT,
        ).apply {
            privateFlags = privateFlags or
                WindowManager.LayoutParams.PRIVATE_FLAG_TRUSTED_OVERLAY or
                WindowManager.LayoutParams.PRIVATE_FLAG_SHOW_FOR_ALL_USERS
            gravity = Gravity.TOP or Gravity.START
            layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            title = "AuroraEdgeLightOverlay"
        }
        if (addSystemOverlayView(overlay, lp, WindowManager.LayoutParams.TYPE_STATUS_BAR_SUB_PANEL)) {
            edgeLightOverlay = overlay
        }
    }

    private fun detachAllOverlays() {
        widgetsHost?.let { runCatching { windowManager.removeViewImmediate(it) } }
        signatureView?.let { runCatching { windowManager.removeViewImmediate(it) } }
        shortcutBar?.let { runCatching { windowManager.removeViewImmediate(it) } }
        edgeLightOverlay?.let {
            it.cancelAndHide()
            runCatching { windowManager.removeViewImmediate(it) }
        }
        widgetsHost = null
        signatureView = null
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

    private fun isPointInsideView(view: View?, rawX: Float, rawY: Float): Boolean {
        if (view == null || view.visibility != View.VISIBLE || !view.isAttachedToWindow) return false
        view.getLocationOnScreen(hitTestLoc)
        val l = hitTestLoc[0]
        val t = hitTestLoc[1]
        return rawX >= l && rawX <= l + view.width && rawY >= t && rawY <= t + view.height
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
                val rawX = event.rawX
                val rawY = event.rawY
                // Never arm long-press when touch starts on our interactive widgets or shortcuts
                if (isPointInsideView(widgetsHost, rawX, rawY) ||
                    isPointInsideView(shortcutBar, rawX, rawY)
                ) {
                    cancelLongPress()
                    return
                }
                val yFrac = rawY / dm.heightPixels.coerceAtLeast(1).toFloat()
                // Only arm long-press in the central empty lockscreen band (avoid status bar & bottom shortcuts)
                if (yFrac in 0.16f..0.76f) {
                    longPressDownX = rawX
                    longPressDownY = rawY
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

    private fun resolvePrismTokenColor(): Int =
        AuroraLockscreenKeys.readPrismPrimaryColor(context)
            ?: runCatching { context.getColor(android.R.color.system_accent1_200) }
                .getOrDefault(AuroraLockscreenKeys.DEFAULT_EDGE_LIGHT_CUSTOM_COLOR)

    companion object {
        private const val TAG = "AuroraLockscreen"
        private const val LONG_PRESS_TIMEOUT_MS = 650L
        private val BURN_IN_OFFSETS_DP = listOf(
            0f to 0f,
            3f to 2f,
            -3f to 4f,
            4f to -2f,
            -4f to -3f,
            2f to 5f,
            -2f to -4f,
        )
    }
}
