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
 * Reverse ("fly back") clock animation for screen-off.
 *
 * When the device goes to sleep the Launcher / status-bar clock is already gone, so the flight has
 * to run on the AOD clock: on doze entry the lock-screen clock starts at the position the clock
 * occupied right before screen-off and slides back to its own lock-screen position.
 *
 * The start rectangle comes from the last `org.prismengine.action.CLOCK_SNAPSHOT` broadcast sent by
 * the Launcher while its home clock glass was on screen. Without a fresh snapshot there is no
 * flight and the clock simply appears, which is the previous behaviour.
 *
 * The flight only moves the host View's translation/scale; it never touches alpha, so the host
 * keeps ownership of its own opacity animations. Because the glass layer mirrors the host every
 * pre-draw, the liquid glass stays glued to the glyphs for the whole flight.
 */
object PrismClockReturnFlight {
    private const val TAG = "PrismClockReturnFlight"
    const val ACTION_CLOCK_SNAPSHOT = "org.prismengine.action.CLOCK_SNAPSHOT"
    const val EXTRA_LEFT = "left"
    const val EXTRA_TOP = "top"
    const val EXTRA_RIGHT = "right"
    const val EXTRA_BOTTOM = "bottom"

    private const val DURATION_MS = 320L
    /** A snapshot older than this is treated as stale (screen already off / clock not on Home). */
    private const val SNAPSHOT_MAX_AGE_MS = 3000L
    private const val MIN_SIZE_PX = 8

    private val snapshot = Rect()
    @Volatile private var snapshotTimeMs = 0L
    private var animator: ValueAnimator? = null

    /** Records the on-screen rectangle of the clock that was visible before screen-off. */
    fun recordSnapshot(left: Int, top: Int, right: Int, bottom: Int) {
        if (right - left < MIN_SIZE_PX || bottom - top < MIN_SIZE_PX) return
        snapshot.set(left, top, right, bottom)
        snapshotTimeMs = SystemClock.elapsedRealtime()
    }

    fun clear() {
        snapshotTimeMs = 0L
    }

    /**
     * Starts the fly-back on [view]. Safe to call on every doze entry: it is a no-op when there is
     * no fresh snapshot, when the view is not laid out, or when a flight is already running.
     */
    fun start(view: View) {
        if (animator?.isRunning == true) return
        if (SystemClock.elapsedRealtime() - snapshotTimeMs > SNAPSHOT_MAX_AGE_MS) return
        if (!view.isAttachedToWindow || view.width < MIN_SIZE_PX || view.height < MIN_SIZE_PX) return

        val loc = IntArray(2)
        view.getLocationOnScreen(loc)
        val baseTranslationX = view.translationX
        val baseTranslationY = view.translationY
        val baseScaleX = view.scaleX
        val baseScaleY = view.scaleY
        val toWidth = (view.width * baseScaleX).toInt()
        val toHeight = (view.height * baseScaleY).toInt()
        if (toWidth < MIN_SIZE_PX || toHeight < MIN_SIZE_PX) return

        val sx = (snapshot.width().toFloat() / toWidth).coerceIn(0.2f, 3f)
        val sy = (snapshot.height().toFloat() / toHeight).coerceIn(0.2f, 3f)
        // Compensate for view.pivotX/pivotY so scaling around the pivot does not shift the visual
        // top-left away from snapshot.left/top at f = 1f or any intermediate frame.
        val dx = (snapshot.left - loc[0]).toFloat() + (sx - 1f) * baseScaleX * view.pivotX
        val dy = (snapshot.top - loc[1]).toFloat() + (sy - 1f) * baseScaleY * view.pivotY
        if (dx == 0f && dy == 0f && sx == 1f && sy == 1f) return

        // Consume snapshot so repeated doze entries within SNAPSHOT_MAX_AGE_MS do not replay it.
        snapshotTimeMs = 0L

        // Only one flight may own the view at a time; a previous one may have been interrupted.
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
                    // Never leave a residual offset behind: burn-in protection and AOD animations
                    // also write translation/scale on this clock.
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
        Log.i(TAG, "fly back from " + snapshot + " to " + loc[0] + "," + loc[1] + " " + toWidth + "x" + toHeight)
    }

    fun cancel() {
        animator?.cancel()
        animator = null
    }
}
