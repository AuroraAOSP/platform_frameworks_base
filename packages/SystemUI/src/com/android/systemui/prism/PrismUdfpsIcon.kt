// SPDX-License-Identifier: Apache-2.0
package com.android.systemui.prism

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.os.SystemClock
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import com.android.systemui.biometrics.UdfpsController
import java.io.File
import java.util.WeakHashMap
import kotlin.math.min

/**
 * Bitmap affordance for UDFPS, staged by `system/udfps.json`.
 *
 * A pack can either replace the static icon (`icon`) or supply a frame sequence
 * (`animationFrames` + `frameDurationMs`). Frames are decoded once at load time, scaled down to
 * roughly the requested `sizeDp` so a 48-frame pack does not cost tens of megabytes, and played
 * back while the owner reports the finger as down. Nothing is loaded unless a snapshot is staged,
 * so the stock affordance stays untouched when no pack declares UDFPS assets.
 */
class PrismUdfpsIcon(
    private val frames: List<Bitmap>,
    frameDurationMs: Int,
    val sizePx: Int,
) {
    private val frameDurationMs = frameDurationMs.coerceAtLeast(16)
    private val paint = Paint().apply {
        isAntiAlias = true
        isFilterBitmap = true
    }

    private var playing = false
    private var startMs = 0L

    /** Bounds the affordance should occupy, set by the owner on every layout pass. */
    var bounds: Rect = Rect()

    var alpha: Int = 255

    /** True when the pack supplied more than one frame, i.e. playback is meaningful. */
    val isAnimated: Boolean
        get() = frames.size > 1

    /** Starts frame playback. Repeated calls rewind only when playback was already running. */
    fun start() {
        if (!isAnimated) return
        if (!playing) {
            playing = true
            startMs = SystemClock.uptimeMillis()
        }
    }

    /** Stops playback and settles on the first frame, which reads as idle. */
    fun stop() {
        playing = false
    }

    fun draw(canvas: Canvas) {
        if (frames.isEmpty() || bounds.isEmpty) return
        val frame =
            if (playing && isAnimated) {
                val elapsed = SystemClock.uptimeMillis() - startMs
                frames[((elapsed / frameDurationMs) % frames.size).toInt()]
            } else {
                frames[0]
            }
        paint.alpha = alpha
        canvas.drawBitmap(frame, null, bounds, paint)
    }
}

/**
 * Draws a staged [PrismUdfpsIcon] on top of the stock device-entry affordance.
 *
 * The container ([ViewGroup]) keeps owning position, alpha and the long-press handling; this layer
 * only paints the themed bitmap and plays its frame sequence while the finger is down.
 */
class PrismUdfpsIconView(context: Context, private val icon: PrismUdfpsIcon) : View(context) {

    private val drawBounds = Rect()
    private var playing = false

    init {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        isClickable = false
        isFocusable = false
    }

    /** Frame playback follows the finger-down state reported by [UdfpsController]. */
    fun setPlaying(isPlaying: Boolean) {
        if (playing == isPlaying) return
        playing = isPlaying
        if (isPlaying) icon.start() else icon.stop()
        invalidate()
    }

    override fun onSizeChanged(width: Int, height: Int, oldWidth: Int, oldHeight: Int) {
        super.onSizeChanged(width, height, oldWidth, oldHeight)
        val available = min(width, height)
        val size = if (icon.sizePx > 0) min(icon.sizePx, available) else available
        val centerX = width / 2
        val centerY = height / 2
        drawBounds.set(
            centerX - size / 2,
            centerY - size / 2,
            centerX + size / 2,
            centerY + size / 2,
        )
        icon.bounds = drawBounds
    }

    override fun setAlpha(alpha: Float) {
        super.setAlpha(alpha)
        icon.alpha = (alpha.coerceIn(0f, 1f) * 255).toInt()
    }

    override fun onDraw(canvas: Canvas) {
        icon.draw(canvas)
        if (playing && icon.isAnimated) {
            // Frame sequences have no timeline of their own; keep redrawing while the finger is
            // down, and stop as soon as playback ends so nothing wakes the render thread.
            postOnAnimation { invalidate() }
        }
    }
}

/**
 * Attaches the staged Prism affordance to a device-entry icon container.
 *
 * Both keyguard hosts (the legacy blueprint's `device_entry_icon_view` and the A17 Scene's Compose
 * lock icon) call this, so the pack-driven icon behaves the same in either layout; the touch
 * handling stays with the container, which keeps long-press and a11y untouched.
 */
object PrismUdfpsOverlay {
    private const val TAG = "PrismUdfps"

    private const val TAG_OVERLAY = "prism_udfps_overlay"

    private val callbacks = WeakHashMap<ViewGroup, UdfpsController.Callback>()

    /** Adds the themed layer if [udfpsSupported] and a pack stages an icon; idempotent. */
    fun attach(
        context: Context,
        host: ViewGroup,
        controller: UdfpsController,
        udfpsSupported: Boolean,
    ): View? {
        if (!udfpsSupported) {
            detach(host, controller)
            return null
        }
        val existing = host.findViewWithTag<View>(TAG_OVERLAY)
        if (existing != null) return existing
        val icon = PrismUdfpsProvider.load(context) ?: return null
        val view = PrismUdfpsIconView(context, icon)
        view.tag = TAG_OVERLAY
        host.addView(
            view,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            ),
        )
        val callback =
            object : UdfpsController.Callback {
                override fun onFingerDown() {
                    view.setPlaying(true)
                }

                override fun onFingerUp() {
                    view.setPlaying(false)
                }
            }
        controller.addCallback(callback)
        callbacks[host] = callback
        Log.d(TAG, "overlay attached sizePx=${icon.sizePx} animated=${icon.isAnimated}")
        return view
    }

    /** Removes the layer and its finger callback; safe to call when nothing was attached. */
    fun detach(host: ViewGroup, controller: UdfpsController) {
        callbacks.remove(host)?.let { runCatching { controller.removeCallback(it) } }
        host.findViewWithTag<View>(TAG_OVERLAY)?.let { view ->
            (view.parent as? ViewGroup)?.removeView(view)
        }
    }
}

object PrismUdfpsProvider {
    private const val TAG = "PrismUdfps"

    /** Hard cap on frames kept in memory, mirroring the bridge-side limit. */
    private const val MAX_FRAMES = 48

    fun load(context: Context): PrismUdfpsIcon? {
        val active = PrismSystemTheme.isActive()
        if (!active) {
            Log.d(TAG, "load: snapshot not active")
            return null
        }
        val config = PrismSystemTheme.udfps()
        if (config == null) {
            Log.d(TAG, "load: no udfps config")
            return null
        }
        Log.d(TAG, "load: frames=${config.frames.size} icon=${config.icon != null}")
        val sizePx =
            (config.sizeDp * context.resources.displayMetrics.density).toInt().coerceAtLeast(1)

        val animated =
            if (config.frames.size > 1) {
                config.frames.take(MAX_FRAMES).mapNotNull { decode(it, sizePx) }
            } else {
                emptyList()
            }
        if (animated.size > 1) {
            Log.d(TAG, "load: decoded ${animated.size} frames sizePx=$sizePx")
            return PrismUdfpsIcon(animated, config.frameDurationMs, sizePx)
        }
        // Fall back to a single frame: the explicit icon first, then the first animation frame.
        val file = config.icon ?: config.frames.firstOrNull() ?: return null
        val bitmap = decode(file, sizePx) ?: return null
        return PrismUdfpsIcon(listOf(bitmap), config.frameDurationMs, sizePx)
    }

    private fun decode(file: File, sizePx: Int): Bitmap? =
        runCatching {
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeFile(file.absolutePath, bounds)
                var sample = 1
                while (bounds.outWidth / sample > sizePx * 2 && sample < 8) {
                    sample *= 2
                }
                val options = BitmapFactory.Options().apply {
                    inSampleSize = sample
                    inPreferredConfig = Bitmap.Config.ARGB_8888
                }
                BitmapFactory.decodeFile(file.absolutePath, options)
            }
            .onFailure { Log.w(TAG, "Unable to decode UDFPS asset", it) }
            .getOrNull()
}
