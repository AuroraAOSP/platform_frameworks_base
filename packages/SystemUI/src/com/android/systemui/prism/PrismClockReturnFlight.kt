// SPDX-License-Identifier: Apache-2.0
package com.android.systemui.prism

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.Typeface
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.view.animation.PathInterpolator
import java.lang.ref.WeakReference

/**
 * Bidirectional clock flight controller for:
 * 1. Screen-off / lock entry:
 *    - When Home clock is visible -> flies back from Home clock rect to Lockscreen clock.
 *    - When user is NOT on the clock page (other workspace page / inside an app) -> expands out
 *      from the top-left StatusBar clock rect to Lockscreen clock.
 * 2. Unlocking directly into an app (when Launcher3 is not underneath):
 *    - Launches a transient non-touchable SystemUI overlay that shrinks and docks the lockscreen
 *      clock into the top-left StatusBar clock position.
 */
object PrismClockReturnFlight {
    private const val TAG = "PrismClockReturnFlight"
    const val ACTION_CLOCK_SNAPSHOT = "org.prismengine.action.CLOCK_SNAPSHOT"
    const val EXTRA_LEFT = "left"
    const val EXTRA_TOP = "top"
    const val EXTRA_RIGHT = "right"
    const val EXTRA_BOTTOM = "bottom"

    private const val DURATION_MS = 340L
    private const val UNLOCK_FLIGHT_MS = 320L
    /** Generous validity window; cleared explicitly when Home is occluded by an app or page switch. */
    private const val SNAPSHOT_MAX_AGE_MS = 600_000L
    private const val MIN_SIZE_PX = 8

    data class ReturnOrigin(val rect: Rect, val fromStatusBar: Boolean)

    private val snapshot = Rect()
    @Volatile private var snapshotTimeMs = 0L
    private var animator: ValueAnimator? = null

    @Volatile private var statusBarClockRef: WeakReference<View>? = null
    private val cachedStatusBarClockRect = Rect()
    private val mainHandler = Handler(Looper.getMainLooper())
    private var activeUnlockOverlay: View? = null
    private var activeUnlockWm: WindowManager? = null
    private var activeUnlockAnimator: ValueAnimator? = null

    /** Registers the live top-left StatusBar clock view so both lock and unlock flights know its exact rect. */
    fun registerStatusBarClock(view: View) {
        statusBarClockRef = WeakReference(view)
        updateStatusBarClockCache(view)
        view.addOnLayoutChangeListener { v, _, _, _, _, _, _, _, _ ->
            updateStatusBarClockCache(v)
        }
    }

    private fun updateStatusBarClockCache(view: View) {
        if (!view.isAttachedToWindow || view.width < MIN_SIZE_PX || view.height < MIN_SIZE_PX) return
        val loc = IntArray(2)
        view.getLocationOnScreen(loc)
        if (loc[0] >= 0 && loc[1] >= 0) {
            synchronized(cachedStatusBarClockRect) {
                cachedStatusBarClockRect.set(loc[0], loc[1], loc[0] + view.width, loc[1] + view.height)
            }
        }
    }

    /** Returns the live on-screen rect of the top-left StatusBar clock (or a deterministic fallback). */
    fun getStatusBarClockRect(context: Context): Rect {
        statusBarClockRef?.get()?.let { view ->
            if (view.isAttachedToWindow && view.width >= MIN_SIZE_PX && view.height >= MIN_SIZE_PX) {
                updateStatusBarClockCache(view)
            }
        }
        synchronized(cachedStatusBarClockRect) {
            if (cachedStatusBarClockRect.width() >= MIN_SIZE_PX &&
                cachedStatusBarClockRect.height() >= MIN_SIZE_PX
            ) {
                return Rect(cachedStatusBarClockRect)
            }
        }
        val density = context.resources.displayMetrics.density
        val sbHeightId = context.resources.getIdentifier("status_bar_height", "dimen", "android")
        val sbHeight = if (sbHeightId != 0) {
            context.resources.getDimensionPixelSize(sbHeightId)
        } else {
            (28f * density).toInt()
        }
        val w = (48f * density).toInt()
        val h = (18f * density).toInt()
        val isRtl = context.resources.configuration.layoutDirection == View.LAYOUT_DIRECTION_RTL
        val screenW = context.resources.displayMetrics.widthPixels
        val marginX = (20f * density).toInt()
        val left = if (isRtl) (screenW - marginX - w).coerceAtLeast(0) else marginX
        val top = ((sbHeight - h) / 2).coerceAtLeast(2)
        return Rect(left, top, left + w, top + h)
    }

    /** Records the on-screen rectangle of the Home clock, or clears it when empty. */
    fun recordSnapshot(left: Int, top: Int, right: Int, bottom: Int) {
        if (right - left < MIN_SIZE_PX || bottom - top < MIN_SIZE_PX) {
            clear()
            return
        }
        synchronized(snapshot) {
            snapshot.set(left, top, right, bottom)
            snapshotTimeMs = SystemClock.elapsedRealtime()
        }
    }

    fun clear() {
        snapshotTimeMs = 0L
    }

    /**
     * Atomically consumes and returns the last Home clock screen rectangle if fresh, or null if
     * unavailable.
     */
    fun consumeSnapshotRect(): Rect? {
        val ts = snapshotTimeMs
        if (ts == 0L || SystemClock.elapsedRealtime() - ts > SNAPSHOT_MAX_AGE_MS) return null
        synchronized(snapshot) {
            if (snapshotTimeMs == 0L || snapshot.width() < MIN_SIZE_PX || snapshot.height() < MIN_SIZE_PX) {
                return null
            }
            snapshotTimeMs = 0L
            return Rect(snapshot)
        }
    }

    /**
     * Consumes the origin rect for a lockscreen entry flight:
     * - Returns the Home clock rect (`fromStatusBar = false`) when a fresh Home snapshot or
     *   [fallbackHomeRect] is available.
     * - Otherwise returns the top-left StatusBar clock rect (`fromStatusBar = true`).
     */
    fun consumeReturnOrigin(context: Context, fallbackHomeRect: Rect? = null): ReturnOrigin {
        val snap = consumeSnapshotRect()
            ?: fallbackHomeRect?.takeIf { it.width() >= MIN_SIZE_PX && it.height() >= MIN_SIZE_PX }
                ?.let { Rect(it) }
        return if (snap != null) {
            ReturnOrigin(snap, fromStatusBar = false)
        } else {
            ReturnOrigin(getStatusBarClockRect(context), fromStatusBar = true)
        }
    }

    /**
     * Starts the fly-back on [view] (custom `ClockStyle` faces).
     * Flies from Home clock when on the clock page, or from the top-left StatusBar clock otherwise.
     */
    fun start(view: View) {
        if (animator?.isRunning == true) return
        if (!view.isAttachedToWindow || view.width < MIN_SIZE_PX || view.height < MIN_SIZE_PX) return
        val origin = consumeReturnOrigin(view.context)
        val startRect = origin.rect

        val loc = IntArray(2)
        view.getLocationOnScreen(loc)
        val baseTranslationX = view.translationX
        val baseTranslationY = view.translationY
        val baseScaleX = view.scaleX
        val baseScaleY = view.scaleY
        val baseAlpha = view.alpha
        val toWidth = (view.width * baseScaleX).toInt()
        val toHeight = (view.height * baseScaleY).toInt()
        if (toWidth < MIN_SIZE_PX || toHeight < MIN_SIZE_PX) return

        val sx = (startRect.width().toFloat() / toWidth).coerceIn(0.08f, 3f)
        val sy = (startRect.height().toFloat() / toHeight).coerceIn(0.08f, 3f)
        val dx = (startRect.left - loc[0]).toFloat() + (sx - 1f) * baseScaleX * view.pivotX
        val dy = (startRect.top - loc[1]).toFloat() + (sy - 1f) * baseScaleY * view.pivotY
        if (dx == 0f && dy == 0f && sx == 1f && sy == 1f) return

        animator?.cancel()
        animator = ValueAnimator.ofFloat(1f, 0f).apply {
            duration = DURATION_MS
            interpolator = DecelerateInterpolator(1.6f)
            addUpdateListener { anim ->
                val f = anim.animatedValue as Float
                view.translationX = baseTranslationX + dx * f
                view.translationY = baseTranslationY + dy * f
                view.scaleX = baseScaleX * (1f + (sx - 1f) * f)
                view.scaleY = baseScaleY * (1f + (sy - 1f) * f)
                if (origin.fromStatusBar) {
                    val alphaRamp = ((1f - f) / 0.22f).coerceIn(0f, 1f)
                    view.alpha = baseAlpha * alphaRamp
                }
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    view.translationX = baseTranslationX
                    view.translationY = baseTranslationY
                    view.scaleX = baseScaleX
                    view.scaleY = baseScaleY
                    view.alpha = baseAlpha
                    animator = null
                }

                override fun onAnimationCancel(animation: Animator) {
                    view.translationX = baseTranslationX
                    view.translationY = baseTranslationY
                    view.scaleX = baseScaleX
                    view.scaleY = baseScaleY
                    view.alpha = baseAlpha
                    animator = null
                }
            })
            start()
        }
        Log.i(TAG, "fly back (fromStatusBar=${origin.fromStatusBar}) from $startRect to ${loc[0]},${loc[1]} ${toWidth}x${toHeight}")
    }

    /**
     * Animates the lockscreen clock shrinking and docking into the top-left StatusBar clock when
     * unlocking directly into an app (where Launcher3's `CosClockUnlock` is not active).
     */
    fun startUnlockToStatusBarFlight(
        context: Context,
        fromRect: Rect,
        timeText: String,
        tint: Int = Color.WHITE,
    ) {
        if (fromRect.width() < MIN_SIZE_PX || fromRect.height() < MIN_SIZE_PX || timeText.isBlank()) {
            return
        }
        mainHandler.post {
            cleanupUnlockOverlay()
            val wm = context.getSystemService(WindowManager::class.java) ?: return@post
            val toRect = getStatusBarClockRect(context)
            val overlay = StatusBarUnlockFlightView(context, Rect(fromRect), toRect, timeText, tint)
            val lp = WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.TYPE_STATUS_BAR_SUB_PANEL,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT,
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                title = "PrismClockUnlockFlight"
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            }
            val added = runCatching {
                wm.addView(overlay, lp)
                true
            }.getOrDefault(false)
            if (!added) return@post

            activeUnlockOverlay = overlay
            activeUnlockWm = wm
            activeUnlockAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = UNLOCK_FLIGHT_MS
                interpolator = PathInterpolator(0.2f, 0f, 0f, 1f)
                addUpdateListener { anim ->
                    overlay.progress = anim.animatedValue as Float
                }
                addListener(object : AnimatorListenerAdapter() {
                    override fun onAnimationEnd(animation: Animator) = cleanupUnlockOverlay()
                    override fun onAnimationCancel(animation: Animator) = cleanupUnlockOverlay()
                })
                start()
            }
        }
    }

    private fun cleanupUnlockOverlay() {
        activeUnlockAnimator?.let { anim ->
            activeUnlockAnimator = null
            if (anim.isRunning) anim.cancel()
        }
        val view = activeUnlockOverlay
        val wm = activeUnlockWm
        activeUnlockOverlay = null
        activeUnlockWm = null
        if (view != null && wm != null) {
            runCatching { wm.removeViewImmediate(view) }
        }
    }

    private class StatusBarUnlockFlightView(
        context: Context,
        private val from: Rect,
        private val to: Rect,
        private val timeText: String,
        tint: Int,
    ) : View(context) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = tint
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            textAlign = Paint.Align.LEFT
        }
        private val textBounds = Rect()

        var progress: Float = 0f
            set(value) {
                field = value.coerceIn(0f, 1f)
                invalidate()
            }

        override fun onDraw(canvas: Canvas) {
            val p = progress
            val curLeft = from.left + (to.left - from.left) * p
            val curTop = from.top + (to.top - from.top) * p
            val curH = (from.height() + (to.height() - from.height()) * p).coerceAtLeast(10f)
            // Crossfade out cleanly in the last 35% as the real StatusBar clock takes over.
            val alpha = if (p > 0.65f) ((1f - p) / 0.35f).coerceIn(0f, 1f) else 1f
            if (alpha <= 0.01f) return
            paint.textSize = curH * 1.15f
            paint.alpha = (255f * alpha).toInt().coerceIn(0, 255)
            paint.getTextBounds(timeText, 0, timeText.length, textBounds)
            val baseline = curTop + curH / 2f - (textBounds.top + textBounds.bottom) / 2f
            canvas.drawText(timeText, curLeft, baseline, paint)
        }
    }

    fun cancel() {
        animator?.cancel()
        animator = null
        cleanupUnlockOverlay()
    }
}
