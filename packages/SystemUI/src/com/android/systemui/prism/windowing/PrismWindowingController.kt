/*
 * Copyright (C) 2026 AuroraAOSP / Prism Engine
 * Licensed under the Apache License, Version 2.0
 */
package com.android.systemui.prism.windowing

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.graphics.Color
import android.graphics.PixelFormat
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import android.view.Gravity
import android.view.SurfaceView
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import com.android.systemui.CoreStartable
import com.android.systemui.dagger.SysUISingleton
import com.android.systemui.dagger.qualifiers.Main
import com.android.wm.shell.taskview.TaskViewFactory
import com.aurora.prism.windowing.IPrismWindowingGuestService
import com.aurora.prism.windowing.IPrismWindowingHostCallback
import com.aurora.prism.windowing.PrismMediaState
import com.aurora.prism.windowing.PrismNavState
import com.aurora.prism.windowing.PrismTaskSlotInfo
import java.util.Optional
import java.util.concurrent.Executor
import javax.inject.Inject

@SysUISingleton
class PrismWindowingController @Inject constructor(
    private val context: Context,
    @Main private val mainExecutor: Executor,
    private val windowManager: WindowManager,
    private val taskViewFactory: Optional<TaskViewFactory>
) : CoreStartable {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val crashTimestamps = ArrayDeque<Long>()

    private var workspaceRoot: FrameLayout? = null
    private var guestChromeSurface: SurfaceView? = null
    private var slotManager: PrismTaskSlotManager? = null
    private var hostBridge: PrismWindowingHostBridge? = null
    private var cornerMonitor: PrismCornerGestureMonitor? = null
    private var guestService: IPrismWindowingGuestService? = null
    private var isBound = false
    private var chromeAttached = false
    private var circuitBroken = false

    private val hostCallback = object : IPrismWindowingHostCallback.Stub() {
        override fun onSlotTaskChanged(slotInfo: PrismTaskSlotInfo) = Unit
        override fun onSlotRemoved(slotId: String) = Unit
        override fun onMediaStateChanged(mediaState: PrismMediaState) = Unit
        override fun onNavigationStateChanged(navState: PrismNavState) = Unit
        override fun onCornerTriggerFired(isRightCorner: Boolean) = Unit
        override fun onWorkspaceVisibilityChanged(visible: Boolean) = Unit
    }

    private val deathRecipient = IBinder.DeathRecipient {
        mainHandler.post { handleGuestCrash("Binder died unexpectedly") }
    }

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, service: IBinder) {
            val guest = IPrismWindowingGuestService.Stub.asInterface(service)
            guestService = guest
            chromeAttached = false
            runCatching { service.linkToDeath(deathRecipient, 0) }
            attachGuestChrome(guest)
        }
        override fun onServiceDisconnected(name: ComponentName) {
            handleGuestCrash("Guest service disconnected")
        }
    }

    override fun start() {
        if (!PrismWindowingConfig.isEnabled(context)) return
        setupWorkspaceOverlay()
        cornerMonitor = PrismCornerGestureMonitor(context, windowManager) { isRight ->
            enterWorkspace(fromRightCorner = isRight)
        }.also { it.attach() }
        bindGuestIfConfigured()
    }

    private fun setupWorkspaceOverlay() {
        val root = FrameLayout(context).apply {
            setBackgroundColor(Color.parseColor("#CC141416"))
            visibility = View.GONE
        }
        val chromeSurface = SurfaceView(context).apply { setZOrderMediaOverlay(false) }
        val slotLayer = FrameLayout(context)
        root.addView(chromeSurface, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        root.addView(slotLayer, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))

        val manager = PrismTaskSlotManager(
            context, mainExecutor, taskViewFactory, slotLayer,
            onSlotChanged = { runCatching { hostCallback.onSlotTaskChanged(it) } },
            onSlotRemoved = { runCatching { hostCallback.onSlotRemoved(it) } }
        )
        val bridge = PrismWindowingHostBridge(
            context, manager,
            onCornerConfigChanged = { l, r, s, sens -> mainHandler.post { cornerMonitor?.configure(l, r, s, sens) } },
            onBackgroundChanged = { hex, wall, blur -> mainHandler.post { applyWorkspaceBackground(hex, wall, blur) } },
            onExitWorkspace = { mainHandler.post { exitWorkspace() } }
        )
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_SHOW_WALLPAPER,
            PixelFormat.TRANSLUCENT
        ).apply { gravity = Gravity.TOP or Gravity.START; title = "PrismWindowingWorkspace" }
        windowManager.addView(root, lp)

        workspaceRoot = root; guestChromeSurface = chromeSurface
        slotManager = manager; hostBridge = bridge
    }

    private fun bindGuestIfConfigured() {
        if (circuitBroken || PrismWindowingConfig.isSafeModeActive()) return
        val component = PrismWindowingConfig.resolveGuestComponent(context) ?: return
        val intent = Intent(PrismWindowingConfig.ACTION_GUEST_SERVICE).setComponent(component)
        isBound = runCatching { context.bindService(intent, serviceConnection, Context.BIND_AUTO_CREATE) }.getOrDefault(false)
    }

    private fun attachGuestChrome(guest: IPrismWindowingGuestService) {
        if (chromeAttached) return
        val surface = guestChromeSurface ?: return
        val bridge = hostBridge ?: return
        val token = surface.hostToken ?: return
        val dm = context.resources.displayMetrics
        runCatching {
            val pkg = guest.attachWorkspaceChrome(token, context.displayId, dm.widthPixels, dm.heightPixels, bridge, hostCallback)
            if (pkg != null) {
                surface.setChildSurfacePackage(pkg)
                chromeAttached = true
            }
        }.onFailure { handleGuestCrash("attachWorkspaceChrome failed") }
    }

    fun enterWorkspace(fromRightCorner: Boolean) {
        if (circuitBroken || PrismWindowingConfig.isSafeModeActive()) return
        if (guestService == null) bindGuestIfConfigured()
        workspaceRoot?.visibility = View.VISIBLE
        if (!chromeAttached) {
            guestChromeSurface?.post {
                guestService?.let { attachGuestChrome(it) }
            }
        }
        runCatching { guestService?.onWorkspaceEntered(fromRightCorner) }
    }

    fun exitWorkspace() {
        workspaceRoot?.visibility = View.GONE
        runCatching { guestService?.onWorkspaceExited() }
    }

    private fun applyWorkspaceBackground(colorHex: String, syncWallpaper: Boolean, blurDp: Float) {
        val root = workspaceRoot ?: return
        runCatching { root.setBackgroundColor(Color.parseColor(colorHex)) }
        val lp = root.layoutParams as? WindowManager.LayoutParams ?: return
        lp.flags = if (syncWallpaper) lp.flags or WindowManager.LayoutParams.FLAG_SHOW_WALLPAPER
        else lp.flags and WindowManager.LayoutParams.FLAG_SHOW_WALLPAPER.inv()
        val blurPx = (blurDp * context.resources.displayMetrics.density).toInt()
        lp.blurBehindRadius = blurPx
        lp.flags = if (blurPx > 0) lp.flags or WindowManager.LayoutParams.FLAG_BLUR_BEHIND
        else lp.flags and WindowManager.LayoutParams.FLAG_BLUR_BEHIND.inv()
        runCatching { windowManager.updateViewLayout(root, lp) }
    }

    private fun handleGuestCrash(reason: String) {
        Log.e(TAG, "Windowing Guest fault: $reason")
        guestService = null
        chromeAttached = false
        slotManager?.tearDownAll()
        exitWorkspace()
        val now = System.currentTimeMillis()
        crashTimestamps.addLast(now)
        while (crashTimestamps.isNotEmpty() && now - crashTimestamps.first() > PrismWindowingConfig.CRASH_WINDOW_MS) {
            crashTimestamps.removeFirst()
        }
        if (crashTimestamps.size >= PrismWindowingConfig.MAX_CRASHES_BEFORE_FALLBACK) {
            circuitBroken = true
            if (isBound) { runCatching { context.unbindService(serviceConnection) }; isBound = false }
            hostBridge?.release()
            cornerMonitor?.detach()
        }
    }

    companion object { private const val TAG = "PrismWindowingController" }
}
