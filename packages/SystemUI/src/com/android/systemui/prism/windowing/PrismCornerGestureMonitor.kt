/*
 * Copyright (C) 2026 AuroraAOSP / Prism Engine
 * Licensed under the Apache License, Version 2.0
 */
package com.android.systemui.prism.windowing

import android.content.Context
import android.graphics.PixelFormat
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import kotlin.math.hypot

class PrismCornerGestureMonitor(
    private val context: Context,
    private val windowManager: WindowManager,
    private val onTrigger: (isRightCorner: Boolean) -> Unit
) {
    private var leftView: View? = null
    private var rightView: View? = null
    private var leftEnabled = true
    private var rightEnabled = true
    private var triggerSizeDp = 36
    private var sensitivity = 1.0f

    fun configure(leftTopEnabled: Boolean, rightTopEnabled: Boolean, sizeDp: Int, swipeSensitivity: Float) {
        leftEnabled = leftTopEnabled
        rightEnabled = rightTopEnabled
        triggerSizeDp = sizeDp.coerceIn(20, 72)
        sensitivity = swipeSensitivity.coerceIn(0.4f, 2.5f)
        detach()
        attach()
    }

    fun attach() {
        val density = context.resources.displayMetrics.density
        val sizePx = (triggerSizeDp * density).toInt()
        if (leftEnabled && leftView == null) {
            leftView = createCornerView(isRight = false, sizePx = sizePx)
            windowManager.addView(leftView, createLayoutParams(Gravity.TOP or Gravity.LEFT, sizePx))
        }
        if (rightEnabled && rightView == null) {
            rightView = createCornerView(isRight = true, sizePx = sizePx)
            windowManager.addView(rightView, createLayoutParams(Gravity.TOP or Gravity.RIGHT, sizePx))
        }
    }

    fun detach() {
        leftView?.let { runCatching { windowManager.removeViewImmediate(it) } }
        rightView?.let { runCatching { windowManager.removeViewImmediate(it) } }
        leftView = null
        rightView = null
    }

    private fun createLayoutParams(gravity: Int, sizePx: Int): WindowManager.LayoutParams {
        return WindowManager.LayoutParams(
            sizePx, sizePx,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            this.gravity = gravity
            title = "PrismWindowingCornerTrigger"
        }
    }

    private fun createCornerView(isRight: Boolean, sizePx: Int): View {
        val density = context.resources.displayMetrics.density
        val thresholdPx = (48f * density) / sensitivity
        return View(context).apply {
            var downX = 0f
            var downY = 0f
            var fired = false
            setOnTouchListener { _, event ->
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        downX = event.rawX; downY = event.rawY; fired = false; true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        if (!fired) {
                            val dx = event.rawX - downX
                            val dy = event.rawY - downY
                            val inwardOk = if (isRight) dx < -thresholdPx * 0.45f else dx > thresholdPx * 0.45f
                            val downwardOk = dy > thresholdPx * 0.45f
                            if (inwardOk && downwardOk && hypot(dx, dy) >= thresholdPx) {
                                fired = true
                                onTrigger(isRight)
                            }
                        }
                        true
                    }
                    else -> false
                }
            }
        }
    }
}
