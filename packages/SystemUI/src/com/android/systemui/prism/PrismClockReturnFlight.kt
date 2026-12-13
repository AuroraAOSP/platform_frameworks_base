// SPDX-License-Identifier: Apache-2.0
package com.android.systemui.prism

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.graphics.Rect
import android.os.SystemClock
import android.util.Log
import android.view.View
import android.view.animation.DecelerateInterpolator

/**
 * Reverse ("fly back") clock animation for screen-off / lock entry.
 *
 * Works for BOTH:
 * - View-based clocks (`ClockStyle`, AOSP clock) via [start].
 * - Compose-based default `CosFluidClockFace` via [consumeSnapshotRect].
 *
 * Snapshots are kept fresh by Launcher3 while the Home clock widget is visible on screen, and
 * explicitly cleared when an app covers Home, so sitting on Home for >3s never expires the
 * return-flight animation.
 */
object PrismClockReturnFlight {
    private const val TAG = "PrismClockReturnFlight"
    const val ACTION_CLOCK_SNAPSHOT = "org.prismengine.action.CLOCK_SNAPSHOT"
    const val EXTRA_LEFT = "left"
    const val EXTRA_TOP = "top"
    const val EXTRA_RIGHT = "right"
    const val EXTRA_BOTTOM = "bottom"

    private const val DURATION_MS = 340L
    /** Generous validity window; cleared explicitly when Home is occluded by an app. */
    private const val SNAPSHOT_MAX_AGE_MS = 600_000L
    private const val MIN_SIZE_PX = 8

    private val snapshot = Rect()
    @Volatile private var snapshotTimeMs = 0L
    private var animator: ValueAnimator? = null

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
     * unavailable. Used by Compose `CosFluidClockFace` to animate digits from Home back to
     * Lockscreen/AOD on screen-off.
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
     * Starts the fly-back on [view]. Safe to call on doze entry or fresh attach during screen-off.
     */
    fun start(view: View) {
        if (animator?.isRunning == true) return
        if (!view.isAttachedToWindow || view.width < MIN_SIZE_PX || view.height < MIN_SIZE_PX) return
        val startRect = consumeSnapshotRect() ?: return

        val loc = IntArray(2)
        view.getLocationOnScreen(loc)
        val baseTranslationX = view.translationX
        val baseTranslationY = view.translationY
        val baseScaleX = view.scaleX
        val baseScaleY = view.scaleY
        val toWidth = (view.width * baseScaleX).toInt()
        val toHeight = (view.height * baseScaleY).toInt()
        if (toWidth < MIN_SIZE_PX || toHeight < MIN_SIZE_PX) return

        val sx = (startRect.width().toFloat() / toWidth).coerceIn(0.2f, 3f)
        val sy = (startRect.height().toFloat() / toHeight).coerceIn(0.2f, 3f)
        // Compensate for view.pivotX/pivotY so scaling around the pivot does not shift the visual
        // top-left away from startRect.left/top at f = 1f or any intermediate frame.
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
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    view.translationX = baseTranslationX
                    view.translationY = baseTranslationY
                    view.scaleX = baseScaleX
                    view.scaleY = baseScaleY
                    animator = null
                }

                override fun onAnimationCancel(animation: Animator) {
                    view.translationX = baseTranslationX
                    view.translationY = baseTranslationY
                    view.scaleX = baseScaleX
                    view.scaleY = baseScaleY
                    animator = null
                }
            })
            start()
        }
        Log.i(TAG, "fly back from $startRect to ${loc[0]},${loc[1]} ${toWidth}x${toHeight}")
    }

    fun cancel() {
        animator?.cancel()
        animator = null
    }
}
