/*
 * Copyright (C) 2026 AuroraAOSP / Prism Engine
 * Licensed under the Apache License, Version 2.0
 */
package com.android.systemui.prism.windowing

import android.animation.ValueAnimator
import android.app.ActivityOptions
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Outline
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.View
import android.view.ViewOutlineProvider
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import com.android.wm.shell.taskview.TaskView
import com.android.wm.shell.taskview.TaskViewFactory
import com.aurora.prism.windowing.PrismTaskSlotInfo
import java.util.Optional
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executor

class PrismTaskSlotManager(
    private val context: Context,
    private val mainExecutor: Executor,
    private val taskViewFactory: Optional<TaskViewFactory>,
    private val container: FrameLayout,
    private val onSlotChanged: (PrismTaskSlotInfo) -> Unit,
    private val onSlotRemoved: (String) -> Unit
) {
    private data class SlotRecord(
        val slotId: String,
        var role: Int,
        var taskId: Int = -1,
        var packageName: String = "",
        var className: String = "",
        var label: String = "",
        var boundsPx: Rect,
        var zOrder: Int = 0,
        var visible: Boolean = true,
        var cornerRadiusPx: Float = 0f,
        var alpha: Float = 1f,
        var isFocused: Boolean = false,
        var taskView: TaskView? = null,
        var pendingIntentLaunch: Intent? = null,
        var isInitialized: Boolean = false
    ) {
        fun toInfo(): PrismTaskSlotInfo = PrismTaskSlotInfo(
            slotId, role, taskId, packageName, className, label,
            Rect(boundsPx), zOrder, visible, cornerRadiusPx, alpha, isFocused
        )
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val slots = ConcurrentHashMap<String, SlotRecord>()

    fun createSlot(role: Int, boundsPx: Rect, cornerRadiusPx: Float): String? {
        if (slots.size >= PrismWindowingConfig.MAX_TASK_SLOTS) return null
        val factory = taskViewFactory.orElse(null) ?: return null
        val slotId = "slot_${UUID.randomUUID().toString().substring(0, 8)}"
        val record = SlotRecord(
            slotId = slotId,
            role = role,
            boundsPx = Rect(boundsPx),
            zOrder = if (role == PrismTaskSlotInfo.ROLE_MAIN) 10 else 20,
            cornerRadiusPx = cornerRadiusPx.coerceAtLeast(0f)
        )
        slots[slotId] = record

        factory.create(context, mainExecutor) { taskView ->
            if (!slots.containsKey(slotId)) {
                taskView.release()
                return@create
            }
            record.taskView = taskView
            applyOutline(taskView, record.cornerRadiusPx)
            taskView.setListener(mainExecutor, object : TaskView.Listener {
                override fun onInitialized() {
                    record.isInitialized = true
                    record.pendingIntentLaunch?.let { pending ->
                        record.pendingIntentLaunch = null
                        launchIntentInternal(record, pending)
                    }
                    onSlotChanged(record.toInfo())
                }
                override fun onTaskCreated(taskId: Int, name: ComponentName?) {
                    record.taskId = taskId
                    if (name != null) {
                        record.packageName = name.packageName
                        record.className = name.className
                    }
                    onSlotChanged(record.toInfo())
                }
                override fun onTaskRemovalStarted(taskId: Int) {
                    if (record.taskId == taskId) {
                        record.taskId = -1
                        onSlotChanged(record.toInfo())
                    }
                }
                override fun onReleased() {
                    slots.remove(slotId)
                    onSlotRemoved(slotId)
                }
            })

            val lp = FrameLayout.LayoutParams(
                record.boundsPx.width().coerceAtLeast(1),
                record.boundsPx.height().coerceAtLeast(1)
            ).apply {
                leftMargin = record.boundsPx.left
                topMargin = record.boundsPx.top
            }
            taskView.alpha = record.alpha
            taskView.z = record.zOrder.toFloat()
            taskView.visibility = if (record.visible) View.VISIBLE else View.INVISIBLE
            container.addView(taskView, lp)
            invokeLocationChangedCompat(taskView, record.boundsPx)
        }
        return slotId
    }

    fun launchAppInSlot(slotId: String, packageName: String, className: String): Boolean {
        val intent = if (className.isNotEmpty()) {
            Intent(Intent.ACTION_MAIN).apply {
                component = ComponentName(packageName, className)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_MULTIPLE_TASK)
            }
        } else {
            context.packageManager.getLaunchIntentForPackage(packageName)?.apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_MULTIPLE_TASK)
            }
        } ?: return false
        return launchIntentInSlot(slotId, intent)
    }

    fun launchIntentInSlot(slotId: String, intent: Intent): Boolean {
        val record = slots[slotId] ?: return false
        record.packageName = intent.component?.packageName ?: intent.`package`.orEmpty()
        record.className = intent.component?.className.orEmpty()
        record.label = resolveLabel(record.packageName)
        mainHandler.post {
            if (record.isInitialized && record.taskView != null) {
                launchIntentInternal(record, intent)
            } else {
                record.pendingIntentLaunch = Intent(intent)
            }
        }
        return true
    }

    private fun launchIntentInternal(record: SlotRecord, intent: Intent) {
        val tv = record.taskView ?: return
        runCatching {
            val pi = PendingIntent.getActivity(
                context, record.slotId.hashCode(), intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
            )
            tv.startActivity(pi, null, ActivityOptions.makeBasic(), Rect(record.boundsPx))
        }.onFailure { Log.e(TAG, "Failed to launch intent in slot ${record.slotId}", it) }
    }

    fun updateSlotLayout(
        slotId: String, boundsPx: Rect, zOrder: Int, cornerRadiusPx: Float, alpha: Float, visible: Boolean
    ): Boolean {
        val record = slots[slotId] ?: return false
        record.boundsPx = Rect(boundsPx)
        record.zOrder = zOrder
        record.cornerRadiusPx = cornerRadiusPx.coerceAtLeast(0f)
        record.alpha = alpha.coerceIn(0f, 1f)
        record.visible = visible
        mainHandler.post { applyLayoutImmediate(record) }
        onSlotChanged(record.toInfo())
        return true
    }

    fun swapSlots(slotIdA: String, slotIdB: String, durationMs: Int): Boolean {
        val a = slots[slotIdA] ?: return false
        val b = slots[slotIdB] ?: return false
        val startA = Rect(a.boundsPx)
        val startB = Rect(b.boundsPx)
        val roleA = b.role
        val roleB = a.role
        a.role = roleA; b.role = roleB
        a.boundsPx = Rect(startB); b.boundsPx = Rect(startA)
        val safeDuration = durationMs.coerceIn(80, 500).toLong()
        mainHandler.post {
            val tvA = a.taskView; val tvB = b.taskView
            tvA?.let { invokeSetIsMovingWindowsCompat(it, true) }
            tvB?.let { invokeSetIsMovingWindowsCompat(it, true) }
            ValueAnimator.ofFloat(0f, 1f).apply {
                duration = safeDuration
                interpolator = DecelerateInterpolator(1.6f)
                addUpdateListener { anim ->
                    val f = anim.animatedValue as Float
                    tvA?.let { applyBoundsOnly(it, lerpRect(startA, startB, f)) }
                    tvB?.let { applyBoundsOnly(it, lerpRect(startB, startA, f)) }
                }
                addListener(object : android.animation.AnimatorListenerAdapter() {
                    override fun onAnimationEnd(animation: android.animation.Animator) {
                        tvA?.let { invokeSetIsMovingWindowsCompat(it, false) }
                        tvB?.let { invokeSetIsMovingWindowsCompat(it, false) }
                        tvA?.let { invokeLocationChangedCompat(it, a.boundsPx) }
                        tvB?.let { invokeLocationChangedCompat(it, b.boundsPx) }
                        onSlotChanged(a.toInfo()); onSlotChanged(b.toInfo())
                    }
                })
                start()
            }
        }
        return true
    }

    fun focusSlot(slotId: String): Boolean {
        val target = slots[slotId] ?: return false
        slots.values.forEach { it.isFocused = (it.slotId == slotId) }
        mainHandler.post { target.taskView?.requestFocus() }
        onSlotChanged(target.toInfo())
        return true
    }

    fun promoteSlotToFullscreen(slotId: String): Boolean {
        val record = slots[slotId] ?: return false
        mainHandler.post {
            record.taskView?.let { invokeMoveToFullscreenCompat(it) }
        }
        return true
    }

    fun closeSlot(slotId: String): Boolean {
        val record = slots.remove(slotId) ?: return false
        mainHandler.post {
            record.taskView?.let { tv ->
                runCatching { tv.removeTask() }
                runCatching { tv.release() }
                runCatching { container.removeView(tv) }
            }
        }
        onSlotRemoved(slotId)
        return true
    }

    fun getSlot(slotId: String): PrismTaskSlotInfo? = slots[slotId]?.toInfo()
    fun getActiveSlots(): List<PrismTaskSlotInfo> = slots.values.map { it.toInfo() }
    fun tearDownAll() { slots.keys.toList().forEach { closeSlot(it) } }

    private fun applyLayoutImmediate(record: SlotRecord) {
        val tv = record.taskView ?: return
        applyBoundsOnly(tv, record.boundsPx)
        applyOutline(tv, record.cornerRadiusPx)
        tv.z = record.zOrder.toFloat()
        tv.alpha = record.alpha
        tv.visibility = if (record.visible) View.VISIBLE else View.INVISIBLE
        invokeLocationChangedCompat(tv, record.boundsPx)
    }

    private fun invokeLocationChangedCompat(tv: TaskView, bounds: Rect) {
        val invokedWithRect = runCatching {
            val m = tv.javaClass.getMethod("onLocationChanged", Rect::class.java)
            m.invoke(tv, Rect(bounds))
            true
        }.getOrDefault(false)
        if (!invokedWithRect) {
            runCatching { tv.onLocationChanged() }
        }
    }

    private fun invokeSetIsMovingWindowsCompat(tv: TaskView, moving: Boolean) {
        runCatching {
            val m = tv.javaClass.getMethod("setIsMovingWindows", Boolean::class.javaPrimitiveType)
            m.invoke(tv, moving)
        }
    }

    private fun invokeMoveToFullscreenCompat(tv: TaskView) {
        runCatching {
            val m = tv.javaClass.getMethod("moveToFullscreen")
            m.invoke(tv)
        }
    }

    private fun applyBoundsOnly(tv: TaskView, bounds: Rect) {
        val lp = (tv.layoutParams as? FrameLayout.LayoutParams)
            ?: FrameLayout.LayoutParams(bounds.width().coerceAtLeast(1), bounds.height().coerceAtLeast(1))
        lp.width = bounds.width().coerceAtLeast(1)
        lp.height = bounds.height().coerceAtLeast(1)
        lp.leftMargin = bounds.left
        lp.topMargin = bounds.top
        tv.layoutParams = lp
    }

    private fun applyOutline(view: View, radiusPx: Float) {
        view.clipToOutline = radiusPx > 0f
        view.outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(v: View, outline: Outline) {
                outline.setRoundRect(0, 0, v.width, v.height, radiusPx)
            }
        }
    }

    private fun lerpRect(a: Rect, b: Rect, f: Float): Rect = Rect(
        (a.left + (b.left - a.left) * f).toInt(),
        (a.top + (b.top - a.top) * f).toInt(),
        (a.right + (b.right - a.right) * f).toInt(),
        (a.bottom + (b.bottom - a.bottom) * f).toInt()
    )

    private fun resolveLabel(pkg: String): String =
        if (pkg.isEmpty()) "" else runCatching {
            context.packageManager.getApplicationLabel(context.packageManager.getApplicationInfo(pkg, 0)).toString()
        }.getOrDefault(pkg)

    companion object { private const val TAG = "PrismTaskSlotManager" }
}
