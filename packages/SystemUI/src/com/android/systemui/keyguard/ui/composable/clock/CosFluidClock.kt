/*
 * Copyright (C) 2026 The PenguinOS Project
 * Copyright (C) 2026 AuroraAOSP
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.systemui.keyguard.ui.composable.clock

import android.app.WallpaperManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.database.ContentObserver
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.text.format.DateFormat
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect as ComposeRect
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.graphics.ColorUtils
import com.android.compose.modifiers.onUnplaced
import com.android.systemui.clocks.ClockStyle
import com.android.systemui.dagger.SysUISingleton
import com.android.systemui.dagger.qualifiers.Application
import com.android.systemui.keyguard.data.repository.InWindowLauncherUnlockAnimationRepository
import com.android.systemui.prism.LockscreenClockFace
import com.android.systemui.prism.PrismClockReturnFlight
import com.android.systemui.prism.PrismFluidClockConfig
import com.android.systemui.prism.PrismFluidClockParams
import com.android.systemui.prism.PrismGlassConfig
import com.android.systemui.prism.PrismGlassSupport
import com.android.systemui.shared.clocks.ClockRegistry
import com.android.systemui.shared.clocks.DEFAULT_CLOCK_ID
import com.android.systemui.shared.clocks.FluidDigits
import com.android.systemui.shared.system.smartspace.SmartspaceState
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import javax.inject.Inject
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToInt
import kotlinx.coroutines.delay

data class FluidClockPose(val left: Float, val top: Float, val textSize: Float, val height: Float) {
    fun lerp(to: FluidClockPose, f: Float) =
        FluidClockPose(
            left + (to.left - left) * f,
            top + (to.top - top) * f,
            textSize + (to.textSize - textSize) * f,
            height + (to.height - height) * f,
        )
}

@SysUISingleton
class CosFluidClockFace
@Inject
constructor(
    @Application context: Context,
    private val clockRegistry: ClockRegistry,
    private val launcherState: InWindowLauncherUnlockAnimationRepository,
) : LockscreenClockFace {
    private var motionParams by mutableStateOf(PrismFluidClockConfig.params())
    private var defaultFace by mutableStateOf(true)
    private var customStyle by mutableStateOf(0)
    private var handedOff by mutableStateOf(false)

    private data class ClockRegion(val large: Boolean, val bounds: ComposeRect)
    private val regions = mutableStateMapOf<Any, ClockRegion>()
    private var screenOffset = Offset.Zero
    private var lastDigits: Rect? = null
    private var lastHeight = 0
    private var stateAtHandoff: SmartspaceState? = null
    private var lastPose: FluidClockPose? = null
    private var lastTime = ""
    private var lastAlpha = 0f
    private var lastTint = WHITE
    private var holdAlpha by mutableFloatStateOf(1f)

    init {
        val resolver = context.contentResolver
        val mainHandler = Handler(Looper.getMainLooper())
        val readStyle = {
            customStyle = Settings.Secure.getInt(resolver, ClockStyle.CLOCK_STYLE_KEY, 0)
        }
        readStyle()
        val observer =
            object : ContentObserver(mainHandler) {
                override fun onChange(selfChange: Boolean) = readStyle()
            }
        resolver.registerContentObserver(
            Settings.Secure.getUriFor(ClockStyle.CLOCK_STYLE_KEY),
            false,
            observer,
        )
        PrismFluidClockConfig.registerListener {
            mainHandler.post { motionParams = PrismFluidClockConfig.params() }
        }
        val face = { defaultFace = clockRegistry.currentClockId == DEFAULT_CLOCK_ID }
        face()
        clockRegistry.registerClockChangeListener(
            object : ClockRegistry.ClockChangeListener {
                override fun onCurrentClockChanged() = face()
            }
        )
    }

    override val cosUnlock: Boolean
        get() = motionParams.enabled

    override val isEnabled: Boolean
        get() = motionParams.enabled && motionParams.useFluidDigits && defaultFace && customStyle == 0

    override val fadeEnd: Float
        get() = motionParams.fadeEnd

    @Composable
    override fun Placeholder(large: Boolean, modifier: Modifier) {
        val density = LocalDensity.current
        val owner = remember(large) { Any() }
        DisposableEffect(owner) { onDispose { regions.remove(owner) } }
        val sized =
            if (large) modifier
            else modifier.fillMaxWidth().height(with(density) { smallHeight(this, motionParams).toDp() })
        Box(
            sized.onPlaced { regions[owner] = ClockRegion(large, it.boundsInWindow()) }
                .onUnplaced { regions.remove(owner) }
        )
    }

    @Composable
    override fun Overlay(alpha: () -> Float, unlocking: () -> Float) {
        val context = LocalContext.current
        val density = LocalDensity.current
        val view = LocalView.current
        val params = motionParams

        // Screen-off return-flight state: morphs clock from Home rect or StatusBar back to Lockscreen/AOD.
        var returnFromRect by remember { mutableStateOf<Rect?>(null) }
        var returnProgress by remember { mutableFloatStateOf(0f) }
        var returnFromStatusBar by remember { mutableStateOf(false) }

        DisposableEffect(Unit) {
            handedOff = false
            onDispose {
                handedOff = false
                if (lastAlpha <= 0.05f) {
                    clearLatestSnapshot()
                }
                lastDigits = null
                lastPose = null
                if (returnFromStatusBar) {
                    PrismClockReturnFlight.setStatusBarClockFlightHidden(false)
                }
                returnFromRect = null
                returnFromStatusBar = false
                returnProgress = 0f
                PrismGlassSupport.releaseFluidClockGlyphs()
            }
        }

        // Trigger smooth fly-back whenever the Lockscreen/AOD overlay enters:
        // - If a fresh Home clock snapshot exists, fly from Home clock -> Lockscreen clock.
        // - Otherwise (user was in an app or on workspace page 2+), expand out from the real
        //   top-left StatusBar R.id.clock via Blur-Bridge -> Lockscreen clock.
        LaunchedEffect(Unit) {
            val fallbackHome = launcherState.launcherSmartspaceState.value
                ?.takeIf { it.visibleOnScreen && !it.boundsOnScreen.isEmpty }
                ?.boundsOnScreen
            val origin = PrismClockReturnFlight.consumeReturnOrigin(context, fallbackHome)
            returnFromRect = origin.rect
            returnFromStatusBar = origin.fromStatusBar
            returnProgress = 1f
            if (origin.fromStatusBar) {
                PrismClockReturnFlight.setStatusBarClockFlightHidden(true)
            }
            try {
                animate(
                    initialValue = 1f,
                    targetValue = 0f,
                    animationSpec = tween(durationMillis = RETURN_FLIGHT_MS, easing = FastOutSlowInEasing),
                ) { v, _ ->
                    returnProgress = v
                }
            } finally {
                if (origin.fromStatusBar) {
                    PrismClockReturnFlight.setStatusBarClockFlightHidden(false)
                }
                returnFromRect = null
                returnFromStatusBar = false
                returnProgress = 0f
            }
        }

        var clockTick by remember { mutableIntStateOf(0) }
        DisposableEffect(context) {
            val receiver =
                object : BroadcastReceiver() {
                    override fun onReceive(ctx: Context?, intent: Intent?) {
                        clockTick++
                    }
                }
            val filter =
                IntentFilter().apply {
                    addAction(Intent.ACTION_TIME_TICK)
                    addAction(Intent.ACTION_TIME_CHANGED)
                    addAction(Intent.ACTION_TIMEZONE_CHANGED)
                    addAction(Intent.ACTION_LOCALE_CHANGED)
                }
            runCatching {
                context.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
            }
            onDispose { runCatching { context.unregisterReceiver(receiver) } }
        }
        val now by
            produceState(System.currentTimeMillis(), clockTick) {
                while (true) {
                    value = System.currentTimeMillis()
                    delay((60_000L - value % 60_000L).coerceAtLeast(1000L))
                }
            }
        val tint = remember { wallpaperTint(context) }
        val launcherNow by launcherState.launcherSmartspaceState.collectAsState()
        LaunchedEffect(handedOff) {
            holdAlpha = 1f
            if (handedOff) {
                delay(HANDOFF_TIMEOUT_MS)
                animate(1f, 0f, animationSpec = tween(HANDOFF_FADE_MS, easing = LinearEasing)) { v, _ ->
                    holdAlpha = v
                }
            }
        }
        val is24Hour = DateFormat.is24HourFormat(context)
        val time = remember(now, is24Hour, clockTick) {
            DateFormat.format(if (is24Hour) "HH:mm" else "hh:mm", now).toString()
        }
        val date = remember(now, clockTick) {
            SimpleDateFormat("d MMM EEE", Locale.getDefault()).format(Date(now))
        }
        val digitPaint = remember { Paint(Paint.ANTI_ALIAS_FLAG) }
        val sbPaint = remember { Paint(Paint.ANTI_ALIAS_FLAG) }
        val maskPaint = remember {
            Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
        }
        val datePaint = remember {
            Paint(Paint.ANTI_ALIAS_FLAG).apply {
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                textAlign = Paint.Align.CENTER
            }
        }
        Canvas(Modifier.fillMaxSize()) {
            val selected =
                regions.values.lastOrNull { it.large && !it.bounds.isEmpty }
                    ?: regions.values.lastOrNull { !it.bounds.isEmpty }
                    ?: run {
                        PrismGlassSupport.releaseFluidClockGlyphs()
                        return@Canvas
                    }
            val large = selected.large
            val region = selected.bounds
            val surfaceLoc = IntArray(2).also { view.getLocationInSurface(it) }
            val useGlassGlyphs = params.glassDigits && PrismGlassConfig.lockEnabled()

            if (handedOff) {
                val pose = lastPose ?: return@Canvas
                val hold = holdAlpha
                if (hold <= 0f || launcherNow !== stateAtHandoff) {
                    PrismGlassSupport.releaseFluidClockGlyphs()
                    return@Canvas
                }
                val effAlpha = (lastAlpha * hold).coerceIn(0f, 1f)
                val renderedGlass = if (useGlassGlyphs) {
                    renderGlyphGlass(view, surfaceLoc, lastTime, pose, effAlpha, maskPaint)
                } else {
                    PrismGlassSupport.releaseFluidClockGlyphs()
                    false
                }
                if (!renderedGlass) {
                    val bottom = pose.top + pose.textSize * FluidDigits.heightEm(pose.height)
                    digitPaint.shader =
                        LinearGradient(0f, pose.top, 0f, bottom, WHITE, lastTint, Shader.TileMode.CLAMP)
                    digitPaint.alpha = (255 * effAlpha).roundToInt()
                    drawIntoCanvas {
                        FluidDigits.draw(
                            it.nativeCanvas,
                            lastTime,
                            pose.left,
                            pose.top,
                            pose.textSize,
                            pose.height,
                            digitPaint,
                        )
                    }
                }
                return@Canvas
            }

            val location = IntArray(2).also { view.getLocationOnScreen(it) }
            screenOffset = Offset(location[0].toFloat(), location[1].toFloat())
            val a = alpha().coerceIn(0f, 1f)
            // When hidden (e.g. PrimaryBouncer fades lockscreenAlpha to 0f), immediately drop
            // liquid glass AND clear handoff/unlock snapshots so bouncer unlock hands off from
            // StatusBar (not from a stale hidden lockscreen rect).
            if (a <= 0.01f) {
                lastDigits = null
                lastAlpha = 0f
                clearLatestSnapshot()
                PrismGlassSupport.releaseFluidClockGlyphs()
                return@Canvas
            }
            val p = unlocking().coerceIn(0f, 1f)

            val rest = restPose(region, large, time, density, params)
            val home = landing() ?: run {
                val sbRect = PrismClockReturnFlight.getStatusBarClockRect(context)
                val sbSize = sbRect.width() / FluidDigits.width(time, 1f).coerceAtLeast(0.1f)
                val sbHeight = FluidDigits.stretchFor(sbRect.height().toFloat(), sbSize).coerceIn(1f, 1000f)
                FluidClockPose(
                    sbRect.left - screenOffset.x,
                    sbRect.top - screenOffset.y,
                    sbSize,
                    sbHeight,
                )
            }
            val basePose = rest.lerp(home, params.followHandFactor * p)
            val retRect = returnFromRect
            val retP = returnProgress

            // StatusBar -> Lockscreen return flight with Blur-Bridge + per-character alignment.
            if (returnFromStatusBar && retRect != null && retP > 0.001f && p <= 0.01f) {
                val sbInfo = PrismClockReturnFlight.getStatusBarClockInfo(context)
                val restW = FluidDigits.width(time, basePose.textSize)
                val restH = basePose.textSize * FluidDigits.heightEm(basePose.height)
                val largeRectF = RectF(
                    basePose.left,
                    basePose.top,
                    basePose.left + restW,
                    basePose.top + restH,
                )
                val sbRectLocal = RectF(
                    retRect.left - screenOffset.x,
                    retRect.top - screenOffset.y,
                    retRect.right - screenOffset.x,
                    retRect.bottom - screenOffset.y,
                )
                val curLeft = largeRectF.left + (sbRectLocal.left - largeRectF.left) * retP
                val curTop = largeRectF.top + (sbRectLocal.top - largeRectF.top) * retP
                val curW = (largeRectF.width() + (sbRectLocal.width() - largeRectF.width()) * retP)
                    .coerceAtLeast(8f)
                val curH = (largeRectF.height() + (sbRectLocal.height() - largeRectF.height()) * retP)
                    .coerceAtLeast(8f)

                lastDigits = Rect(
                    (curLeft + screenOffset.x).roundToInt(),
                    (curTop + screenOffset.y).roundToInt(),
                    (curLeft + curW + screenOffset.x).roundToInt(),
                    (curTop + curH + screenOffset.y).roundToInt(),
                )
                lastHeight = basePose.height.roundToInt().coerceIn(1, 1000)
                lastPose = basePose
                lastTime = time
                lastAlpha = a
                lastTint = tint

                val dateSize = with(density) { (if (large) 17.sp else 14.sp).toPx() }
                datePaint.textSize = dateSize
                datePaint.color = WHITE
                val dateRetFade = ((1f - retP) / 0.45f).coerceIn(0f, 1f)
                datePaint.alpha = (230 * a * dateRetFade).roundToInt()

                drawIntoCanvas { canvas ->
                    val native = canvas.nativeCanvas
                    if (datePaint.alpha > 2) {
                        native.drawText(
                            date,
                            basePose.left + restW / 2f,
                            basePose.top - with(density) { 10.dp.toPx() },
                            datePaint,
                        )
                    }
                    PrismClockReturnFlight.drawFluidToStatusBarBridge(
                        canvas = native,
                        time = time,
                        largeRect = largeRectF,
                        largeStretch = basePose.height,
                        sbRect = sbRectLocal,
                        sbInfo = sbInfo,
                        fluidTint = tint,
                        pToStatusBar = retP,
                        overallAlpha = a,
                        density = density.density,
                        fluidPaint = digitPaint,
                        sbPaint = sbPaint,
                        usePaintBlurMask = true,
                        renderGlass = if (useGlassGlyphs) {
                            { gLeft, gTop, gSize, gStretch, gAlpha ->
                                renderGlyphGlass(
                                    view,
                                    surfaceLoc,
                                    time,
                                    FluidClockPose(gLeft, gTop, gSize, gStretch),
                                    gAlpha,
                                    maskPaint,
                                )
                            }
                        } else {
                            null
                        },
                        hideGlass = { PrismGlassSupport.releaseFluidClockGlyphs() },
                    )
                }
                return@Canvas
            }

            val pose = if (retRect != null && retP > 0.001f && p <= 0.01f) {
                val retSize = retRect.width() / FluidDigits.width(time, 1f).coerceAtLeast(0.1f)
                val retHeight = FluidDigits.stretchFor(retRect.height().toFloat(), retSize).coerceIn(1f, 1000f)
                val fromHome = FluidClockPose(
                    retRect.left - screenOffset.x,
                    retRect.top - screenOffset.y,
                    retSize,
                    retHeight,
                )
                basePose.lerp(fromHome, retP)
            } else {
                basePose
            }

            val h = pose.height.roundToInt().coerceIn(1, 1000)
            val width = FluidDigits.width(time, pose.textSize)
            val bottom = pose.top + pose.textSize * FluidDigits.heightEm(pose.height)
            val liveDigits =
                Rect(
                    (pose.left + screenOffset.x).roundToInt(),
                    (pose.top + screenOffset.y).roundToInt(),
                    (pose.left + width + screenOffset.x).roundToInt(),
                    (bottom + screenOffset.y).roundToInt(),
                )
            lastDigits = liveDigits
            lastHeight = h
            lastPose = pose
            lastTime = time
            lastAlpha = a
            lastTint = tint
            if (a > 0.05f) {
                recordLatestSnapshot(Rect(liveDigits), time, tint, pose.height)
            } else {
                clearLatestSnapshot()
            }

            val dateSize = with(density) { (if (large) 17.sp else 14.sp).toPx() }
            datePaint.textSize = dateSize
            datePaint.color = WHITE
            val dateRetFade = (1f - retP).coerceIn(0f, 1f)
            datePaint.alpha = (230 * a * dateRetFade * (1f - (p * 4f).coerceAtMost(1f))).roundToInt()

            val renderedGlass = if (useGlassGlyphs) {
                renderGlyphGlass(view, surfaceLoc, time, pose, a, maskPaint)
            } else {
                PrismGlassSupport.releaseFluidClockGlyphs()
                false
            }

            drawIntoCanvas { canvas ->
                val native = canvas.nativeCanvas
                native.drawText(
                    date,
                    pose.left + width / 2f,
                    pose.top - with(density) { 10.dp.toPx() },
                    datePaint,
                )
                if (!renderedGlass) {
                    digitPaint.shader =
                        LinearGradient(0f, pose.top, 0f, bottom, WHITE, tint, Shader.TileMode.CLAMP)
                    digitPaint.alpha = (255 * a).roundToInt()
                    FluidDigits.draw(native, time, pose.left, pose.top, pose.textSize, pose.height, digitPaint)
                }
            }
        }
    }

    private fun renderGlyphGlass(
        hostView: android.view.View,
        surfaceLoc: IntArray,
        time: String,
        pose: FluidClockPose,
        alpha: Float,
        maskPaint: Paint,
    ): Boolean {
        val width = FluidDigits.width(time, pose.textSize)
        val height = pose.textSize * FluidDigits.heightEm(pose.height)
        val pad = (pose.textSize * 0.14f).coerceAtLeast(12f)
        val left = floor(pose.left + surfaceLoc[0] - pad).toInt().coerceAtLeast(0)
        val top = floor(pose.top + surfaceLoc[1] - pad).toInt().coerceAtLeast(0)
        val right = ceil(pose.left + width + surfaceLoc[0] + pad).toInt()
        val bottom = ceil(pose.top + height + surfaceLoc[1] + pad).toInt()
        if (right <= left || bottom <= top) return false
        val rect = Rect(left, top, right, bottom)
        val localLeft = pose.left + surfaceLoc[0] - left
        val localTop = pose.top + surfaceLoc[1] - top
        return PrismGlassSupport.renderFluidClockGlyphs(hostView, rect, alpha) { canvas ->
            FluidDigits.draw(canvas, time, localLeft, localTop, pose.textSize, pose.height, maskPaint)
        }
    }

    override fun handoff(): LockscreenClockFace.Handoff? {
        if (!isEnabled || handedOff || lastAlpha <= 0.05f) return null
        val digits = lastDigits ?: return null
        return LockscreenClockFace.Handoff(Rect(digits), lastHeight)
    }

    override fun onHandedOff() {
        stateAtHandoff = launcherState.launcherSmartspaceState.value
        handedOff = true
    }

    override fun onHandoffFinished() {
        handedOff = false
    }

    private fun smallHeight(density: Density, params: PrismFluidClockParams): Float =
        with(density) {
            14.sp.toPx() + 10.dp.toPx() +
                SMALL_SIZE.toPx() * FluidDigits.heightEm(params.smallStretch) + 12.dp.toPx()
        }

    private fun restPose(
        region: ComposeRect,
        large: Boolean,
        time: String,
        density: Density,
        params: PrismFluidClockParams,
    ): FluidClockPose =
        with(density) {
            val dateRow = (if (large) 17.sp else 14.sp).toPx() + 10.dp.toPx()
            if (large) {
                val size = minOf(LARGE_SIZE.toPx(), region.width * 0.84f / FluidDigits.width(time, 1f))
                val inset = LARGE_INSET.toPx()
                val room = region.height - inset - dateRow - 24.dp.toPx()
                val height = ((room / size - 0.742f) / 0.003456f)
                    .coerceIn(params.smallStretch, params.largeStretch)
                FluidClockPose(centred(region, time, size), region.top + inset + dateRow, size, height)
            } else {
                val size = SMALL_SIZE.toPx()
                FluidClockPose(centred(region, time, size), region.top + dateRow, size, params.smallStretch)
            }
        }

    private fun landing(): FluidClockPose? {
        val state = launcherState.launcherSmartspaceState.value ?: return null
        if (!state.visibleOnScreen || state.boundsOnScreen.isEmpty) return null
        val digits = state.boundsOnScreen
        val height = digits.height().toFloat()
        val size = digits.width() / FluidDigits.width("00:00", 1f)
        val fontHeight = FluidDigits.stretchFor(height, size).coerceIn(1f, 1000f)
        return FluidClockPose(digits.left - screenOffset.x, digits.top - screenOffset.y, size, fontHeight)
    }

    private fun homePose(
        width: Float,
        height: Float,
        time: String,
        density: Density,
        params: PrismFluidClockParams,
    ) =
        with(density) {
            val size = HOME_SIZE.toPx()
            val region = ComposeRect(0f, 0f, width, height)
            FluidClockPose(centred(region, time, size), height * 0.57f, size, params.homeStretch)
        }

    private fun centred(region: ComposeRect, time: String, size: Float): Float =
        region.left + (region.width - FluidDigits.width(time, size)) / 2f

    private fun wallpaperTint(context: Context): Int {
        val manager = WallpaperManager.getInstance(context)
        val colors =
            runCatching {
                manager.getWallpaperColors(WallpaperManager.FLAG_LOCK)
                    ?: manager.getWallpaperColors(WallpaperManager.FLAG_SYSTEM)
            }.getOrNull() ?: return LAVENDER
        val hsl = FloatArray(3)
        ColorUtils.colorToHSL(colors.primaryColor.toArgb(), hsl)
        hsl[1] = hsl[1].coerceAtMost(0.6f)
        hsl[2] = 0.84f
        return ColorUtils.HSLToColor(hsl)
    }

    companion object {
        @Volatile
        private var latestSnapshot: Triple<Rect, String, Int>? = null
        @Volatile
        private var latestSnapshotStretch: Float = 0f
        @Volatile
        private var latestSnapshotTimeMs: Long = 0L

        private fun recordLatestSnapshot(rect: Rect, time: String, tint: Int, stretch: Float) {
            latestSnapshot = Triple(rect, time, tint)
            latestSnapshotStretch = stretch
            latestSnapshotTimeMs = SystemClock.uptimeMillis()
        }

        fun clearLatestSnapshot() {
            latestSnapshot = null
            latestSnapshotStretch = 0f
            latestSnapshotTimeMs = 0L
        }

        fun consumeLatestSnapshot(): Triple<Rect, String, Int>? {
            val snap = latestSnapshot ?: return null
            val age = SystemClock.uptimeMillis() - latestSnapshotTimeMs
            latestSnapshot = null
            latestSnapshotTimeMs = 0L
            if (age > LATEST_SNAPSHOT_MAX_AGE_MS) {
                latestSnapshotStretch = 0f
                return null
            }
            return snap
        }

        fun consumeLatestStretch(): Float {
            val s = latestSnapshotStretch
            latestSnapshotStretch = 0f
            return s
        }

        private val LARGE_SIZE = 104.dp
        private val SMALL_SIZE = 68.dp
        private val HOME_SIZE = 84.dp
        private val LARGE_INSET = 18.dp
        private const val WHITE = -1
        private const val LAVENDER = 0xFFD9CCFF.toInt()
        private const val HANDOFF_TIMEOUT_MS = 180L
        private const val HANDOFF_FADE_MS = 100
        private const val RETURN_FLIGHT_MS = 360
        private const val LATEST_SNAPSHOT_MAX_AGE_MS = 1500L
    }
}
