// SPDX-License-Identifier: Apache-2.0
package com.android.systemui.prism

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.content.Intent
import android.graphics.BlurMaskFilter
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.RenderEffect
import android.graphics.Shader
import android.graphics.Typeface
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.format.DateFormat
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.view.animation.PathInterpolator
import android.widget.TextView
import com.android.systemui.keyguard.ui.composable.clock.CosFluidClockFace
import com.android.systemui.shared.clocks.FluidDigits
import java.lang.ref.WeakReference
import kotlin.math.PI
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Bidirectional clock flight controller with Blur-Bridge + per-character alignment:
 * 1. Screen-off / lock entry:
 *    - When Home clock is visible -> flies back from Home clock rect to Lockscreen clock.
 *    - When user is NOT on the clock page (other workspace page / inside an app) -> expands out
 *      from the real top-left StatusBar `R.id.clock` rect with Blur-Bridge morph into Lockscreen
 *      clock while hiding the real status bar clock to avoid ghosting.
 * 2. Unlocking directly into an app (when Launcher3 is not underneath):
 *    - Launches a transient non-touchable SystemUI overlay that shrinks and morphs the lockscreen
 *      clock via Blur-Bridge + per-character center alignment into the real `R.id.clock` rect.
 * 3. StatusBar `R.id.clock` snapshot sync & anti-ghosting protocol with Launcher3.
 */
object PrismClockReturnFlight {
    private const val TAG = "PrismClockReturnFlight"
    private const val LAUNCHER_PACKAGE = "com.android.launcher3"

    const val ACTION_CLOCK_SNAPSHOT = "org.prismengine.action.CLOCK_SNAPSHOT"
    const val ACTION_STATUS_BAR_CLOCK_SNAPSHOT = "org.prismengine.action.STATUS_BAR_CLOCK_SNAPSHOT"
    const val ACTION_SET_STATUSBAR_CLOCK_HIDDEN = "org.prismengine.action.SET_STATUSBAR_CLOCK_HIDDEN"

    const val EXTRA_LEFT = "left"
    const val EXTRA_TOP = "top"
    const val EXTRA_RIGHT = "right"
    const val EXTRA_BOTTOM = "bottom"
    const val EXTRA_TEXT_SIZE_PX = "text_size_px"
    const val EXTRA_TEXT_COLOR = "text_color"
    const val EXTRA_TEXT = "text"
    const val EXTRA_HIDDEN = "hidden"
    const val EXTRA_FADE_IN_MS = "fade_in_ms"

    /** Sentinel `fontHeight` telling Launcher3 that unlock handoff originates from StatusBar clock. */
    const val FONT_HEIGHT_FROM_STATUS_BAR = -2

    private const val DURATION_MS = 340L
    private const val UNLOCK_FLIGHT_MS = 320L
    /** Generous validity window; cleared explicitly when Home is occluded by an app or page switch. */
    private const val SNAPSHOT_MAX_AGE_MS = 600_000L
    private const val STATUS_BAR_HIDE_TIMEOUT_MS = 900L
    private const val STATUS_BAR_BROADCAST_THROTTLE_MS = 250L
    private const val MIN_SIZE_PX = 8
    private const val STATUS_BAR_TARGET_STRETCH = 60f
    private const val BLUR_PEAK_DP = 2.5f

    data class ReturnOrigin(val rect: Rect, val fromStatusBar: Boolean)

    data class StatusBarClockInfo(
        val rect: Rect,
        val textSizePx: Float,
        val typeface: Typeface,
        val textColor: Int,
        val text: String,
    )

    private val snapshot = Rect()
    @Volatile private var snapshotTimeMs = 0L
    private var animator: ValueAnimator? = null

    @Volatile private var appContext: Context? = null
    @Volatile private var statusBarClockRef: WeakReference<View>? = null
    private var statusBarLayoutListener: View.OnLayoutChangeListener? = null
    private val cachedStatusBarClockRect = Rect()
    @Volatile private var cachedStatusBarTextSizePx: Float = 0f
    @Volatile private var cachedStatusBarTypeface: Typeface? = null
    @Volatile private var cachedStatusBarColor: Int = Color.WHITE
    @Volatile private var cachedStatusBarText: String = ""
    @Volatile private var lastBroadcastMs: Long = 0L
    private val lastBroadcastRect = Rect()
    @Volatile private var lastBroadcastTextSizePx: Float = 0f

    private val mainHandler = Handler(Looper.getMainLooper())
    private var statusBarHidden = false
    private var statusBarAlphaAnimator: ValueAnimator? = null
    private val statusBarRestoreRunnable = Runnable {
        applyStatusBarClockVisibilityLocked(hidden = false, fadeInMs = 0L)
    }

    private var activeUnlockOverlay: View? = null
    private var activeUnlockWm: WindowManager? = null
    private var activeUnlockAnimator: ValueAnimator? = null

    private var activeReturnOverlay: View? = null
    private var activeReturnWm: WindowManager? = null

    fun init(context: Context) {
        appContext = context.applicationContext ?: context
        broadcastStatusBarClockSnapshot(force = true)
    }

    /** Registers the live top-left StatusBar clock view so lock/unlock flights know its exact metrics. */
    fun registerStatusBarClock(view: View) {
        appContext = view.context.applicationContext ?: view.context
        val prev = statusBarClockRef?.get()
        if (prev != null && prev !== view) {
            statusBarLayoutListener?.let { prev.removeOnLayoutChangeListener(it) }
            if (statusBarHidden) {
                prev.alpha = 1f
            }
        }
        statusBarClockRef = WeakReference(view)
        if (prev !== view) {
            val listener = View.OnLayoutChangeListener { v, _, _, _, _, _, _, _, _ ->
                updateStatusBarClockCache(v, allowBroadcast = true)
            }
            statusBarLayoutListener = listener
            view.addOnLayoutChangeListener(listener)
        }
        updateStatusBarClockCache(view, allowBroadcast = true)
    }

    private fun updateStatusBarClockCache(view: View, allowBroadcast: Boolean) {
        if (!view.isAttachedToWindow || view.width < MIN_SIZE_PX || view.height < MIN_SIZE_PX) return
        val loc = IntArray(2)
        view.getLocationOnScreen(loc)
        var changed = false
        if (loc[0] >= 0 && loc[1] >= 0) {
            val tv = view as? TextView
            val ts = tv?.textSize?.takeIf { it > 4f } ?: cachedStatusBarTextSizePx
            val tf = tv?.typeface ?: cachedStatusBarTypeface
            val col = tv?.currentTextColor ?: cachedStatusBarColor
            val txt = tv?.text?.toString()?.trim()?.takeIf { it.isNotEmpty() } ?: cachedStatusBarText
            synchronized(cachedStatusBarClockRect) {
                val newL = loc[0]
                val newT = loc[1]
                val newR = loc[0] + view.width
                val newB = loc[1] + view.height
                if (cachedStatusBarClockRect.left != newL ||
                    cachedStatusBarClockRect.top != newT ||
                    cachedStatusBarClockRect.right != newR ||
                    cachedStatusBarClockRect.bottom != newB ||
                    cachedStatusBarTextSizePx != ts ||
                    cachedStatusBarText != txt
                ) {
                    changed = true
                }
                cachedStatusBarClockRect.set(newL, newT, newR, newB)
                cachedStatusBarTextSizePx = ts
                cachedStatusBarTypeface = tf
                cachedStatusBarColor = col
                cachedStatusBarText = txt
            }
        }
        if (allowBroadcast && changed) {
            broadcastStatusBarClockSnapshot(force = false)
        }
    }

    /** Publishes the real `R.id.clock` screen rect & metrics to Launcher3. */
    fun broadcastStatusBarClockSnapshot(force: Boolean = false) {
        val ctx = appContext ?: statusBarClockRef?.get()?.context ?: return
        val info = getStatusBarClockInfo(ctx)
        if (info.rect.width() < MIN_SIZE_PX || info.rect.height() < MIN_SIZE_PX) return
        val now = SystemClock.uptimeMillis()
        synchronized(lastBroadcastRect) {
            if (!force &&
                now - lastBroadcastMs < STATUS_BAR_BROADCAST_THROTTLE_MS &&
                info.rect == lastBroadcastRect &&
                info.textSizePx == lastBroadcastTextSizePx
            ) {
                return
            }
            lastBroadcastMs = now
            lastBroadcastRect.set(info.rect)
            lastBroadcastTextSizePx = info.textSizePx
        }
        runCatching {
            ctx.sendBroadcast(
                Intent(ACTION_STATUS_BAR_CLOCK_SNAPSHOT)
                    .setPackage(LAUNCHER_PACKAGE)
                    .addFlags(
                        Intent.FLAG_RECEIVER_REGISTERED_ONLY or Intent.FLAG_RECEIVER_FOREGROUND,
                    )
                    .putExtra(EXTRA_LEFT, info.rect.left)
                    .putExtra(EXTRA_TOP, info.rect.top)
                    .putExtra(EXTRA_RIGHT, info.rect.right)
                    .putExtra(EXTRA_BOTTOM, info.rect.bottom)
                    .putExtra(EXTRA_TEXT_SIZE_PX, info.textSizePx)
                    .putExtra(EXTRA_TEXT_COLOR, info.textColor)
                    .putExtra(EXTRA_TEXT, info.text),
            )
        }
    }

    /**
     * Temporarily hides or restores the real top-left StatusBar `R.id.clock` during flight
     * animations to eliminate ghosting. Always guarded by a 900ms failsafe auto-restore timer.
     */
    fun setStatusBarClockFlightHidden(hidden: Boolean, fadeInMs: Long = 0L) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            applyStatusBarClockVisibilityLocked(hidden, fadeInMs)
        } else {
            mainHandler.post { applyStatusBarClockVisibilityLocked(hidden, fadeInMs) }
        }
    }

    private fun applyStatusBarClockVisibilityLocked(hidden: Boolean, fadeInMs: Long) {
        mainHandler.removeCallbacks(statusBarRestoreRunnable)
        statusBarAlphaAnimator?.cancel()
        statusBarAlphaAnimator = null
        statusBarHidden = hidden
        val view = statusBarClockRef?.get() ?: return
        if (hidden) {
            view.alpha = 0f
            mainHandler.postDelayed(statusBarRestoreRunnable, STATUS_BAR_HIDE_TIMEOUT_MS)
        } else if (fadeInMs > 0L && view.alpha < 0.99f) {
            statusBarAlphaAnimator = ValueAnimator.ofFloat(view.alpha, 1f).apply {
                duration = fadeInMs.coerceIn(40L, 300L)
                interpolator = DecelerateInterpolator()
                addUpdateListener { anim ->
                    view.alpha = anim.animatedValue as Float
                }
                addListener(object : AnimatorListenerAdapter() {
                    override fun onAnimationEnd(animation: Animator) {
                        view.alpha = 1f
                        statusBarAlphaAnimator = null
                    }
                    override fun onAnimationCancel(animation: Animator) {
                        statusBarAlphaAnimator = null
                    }
                })
                start()
            }
        } else {
            view.alpha = 1f
        }
    }

    /** Returns live on-screen rect & typography of the top-left StatusBar clock (with safe fallback). */
    fun getStatusBarClockInfo(context: Context? = null): StatusBarClockInfo {
        val ctx = context ?: appContext ?: statusBarClockRef?.get()?.context
        statusBarClockRef?.get()?.let { view ->
            if (view.isAttachedToWindow && view.width >= MIN_SIZE_PX && view.height >= MIN_SIZE_PX) {
                updateStatusBarClockCache(view, allowBroadcast = false)
            }
        }
        val dm = ctx?.resources?.displayMetrics
        val density = dm?.density ?: 3f
        val defaultTextSize = if (dm != null) {
            TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 14f, dm)
        } else {
            14f * density
        }
        val defaultTf = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        val fallbackTime = if (ctx != null) {
            DateFormat.format(
                if (DateFormat.is24HourFormat(ctx)) "HH:mm" else "hh:mm",
                System.currentTimeMillis(),
            ).toString()
        } else {
            "12:00"
        }

        synchronized(cachedStatusBarClockRect) {
            if (cachedStatusBarClockRect.width() >= MIN_SIZE_PX &&
                cachedStatusBarClockRect.height() >= MIN_SIZE_PX
            ) {
                return StatusBarClockInfo(
                    rect = Rect(cachedStatusBarClockRect),
                    textSizePx = cachedStatusBarTextSizePx.takeIf { it > 4f } ?: defaultTextSize,
                    typeface = cachedStatusBarTypeface ?: defaultTf,
                    textColor = cachedStatusBarColor,
                    text = cachedStatusBarText.ifBlank { fallbackTime },
                )
            }
        }

        val sbHeightId = ctx?.resources?.getIdentifier("status_bar_height", "dimen", "android") ?: 0
        val sbHeight = if (ctx != null && sbHeightId != 0) {
            ctx.resources.getDimensionPixelSize(sbHeightId)
        } else {
            (28f * density).toInt()
        }
        val w = (48f * density).toInt()
        val h = (18f * density).toInt()
        val isRtl = ctx?.resources?.configuration?.layoutDirection == View.LAYOUT_DIRECTION_RTL
        val screenW = dm?.widthPixels ?: 1080
        val marginX = (20f * density).toInt()
        val left = if (isRtl) (screenW - marginX - w).coerceAtLeast(0) else marginX
        val top = ((sbHeight - h) / 2).coerceAtLeast(2)
        return StatusBarClockInfo(
            rect = Rect(left, top, left + w, top + h),
            textSizePx = defaultTextSize,
            typeface = defaultTf,
            textColor = Color.WHITE,
            text = fallbackTime,
        )
    }

    /** Returns the live on-screen rect of the top-left StatusBar clock (or a deterministic fallback). */
    fun getStatusBarClockRect(context: Context? = null): Rect = getStatusBarClockInfo(context).rect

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
     * Shared Blur-Bridge + Per-Character Center Alignment renderer between a large `FluidDigits`
     * clock (`pToStatusBar = 0f`) and the StatusBar system font (`pToStatusBar = 1f`).
     */
    fun drawFluidToStatusBarBridge(
        canvas: Canvas,
        time: String,
        largeRect: RectF,
        largeStretch: Float,
        sbRect: RectF,
        sbInfo: StatusBarClockInfo,
        fluidTint: Int,
        pToStatusBar: Float,
        overallAlpha: Float,
        density: Float,
        fluidPaint: Paint,
        sbPaint: Paint,
        usePaintBlurMask: Boolean,
        renderGlass: ((left: Float, top: Float, textSize: Float, stretch: Float, alpha: Float) -> Boolean)? = null,
        hideGlass: (() -> Unit)? = null,
        onBlurSigma: ((Float) -> Unit)? = null,
    ) {
        if (time.isEmpty() || overallAlpha <= 0.01f) {
            hideGlass?.invoke()
            onBlurSigma?.invoke(0f)
            return
        }
        val p = pToStatusBar.coerceIn(0f, 1f)

        val stretchRaw = (p / 0.35f).coerceIn(0f, 1f)
        val stretchEaseOut = 1f - (1f - stretchRaw) * (1f - stretchRaw)
        val curStretch = largeStretch + (STATUS_BAR_TARGET_STRETCH - largeStretch) * stretchEaseOut

        val curLeft = largeRect.left + (sbRect.left - largeRect.left) * p
        val curTop = largeRect.top + (sbRect.top - largeRect.top) * p
        val curW = (largeRect.width() + (sbRect.width() - largeRect.width()) * p).coerceAtLeast(8f)
        val curH = (largeRect.height() + (sbRect.height() - largeRect.height()) * p).coerceAtLeast(8f)

        val unitFluidW = FluidDigits.width(time, 1f).coerceAtLeast(0.1f)
        val fluidTextSize = (curW / unitFluidW).coerceAtLeast(4f)
        val fluidH = fluidTextSize * FluidDigits.heightEm(curStretch)
        val fluidTop = curTop + (curH - fluidH) / 2f

        val glassWeight = (1f - p / 0.30f).coerceIn(0f, 1f)
        val glassRendered = if (renderGlass != null && glassWeight > 0.02f) {
            renderGlass(curLeft, fluidTop, fluidTextSize, curStretch, (overallAlpha * glassWeight).coerceIn(0f, 1f))
        } else {
            hideGlass?.invoke()
            false
        }
        val solidRamp = if (glassRendered) (1f - glassWeight) else 1f

        val mixT = ((p - 0.25f) / 0.30f).coerceIn(0f, 1f)
        val blurSigmaPx = if (mixT > 0.001f && mixT < 0.999f) {
            sin(mixT * PI).toFloat() * (BLUR_PEAK_DP * density)
        } else {
            0f
        }
        onBlurSigma?.invoke(blurSigmaPx)

        val fromAlpha = ((1f - mixT) * solidRamp * overallAlpha).coerceIn(0f, 1f)
        val toAlpha = (mixT * overallAlpha).coerceIn(0f, 1f)
        if (fromAlpha <= 0.01f && toAlpha <= 0.01f) return

        val n = time.length
        val fluidCharW = FloatArray(n)
        val cxFrom = FloatArray(n)
        val gapW = (FluidDigits.width("00", fluidTextSize) - 2f * FluidDigits.width("0", fluidTextSize))
            .coerceAtLeast(0f)
        var fx = curLeft
        for (i in 0 until n) {
            if (i > 0) fx += gapW
            val cw = FluidDigits.width(time.substring(i, i + 1), fluidTextSize)
            fluidCharW[i] = cw
            cxFrom[i] = fx + cw / 2f
            fx += cw
        }

        val scaleRatio = (curH / sbRect.height().coerceAtLeast(1f)).coerceAtLeast(0.5f)
        sbPaint.typeface = sbInfo.typeface
        sbPaint.textSize = (sbInfo.textSizePx * scaleRatio).coerceAtLeast(8f)
        sbPaint.textAlign = Paint.Align.CENTER
        val sbCharW = FloatArray(n)
        var sbTotalW = 0f
        for (i in 0 until n) {
            val w = sbPaint.measureText(time, i, i + 1)
            sbCharW[i] = w
            sbTotalW += w
        }
        val sbStartX = curLeft + (curW - sbTotalW) / 2f
        val cxTo = FloatArray(n)
        var sx = sbStartX
        for (i in 0 until n) {
            cxTo[i] = sx + sbCharW[i] / 2f
            sx += sbCharW[i]
        }

        val maskFilter = if (usePaintBlurMask && blurSigmaPx >= 0.5f) {
            BlurMaskFilter(blurSigmaPx, BlurMaskFilter.Blur.NORMAL)
        } else {
            null
        }

        if (fromAlpha > 0.01f) {
            fluidPaint.shader = LinearGradient(
                0f, fluidTop, 0f, fluidTop + fluidH, Color.WHITE, fluidTint, Shader.TileMode.CLAMP,
            )
            fluidPaint.alpha = (255f * fromAlpha).roundToInt().coerceIn(0, 255)
            fluidPaint.maskFilter = maskFilter
            for (i in 0 until n) {
                val cx = cxFrom[i] + (cxTo[i] - cxFrom[i]) * mixT
                FluidDigits.draw(
                    canvas,
                    time.substring(i, i + 1),
                    cx - fluidCharW[i] / 2f,
                    fluidTop,
                    fluidTextSize,
                    curStretch,
                    fluidPaint,
                )
            }
            fluidPaint.maskFilter = null
        }

        if (toAlpha > 0.01f) {
            sbPaint.color = sbInfo.textColor
            sbPaint.alpha = (255f * toAlpha).roundToInt().coerceIn(0, 255)
            sbPaint.maskFilter = maskFilter
            val bounds = Rect()
            sbPaint.getTextBounds(time, 0, n, bounds)
            val baseline = curTop + curH / 2f - (bounds.top + bounds.bottom) / 2f
            for (i in 0 until n) {
                val cx = cxFrom[i] + (cxTo[i] - cxFrom[i]) * mixT
                canvas.drawText(time, i, i + 1, cx, baseline, sbPaint)
            }
            sbPaint.maskFilter = null
        }
    }

    /**
     * Starts the fly-back on [view] (custom `ClockStyle` faces).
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
        cleanupReturnBridgeOverlay()

        val sbInfo = if (origin.fromStatusBar) getStatusBarClockInfo(view.context) else null
        val targetRect = Rect(loc[0], loc[1], loc[0] + toWidth, loc[1] + toHeight)
        val density = view.resources.displayMetrics.density
        var bridgeOverlay: StatusBarReturnBridgeView? = null
        if (origin.fromStatusBar && sbInfo != null) {
            setStatusBarClockFlightHidden(true)
            PrismGlassSupport.hideClockGlassForHandoff()
            bridgeOverlay = attachReturnBridgeOverlay(view.context, startRect, targetRect, sbInfo)
        }

        var glassReattached = false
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
                    val p = (1f - f).coerceIn(0f, 1f)
                    val mixT = ((p - 0.25f) / 0.30f).coerceIn(0f, 1f)
                    val sigma = if (mixT > 0.001f && mixT < 0.999f) {
                        sin(mixT * PI).toFloat() * (BLUR_PEAK_DP * density)
                    } else {
                        0f
                    }
                    bridgeOverlay?.update(p, 1f - mixT, sigma)
                    view.alpha = baseAlpha * mixT
                    if (sigma >= 0.5f) {
                        view.setRenderEffect(
                            RenderEffect.createBlurEffect(sigma, sigma, Shader.TileMode.DECAL),
                        )
                    } else {
                        view.setRenderEffect(null)
                    }
                    if (!glassReattached && p >= 0.72f) {
                        glassReattached = true
                        PrismGlassSupport.refreshClockGlass()
                    }
                }
            }
            val restore = {
                view.translationX = baseTranslationX
                view.translationY = baseTranslationY
                view.scaleX = baseScaleX
                view.scaleY = baseScaleY
                view.alpha = baseAlpha
                view.setRenderEffect(null)
                cleanupReturnBridgeOverlay()
                if (origin.fromStatusBar) {
                    setStatusBarClockFlightHidden(false)
                    PrismGlassSupport.refreshClockGlass()
                }
                animator = null
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) = restore()
                override fun onAnimationCancel(animation: Animator) = restore()
            })
            start()
        }
        Log.i(TAG, "fly back (fromStatusBar=${origin.fromStatusBar}) from $startRect to $targetRect")
    }

    private fun attachReturnBridgeOverlay(
        context: Context,
        fromRect: Rect,
        toRect: Rect,
        sbInfo: StatusBarClockInfo,
    ): StatusBarReturnBridgeView? {
        val wm = context.getSystemService(WindowManager::class.java) ?: return null
        val overlay = StatusBarReturnBridgeView(context, Rect(fromRect), Rect(toRect), sbInfo)
        val lp = createSubPanelLayoutParams("PrismClockReturnBridge")
        val added = runCatching {
            wm.addView(overlay, lp)
            true
        }.getOrDefault(false)
        if (!added) return null
        activeReturnOverlay = overlay
        activeReturnWm = wm
        return overlay
    }

    private fun cleanupReturnBridgeOverlay() {
        val view = activeReturnOverlay
        val wm = activeReturnWm
        activeReturnOverlay = null
        activeReturnWm = null
        if (view != null && wm != null) {
            view.setRenderEffect(null)
            runCatching { wm.removeViewImmediate(view) }
        }
    }

    /**
     * Animates the lockscreen clock shrinking and morphing via Blur-Bridge into the top-left
     * StatusBar `R.id.clock` when unlocking directly into an app (where Launcher3's
     * `CosClockUnlock` is not active).
     */
    fun startUnlockToStatusBarFlight(
        context: Context,
        fromRect: Rect,
        timeText: String,
        tint: Int = Color.WHITE,
        fromStretch: Float = -1f,
    ) {
        if (fromRect.width() < MIN_SIZE_PX || fromRect.height() < MIN_SIZE_PX || timeText.isBlank()) {
            return
        }
        val resolvedStretch = if (fromStretch > 0f) {
            fromStretch
        } else {
            CosFluidClockFace.consumeLatestStretch().takeIf { it > 0f }
                ?: run {
                    val unitW = FluidDigits.width(timeText, 1f).coerceAtLeast(0.1f)
                    val estSize = fromRect.width() / unitW
                    FluidDigits.stretchFor(fromRect.height().toFloat(), estSize).coerceIn(50f, 1000f)
                }
        }
        mainHandler.post {
            cleanupUnlockOverlay()
            val wm = context.getSystemService(WindowManager::class.java) ?: return@post
            val sbInfo = getStatusBarClockInfo(context)
            val overlay = StatusBarUnlockFlightView(
                context = context,
                from = Rect(fromRect),
                sbInfo = sbInfo,
                timeText = timeText,
                tint = tint,
                fromStretch = resolvedStretch,
            )
            val lp = createSubPanelLayoutParams("PrismClockUnlockFlight")
            val added = runCatching {
                wm.addView(overlay, lp)
                true
            }.getOrDefault(false)
            if (!added) return@post

            activeUnlockOverlay = overlay
            activeUnlockWm = wm
            var hidStatusBarClock = false
            activeUnlockAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = UNLOCK_FLIGHT_MS
                interpolator = PathInterpolator(0.2f, 0f, 0f, 1f)
                addUpdateListener { anim ->
                    val p = anim.animatedValue as Float
                    if (!hidStatusBarClock && p >= 0.45f) {
                        hidStatusBarClock = true
                        setStatusBarClockFlightHidden(true)
                    } else if (hidStatusBarClock && p >= 0.94f) {
                        hidStatusBarClock = false
                        setStatusBarClockFlightHidden(false)
                    }
                    overlay.progress = p
                }
                val finish = {
                    setStatusBarClockFlightHidden(false)
                    cleanupUnlockOverlay()
                }
                addListener(object : AnimatorListenerAdapter() {
                    override fun onAnimationEnd(animation: Animator) = finish()
                    override fun onAnimationCancel(animation: Animator) = finish()
                })
                start()
            }
        }
    }

    private fun createSubPanelLayoutParams(windowTitle: String): WindowManager.LayoutParams =
        WindowManager.LayoutParams(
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
            title = windowTitle
            layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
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
            view.setRenderEffect(null)
            runCatching { wm.removeViewImmediate(view) }
        }
    }

    private class StatusBarReturnBridgeView(
        context: Context,
        private val from: Rect,
        private val to: Rect,
        private val sbInfo: StatusBarClockInfo,
    ) : View(context) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            typeface = sbInfo.typeface
            color = sbInfo.textColor
            textAlign = Paint.Align.CENTER
        }
        private val textBounds = Rect()
        private var p = 0f
        private var overlayAlpha = 1f

        fun update(progress: Float, alpha: Float, blurSigmaPx: Float) {
            p = progress.coerceIn(0f, 1f)
            overlayAlpha = alpha.coerceIn(0f, 1f)
            if (blurSigmaPx >= 0.5f && overlayAlpha > 0.01f) {
                setRenderEffect(RenderEffect.createBlurEffect(blurSigmaPx, blurSigmaPx, Shader.TileMode.DECAL))
            } else {
                setRenderEffect(null)
            }
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            if (overlayAlpha <= 0.01f) return
            val curLeft = from.left + (to.left - from.left) * p
            val curTop = from.top + (to.top - from.top) * p
            val curW = (from.width() + (to.width() - from.width()) * p).coerceAtLeast(8f)
            val curH = (from.height() + (to.height() - from.height()) * p).coerceAtLeast(8f)
            val scaleRatio = (curH / from.height().coerceAtLeast(1)).coerceAtLeast(0.5f)
            paint.textSize = (sbInfo.textSizePx * scaleRatio).coerceAtLeast(8f)
            paint.alpha = (255f * overlayAlpha).roundToInt().coerceIn(0, 255)
            val txt = sbInfo.text
            paint.getTextBounds(txt, 0, txt.length, textBounds)
            val baseline = curTop + curH / 2f - (textBounds.top + textBounds.bottom) / 2f
            canvas.drawText(txt, curLeft + curW / 2f, baseline, paint)
        }
    }

    private class StatusBarUnlockFlightView(
        context: Context,
        from: Rect,
        private val sbInfo: StatusBarClockInfo,
        private val timeText: String,
        private val tint: Int,
        private val fromStretch: Float,
    ) : View(context) {
        private val fromRectF = RectF(from)
        private val toRectF = RectF(sbInfo.rect)
        private val fluidPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val sbPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val density = context.resources.displayMetrics.density
        private var lastBlurSigma = 0f

        var progress: Float = 0f
            set(value) {
                field = value.coerceIn(0f, 1f)
                invalidate()
            }

        override fun onDraw(canvas: Canvas) {
            val p = progress
            val handoffAlpha = if (p > 0.90f) ((1f - p) / 0.10f).coerceIn(0f, 1f) else 1f
            if (handoffAlpha <= 0.01f) {
                if (lastBlurSigma != 0f) {
                    lastBlurSigma = 0f
                    setRenderEffect(null)
                }
                return
            }
            drawFluidToStatusBarBridge(
                canvas = canvas,
                time = timeText,
                largeRect = fromRectF,
                largeStretch = fromStretch,
                sbRect = toRectF,
                sbInfo = sbInfo,
                fluidTint = tint,
                pToStatusBar = p,
                overallAlpha = handoffAlpha,
                density = density,
                fluidPaint = fluidPaint,
                sbPaint = sbPaint,
                usePaintBlurMask = false,
                onBlurSigma = { sigma ->
                    val quant = if (sigma < 0.5f) 0f else (sigma * 2f).roundToInt() / 2f
                    if (quant != lastBlurSigma) {
                        lastBlurSigma = quant
                        setRenderEffect(
                            if (quant >= 0.5f) {
                                RenderEffect.createBlurEffect(quant, quant, Shader.TileMode.DECAL)
                            } else {
                                null
                            },
                        )
                    }
                },
            )
        }
    }

    fun cancel() {
        animator?.cancel()
        animator = null
        cleanupReturnBridgeOverlay()
        cleanupUnlockOverlay()
        setStatusBarClockFlightHidden(false)
    }
}
