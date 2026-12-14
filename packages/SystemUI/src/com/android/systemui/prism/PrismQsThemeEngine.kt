// SPDX-License-Identifier: Apache-2.0
/*
 * Prism Extreme-Customization Quick Settings Rendering Engine for AuroraAOSP SystemUI.
 *
 * Implements PrismEngine's core philosophy for SystemUI QS & QQS:
 *   1. Host declares semantic state & intents (TileViewModel, BrightnessSliderViewModel,
 *      AudioManager, Media, FooterActionsViewModel); themes own the layout topology,
 *      controls, motion, and embedded AGSL render engine.
 *   2. Zero-overhead baseline: pure geometric themes (such as Windows 10 Mobile Action Center)
 *      mount 0 BlurRegions and explicitly clear window post-process shaders.
 *   3. Theme-embedded Render Engine: optical themes (such as ColorOS Liquid Glass)
 *      ship their own sandboxed AGSL Region Glass shader (executed by SkiaRenderEngine via
 *      SAMPLE_BEHIND with 1 backdrop snapshot per frame) and optional per-card RuntimeShader.
 *   4. Lockscreen & AOD (Doze) safety: strictly gated on LocalSystemUiGlassVisible,
 *      LocalSystemUiGlassAlpha, expansion progress, and safe_mode.flag so QS glass or custom
 *      layouts never leak onto lockscreen or AOD.
 */
package com.android.systemui.prism

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.RenderEffect as AndroidRenderEffect
import android.graphics.RuntimeShader
import android.graphics.drawable.Drawable
import android.media.AudioManager
import android.os.Build
import android.provider.Settings
import android.service.quicksettings.Tile
import android.util.Log
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.graphics.asComposeRenderEffect
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.luminance
import android.view.MotionEvent
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.pointerInteropFilter
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import com.android.compose.ui.graphics.drawInOverlay
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.graphics.drawable.toBitmap
import com.android.systemui.brightness.domain.model.GammaBrightness
import com.android.systemui.brightness.ui.viewmodel.BrightnessSliderViewModel
import com.android.systemui.brightness.ui.viewmodel.Drag
import com.android.systemui.qs.footer.ui.viewmodel.FooterActionsViewModel
import com.android.systemui.qs.panels.ui.compose.TileListener
import com.android.systemui.qs.panels.ui.viewmodel.TileViewModel
import com.android.systemui.qs.panels.ui.viewmodel.toUiState
import java.security.MessageDigest
import java.util.Collections
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

private const val TAG = "PrismQsThemeEngine"

// ColorOS canonical spacing & proportions
private val COLOROS_GAP = 17.dp
private const val COLOROS_SLIDER_ASPECT = 2.28f
private val COLOROS_ACTIVE_BLUE = Color(0xFF0A84FF)
private val METRO_ACCENT_BLUE = Color(0xFF0078D7)

private val COLOROS_WIFI_SPECS = listOf("internet", "wifi")
private val COLOROS_BT_SPECS = listOf("bt", "bluetooth")
private val COLOROS_FALLBACK_SPECS = listOf("cell", "airplane", "flashlight", "dnd", "hotspot")

/**
 * Observes the staged Prism QS Panel specification reactively across theme switches and
 * `safe_mode.flag` toggles without restarting SystemUI.
 */
@Composable
internal fun rememberPrismQsPanelSpec(): PrismSystemTheme.QsPanel? {
    var spec by remember { mutableStateOf(PrismSystemTheme.qsPanel()) }
    LaunchedEffect(Unit) {
        var lastGen = PrismSystemTheme.generation()
        var lastActive = PrismSystemTheme.isActive()
        spec = PrismSystemTheme.qsPanel()
        while (true) {
            delay(500L)
            val active = PrismSystemTheme.isActive()
            val gen = PrismSystemTheme.generation()
            if (active != lastActive || gen != lastGen) {
                lastActive = active
                lastGen = gen
                spec = PrismSystemTheme.qsPanel()
            }
        }
    }
    return spec
}

/**
 * Sandboxed per-card AGSL RuntimeShader cache for theme-embedded surface shaders.
 * Failed shaders are cached by SHA-256 hash so they never retry per frame.
 */
private object PrismThemeCardShaderCache {
    private val failedHashes = Collections.synchronizedSet(HashSet<String>())

    fun sha256(src: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(src.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    fun compile(src: String): RuntimeShader? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return null
        if (src.isBlank() || src.length > 32 * 1024 || src.indexOf('\u0000') >= 0) return null
        val hash = sha256(src)
        if (failedHashes.contains(hash)) return null
        return runCatching { RuntimeShader(src) }
            .onFailure {
                failedHashes.add(hash)
                Log.w(TAG, "Theme card AGSL shader compilation failed (hash=${hash.take(8)}), falling back", it)
            }
            .getOrNull()
    }
}

/**
 * Applies an optional theme-embedded AGSL RuntimeShader directly to a QS card / tile surface,
 * matching PrismEngine's App UI `shaders/<name>.agsl` capability.
 */
internal fun Modifier.prismThemeCardShader(
    agslSource: String?,
    cornerRadiusDp: Float,
    pressAmount: Float,
    accentColor: Color,
): Modifier = composed {
    if (agslSource.isNullOrBlank() || Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
        return@composed this
    }
    val shader = remember(agslSource) { PrismThemeCardShaderCache.compile(agslSource) }
        ?: return@composed this
    val hasResolution = remember(agslSource) { QS_UNIFORM_RESOLUTION.containsMatchIn(agslSource) }
    val hasCorner = remember(agslSource) { QS_UNIFORM_CORNER.containsMatchIn(agslSource) }
    val hasPress = remember(agslSource) { QS_UNIFORM_PRESS.containsMatchIn(agslSource) }
    val hasAccent = remember(agslSource) { QS_UNIFORM_ACCENT.containsMatchIn(agslSource) }
    val density = LocalDensity.current.density
    val cornerPx = cornerRadiusDp * density
    this.graphicsLayer {
        if (size.width > 2f && size.height > 2f) {
            if (hasResolution) {
                runCatching { shader.setFloatUniform("resolution", size.width, size.height) }
            }
            if (hasCorner) {
                runCatching { shader.setFloatUniform("corner", cornerPx) }
            }
            if (hasPress) {
                runCatching { shader.setFloatUniform("press", pressAmount) }
            }
            if (hasAccent) {
                runCatching {
                    shader.setFloatUniform(
                        "accentColor",
                        accentColor.red,
                        accentColor.green,
                        accentColor.blue,
                        accentColor.alpha,
                    )
                }
            }
            runCatching {
                renderEffect =
                    AndroidRenderEffect.createRuntimeShaderEffect(shader, "content")
                        .asComposeRenderEffect()
            }
        }
    }
}

private val QS_UNIFORM_RESOLUTION = Regex("""\buniform\s+\w+\s+resolution\b""")
private val QS_UNIFORM_CORNER = Regex("""\buniform\s+\w+\s+corner\b""")
private val QS_UNIFORM_PRESS = Regex("""\buniform\s+\w+\s+press\b""")
private val QS_UNIFORM_ACCENT = Regex("""\buniform\s+\w+\s+accentColor\b""")

/**
 * Windows 10 Mobile / MetroUI pointer-aware 3D perspective press tilt.
 */
private fun Modifier.metroPointerTilt(maxTiltDeg: Float): Modifier = composed {
    if (maxTiltDeg <= 0.05f) return@composed this
    var targetRotX by remember { mutableFloatStateOf(0f) }
    var targetRotY by remember { mutableFloatStateOf(0f) }
    var targetScale by remember { mutableFloatStateOf(1f) }
    val rotX by animateFloatAsState(
        targetValue = targetRotX,
        animationSpec = spring(stiffness = Spring.StiffnessMediumLow, dampingRatio = 0.72f),
        label = "MetroTiltX",
    )
    val rotY by animateFloatAsState(
        targetValue = targetRotY,
        animationSpec = spring(stiffness = Spring.StiffnessMediumLow, dampingRatio = 0.72f),
        label = "MetroTiltY",
    )
    val scale by animateFloatAsState(
        targetValue = targetScale,
        animationSpec = spring(stiffness = Spring.StiffnessMedium, dampingRatio = 0.78f),
        label = "MetroScale",
    )
    this.pointerInput(maxTiltDeg) {
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false)
            val w = size.width.coerceAtLeast(1).toFloat()
            val h = size.height.coerceAtLeast(1).toFloat()
            val nx = ((down.position.x / w) - 0.5f) * 2f
            val ny = ((down.position.y / h) - 0.5f) * 2f
            targetRotY = nx.coerceIn(-1f, 1f) * maxTiltDeg
            targetRotX = -ny.coerceIn(-1f, 1f) * maxTiltDeg
            targetScale = 0.97f
            waitForUpOrCancellation()
            targetRotX = 0f
            targetRotY = 0f
            targetScale = 1f
        }
    }.graphicsLayer {
        rotationX = rotX
        rotationY = rotY
        scaleX = scale
        scaleY = scale
        cameraDistance = 12f * density
    }
}

/**
 * ColorOS spring press feedback (`cosPress`).
 */
private fun Modifier.cosSpringPress(pressedScale: Float): Modifier = composed {
    val target = pressedScale.coerceIn(0.88f, 1f)
    var pressed by remember { mutableStateOf(false) }
    val scale by animateFloatAsState(
        targetValue = if (pressed) target else 1f,
        animationSpec = spring(stiffness = 600f, dampingRatio = 0.72f),
        label = "CosPressScale",
    )
    this.pointerInput(target) {
        awaitEachGesture {
            awaitFirstDown(requireUnconsumed = false)
            pressed = true
            waitForUpOrCancellation()
            pressed = false
        }
    }.graphicsLayer {
        scaleX = scale
        scaleY = scale
    }
}

/**
 * Renders a real `QSTile.State` icon cleanly inside Compose without allocating every frame.
 */
@Composable
private fun PrismTileIcon(
    state: com.android.systemui.plugins.qs.QSTile.State,
    tint: Color,
    size: Dp,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val density = LocalDensity.current
    val px = with(density) { size.roundToPx().coerceAtLeast(16) }
    val bitmap =
        remember(state.icon, state.iconSupplier, px) {
            runCatching {
                val qsIcon = state.icon ?: state.iconSupplier?.get()
                val drawable: Drawable = qsIcon?.getDrawable(context) ?: return@runCatching null
                drawable.toBitmap(width = px, height = px).asImageBitmap()
            }.getOrNull()
        }
    if (bitmap != null) {
        Image(
            bitmap = bitmap,
            contentDescription = state.label?.toString(),
            colorFilter = ColorFilter.tint(tint),
            modifier = modifier.size(size),
        )
    } else {
        Spacer(modifier = modifier.size(size))
    }
}

/**
 * Top-level entry point for QQS (collapsed Quick Quick Settings) when a Prism QS theme is active.
 */
@Composable
internal fun PrismQuickQuickSettingsHost(
    spec: PrismSystemTheme.QsPanel,
    tiles: List<TileViewModel>,
    brightnessViewModel: BrightnessSliderViewModel,
    showBrightness: Boolean,
    media: @Composable () -> Unit,
    listening: () -> Boolean,
    expansion: () -> Float,
    onExpandRequest: () -> Unit,
    onOpenSettings: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val hostView = LocalView.current
    LaunchedEffect(spec.surface.useRegionGlass) {
        if (!spec.surface.useRegionGlass) {
            PrismWindowRegionGlass.clearWindow(hostView)
        }
    }
    when (spec.layoutMode) {
        "metro_action_center", "win10_metro", "wp10_metro" ->
            PrismMetroQuickQuickSettingsLayout(
                spec = spec,
                tiles = tiles,
                listening = listening,
                onExpandRequest = onExpandRequest,
                onOpenSettings = onOpenSettings,
                modifier = modifier,
            )
        "coloros_control_center", "coloros_liquid_glass", "coloros" ->
            PrismColorOSQuickQuickSettingsLayout(
                spec = spec,
                tiles = tiles,
                brightnessViewModel = brightnessViewModel,
                showBrightness = showBrightness,
                listening = listening,
                expansion = expansion,
                modifier = modifier,
            )
        else ->
            PrismMetroQuickQuickSettingsLayout(
                spec = spec,
                tiles = tiles,
                listening = listening,
                onExpandRequest = onExpandRequest,
                onOpenSettings = onOpenSettings,
                modifier = modifier,
            )
    }
}

/**
 * Top-level entry point for expanded QS when a Prism QS theme is active.
 */
@Composable
internal fun PrismQuickSettingsHost(
    spec: PrismSystemTheme.QsPanel,
    tiles: List<TileViewModel>,
    brightnessViewModel: BrightnessSliderViewModel,
    footerActionsViewModel: FooterActionsViewModel,
    showBrightness: Boolean,
    showMedia: Boolean,
    media: @Composable () -> Unit,
    listening: () -> Boolean,
    expansion: () -> Float,
    onEditClick: () -> Unit,
    onCollapseRequest: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val hostView = LocalView.current
    val regionGlassShader = remember(spec.renderEngine.regionGlassShader) {
        PrismSystemTheme.readShaderSource(spec.renderEngine.regionGlassShader)
    }
    val cardSurfaceShader = remember(spec.renderEngine.cardSurfaceShader) {
        PrismSystemTheme.readShaderSource(spec.renderEngine.cardSurfaceShader)
    }

    LaunchedEffect(spec.surface.useRegionGlass) {
        if (!spec.surface.useRegionGlass) {
            PrismWindowRegionGlass.clearWindow(hostView)
        }
    }

    when (spec.layoutMode) {
        "metro_action_center", "win10_metro", "wp10_metro" ->
            PrismMetroQuickSettingsLayout(
                spec = spec,
                tiles = tiles,
                brightnessViewModel = brightnessViewModel,
                footerActionsViewModel = footerActionsViewModel,
                showBrightness = showBrightness,
                showMedia = showMedia,
                media = media,
                cardSurfaceShader = cardSurfaceShader,
                listening = listening,
                onEditClick = onEditClick,
                onCollapseRequest = onCollapseRequest,
                modifier = modifier,
            )
        "coloros_control_center", "coloros_liquid_glass", "coloros" ->
            PrismColorOSQuickSettingsLayout(
                spec = spec,
                tiles = tiles,
                brightnessViewModel = brightnessViewModel,
                footerActionsViewModel = footerActionsViewModel,
                showBrightness = showBrightness,
                showMedia = showMedia,
                media = media,
                regionGlassShader = regionGlassShader,
                cardSurfaceShader = cardSurfaceShader,
                listening = listening,
                expansion = expansion,
                onEditClick = onEditClick,
                modifier = modifier,
            )
        else ->
            PrismMetroQuickSettingsLayout(
                spec = spec,
                tiles = tiles,
                brightnessViewModel = brightnessViewModel,
                footerActionsViewModel = footerActionsViewModel,
                showBrightness = showBrightness,
                showMedia = showMedia,
                media = media,
                cardSurfaceShader = cardSurfaceShader,
                listening = listening,
                onEditClick = onEditClick,
                onCollapseRequest = onCollapseRequest,
                modifier = modifier,
            )
    }
}

// =================================================================================================
// THEME 1 RENDERER: Windows 10 Mobile Action Center (Zero-Overhead Pure Metro Geometry)
// =================================================================================================

@Composable
private fun PrismMetroQuickQuickSettingsLayout(
    spec: PrismSystemTheme.QsPanel,
    tiles: List<TileViewModel>,
    listening: () -> Boolean,
    onExpandRequest: () -> Unit,
    onOpenSettings: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val cols = spec.qqsColumns.coerceIn(4, 5)
    val visibleTiles = remember(tiles, cols) { tiles.take(cols) }
    TileListener(visibleTiles, listening)

    val accentColor = spec.tiles.activeColor?.let { Color(it) } ?: METRO_ACCENT_BLUE
    val bgColor = spec.surface.backdropScrimColor?.let { Color(it) } ?: Color(0xF2000000)

    Column(
        modifier = modifier
            .fillMaxWidth()
            .background(bgColor)
            .padding(horizontal = 8.dp, vertical = 6.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        // Win10 Mobile top action links: "展开" (Expand) + "全部设置" (All settings)
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 2.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(
                modifier = Modifier
                    .clickable(onClick = onExpandRequest)
                    .padding(vertical = 4.dp, horizontal = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(
                    text = "展开",
                    color = accentColor,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Normal,
                )
                Icon(
                    imageVector = PrismIcons.ExpandMore,
                    contentDescription = null,
                    tint = accentColor,
                    modifier = Modifier.size(16.dp),
                )
            }
            Text(
                text = "全部设置",
                color = accentColor,
                fontSize = 13.sp,
                fontWeight = FontWeight.Normal,
                modifier = Modifier
                    .clickable(onClick = onOpenSettings)
                    .padding(vertical = 4.dp, horizontal = 4.dp),
            )
        }

        // Single crisp row of sharp 0dp Win10 Mobile Quick Actions
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(spec.tiles.gapDp.dp),
        ) {
            visibleTiles.forEach { tile ->
                MetroQuickActionTile(
                    tile = tile,
                    spec = spec,
                    cardSurfaceShader = null,
                    modifier = Modifier.weight(1f).height(64.dp),
                )
            }
            repeat((cols - visibleTiles.size).coerceAtLeast(0)) {
                Spacer(modifier = Modifier.weight(1f))
            }
        }
    }
}

@Composable
private fun PrismMetroQuickSettingsLayout(
    spec: PrismSystemTheme.QsPanel,
    tiles: List<TileViewModel>,
    brightnessViewModel: BrightnessSliderViewModel,
    footerActionsViewModel: FooterActionsViewModel,
    showBrightness: Boolean,
    showMedia: Boolean,
    media: @Composable () -> Unit,
    cardSurfaceShader: String?,
    listening: () -> Boolean,
    onEditClick: () -> Unit,
    onCollapseRequest: () -> Unit,
    modifier: Modifier = Modifier,
) {
    TileListener(tiles, listening)

    val cols = spec.tiles.columns.coerceIn(4, 5)
    val gap = spec.tiles.gapDp.dp
    val accentColor = spec.tiles.activeColor?.let { Color(it) } ?: METRO_ACCENT_BLUE
    val bgColor = spec.surface.backdropScrimColor?.let { Color(it) } ?: Color(0xF5000000)
    val hostView = LocalView.current
    val settingsButton by footerActionsViewModel.settings.collectAsState(initial = null)
    val powerButton = footerActionsViewModel.power

    Column(
        modifier = modifier
            .fillMaxWidth()
            .background(bgColor)
            .padding(horizontal = 8.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        // Win10 Mobile Action Center Header Strip: "折叠" + "编辑" + "全部设置" + Power
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(
                modifier = Modifier
                    .clickable(onClick = onCollapseRequest)
                    .padding(vertical = 4.dp, horizontal = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(
                    text = "折叠",
                    color = accentColor,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Normal,
                )
                Icon(
                    imageVector = PrismIcons.ExpandLess,
                    contentDescription = null,
                    tint = accentColor,
                    modifier = Modifier.size(18.dp),
                )
            }
            Row(
                horizontalArrangement = Arrangement.spacedBy(16.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (spec.footer.showEdit) {
                    Text(
                        text = "编辑",
                        color = accentColor,
                        fontSize = 14.sp,
                        modifier = Modifier
                            .clickable(onClick = onEditClick)
                            .padding(vertical = 4.dp),
                    )
                }
                if (spec.footer.showSettings && settingsButton != null) {
                    Text(
                        text = "全部设置",
                        color = accentColor,
                        fontSize = 14.sp,
                        modifier = Modifier
                            .clickable {
                                settingsButton?.onClick?.invoke(
                                    com.android.systemui.animation.Expandable.fromView(hostView)
                                )
                            }
                            .padding(vertical = 4.dp),
                    )
                }
                if (spec.footer.showPower && powerButton != null) {
                    Icon(
                        imageVector = PrismIcons.PowerSettingsNew,
                        contentDescription = "Power",
                        tint = Color.White,
                        modifier = Modifier
                            .size(20.dp)
                            .clickable {
                                powerButton.onClick(
                                    com.android.systemui.animation.Expandable.fromView(hostView)
                                )
                            },
                    )
                }
            }
        }

        // Sharp 0dp Metro Brightness Bar
        if (showBrightness) {
            MetroFlatBrightnessBar(
                viewModel = brightnessViewModel,
                accentColor = accentColor,
                modifier = Modifier.fillMaxWidth(),
            )
        }

        // Media slot in sharp 0dp Metro frame
        if (showMedia) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(Color(0xFF1A1A1A))
                    .border(1.dp, Color(0xFF333333)),
            ) {
                media()
            }
        }

        // Crisp 4-column (or 5-column) Windows 10 Mobile Quick Action Tile Matrix
        val rows = remember(tiles, cols) { tiles.chunked(cols) }
        Column(verticalArrangement = Arrangement.spacedBy(gap)) {
            rows.forEach { rowTiles ->
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(gap),
                ) {
                    rowTiles.forEach { tile ->
                        MetroQuickActionTile(
                            tile = tile,
                            spec = spec,
                            cardSurfaceShader = cardSurfaceShader,
                            modifier = Modifier.weight(1f).height(68.dp),
                        )
                    }
                    repeat((cols - rowTiles.size).coerceAtLeast(0)) {
                        Spacer(modifier = Modifier.weight(1f))
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun MetroQuickActionTile(
    tile: TileViewModel,
    spec: PrismSystemTheme.QsPanel,
    cardSurfaceShader: String?,
    modifier: Modifier = Modifier,
) {
    val state by produceState(tile.currentState, tile) {
        tile.state.collect { value = it }
    }
    val isActive = state.state == Tile.STATE_ACTIVE
    val isUnavailable = state.state == Tile.STATE_UNAVAILABLE

    val accentColor = spec.tiles.activeColor?.let { Color(it) } ?: METRO_ACCENT_BLUE
    val inactiveColor = spec.tiles.inactiveColor?.let { Color(it) } ?: Color(0xFF2B2B2B)
    val borderColor = spec.tiles.borderColor?.let { Color(it) } ?: Color(0xFF3D3D3D)

    val tileBg by animateColorAsState(
        targetValue = when {
            isActive -> accentColor
            isUnavailable -> inactiveColor.copy(alpha = 0.5f)
            else -> inactiveColor
        },
        animationSpec = tween(durationMillis = 140),
        label = "MetroTileBg",
    )
    val contentTint = when {
        isActive -> Color.White
        isUnavailable -> Color.White.copy(alpha = 0.38f)
        else -> Color(0xFFE6E6E6)
    }
    val shape = RoundedCornerShape(spec.tiles.cornerRadiusDp.dp)

    Box(
        modifier = modifier
            .metroPointerTilt(spec.motion.pressTiltDeg)
            .clip(shape)
            .background(tileBg, shape)
            .then(
                if (spec.tiles.borderWidthDp > 0f && !isActive) {
                    Modifier.border(spec.tiles.borderWidthDp.dp, borderColor, shape)
                } else {
                    Modifier
                }
            )
            .prismThemeCardShader(
                agslSource = cardSurfaceShader,
                cornerRadiusDp = spec.tiles.cornerRadiusDp,
                pressAmount = if (isActive) 1f else 0f,
                accentColor = accentColor,
            )
            .combinedClickable(
                enabled = !isUnavailable,
                onClick = { tile.mainClick(tile.expandable) },
                onLongClick = { tile.settingsClick(tile.expandable) },
            )
            .padding(horizontal = 8.dp, vertical = 7.dp),
    ) {
        // Authentic Win10 Mobile placement: crisp icon top-left, label bottom-left
        PrismTileIcon(
            state = state,
            tint = contentTint,
            size = 20.dp,
            modifier = Modifier.align(Alignment.TopStart),
        )
        if (spec.tiles.showLabels) {
            Text(
                text = state.label?.toString().orEmpty(),
                color = contentTint,
                fontSize = 11.sp,
                lineHeight = 13.sp,
                fontWeight = FontWeight.Normal,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.align(Alignment.BottomStart),
            )
        }
    }
}

@Composable
private fun MetroFlatBrightnessBar(
    viewModel: BrightnessSliderViewModel,
    accentColor: Color,
    modifier: Modifier = Modifier,
) {
    val scope = rememberCoroutineScope()
    val minGamma = viewModel.minBrightness.value
    val maxGamma = viewModel.maxBrightness.value
    val range = (maxGamma - minGamma).coerceAtLeast(1)
    val currentGamma = viewModel.currentBrightness.value
    var localFraction by remember(currentGamma) {
        mutableFloatStateOf(((currentGamma - minGamma).toFloat() / range).coerceIn(0f, 1f))
    }
    val hostView = LocalView.current
    val autoEnabled by viewModel.isAutoBrightnessEnabled.collectAsState()

    Row(
        modifier = modifier
            .then(if (viewModel.showMirror) Modifier.drawInOverlay() else Modifier)
            .height(44.dp)
            .background(Color(0xFF1F1F1F))
            .border(1.dp, Color(0xFF3A3A3A))
            .padding(horizontal = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Icon(
            imageVector = when {
                localFraction < 0.33f -> PrismIcons.BrightnessLow
                localFraction < 0.66f -> PrismIcons.BrightnessMedium
                else -> PrismIcons.BrightnessHigh
            },
            contentDescription = "Brightness",
            tint = Color.White,
            modifier = Modifier.size(18.dp),
        )
        Box(
            modifier = Modifier
                .weight(1f)
                .height(24.dp)
                .pointerInteropFilter { ev ->
                    when (ev.actionMasked) {
                        MotionEvent.ACTION_DOWN ->
                            hostView.parent?.requestDisallowInterceptTouchEvent(true)
                        MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL ->
                            hostView.parent?.requestDisallowInterceptTouchEvent(false)
                    }
                    false
                }
                .pointerInput(minGamma, maxGamma) {
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        down.consume()
                        viewModel.setIsDragging(true)
                        val startF = (down.position.x / size.width.coerceAtLeast(1)).coerceIn(0f, 1f)
                        localFraction = startF
                        scope.launch {
                            viewModel.onDrag(Drag.Dragging(GammaBrightness(minGamma + (startF * range).roundToInt())))
                        }
                        var completed = false
                        while (true) {
                            val event = awaitPointerEvent(PointerEventPass.Main)
                            val change = event.changes.firstOrNull { it.id == down.id } ?: break
                            if (!change.pressed) {
                                change.consume()
                                completed = true
                                break
                            }
                            change.consume()
                            val f = (change.position.x / size.width.coerceAtLeast(1)).coerceIn(0f, 1f)
                            localFraction = f
                            val g = minGamma + (f * range).roundToInt()
                            scope.launch { viewModel.onDrag(Drag.Dragging(GammaBrightness(g))) }
                        }
                        viewModel.setIsDragging(false)
                        if (completed) {
                            val g = minGamma + (localFraction * range).roundToInt()
                            scope.launch { viewModel.onDrag(Drag.Stopped(GammaBrightness(g))) }
                        }
                    }
                },
            contentAlignment = Alignment.CenterStart,
        ) {
            // Flat 4dp Metro track + crisp square thumb
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(4.dp)
                    .background(Color(0xFF4A4A4A)),
            )
            Box(
                modifier = Modifier
                    .fillMaxWidth(localFraction)
                    .height(4.dp)
                    .background(accentColor),
            )
            BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
                val thumbX = (maxWidth - 10.dp) * localFraction
                Box(
                    modifier = Modifier
                        .offset(x = thumbX)
                        .width(10.dp)
                        .height(20.dp)
                        .background(Color.White),
                )
            }
        }
        Box(
            modifier = Modifier
                .size(30.dp)
                .background(if (autoEnabled) accentColor else Color(0xFF2B2B2B))
                .clickable { viewModel.setAutoBrightnessEnabled(!autoEnabled) },
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = PrismIcons.BrightnessAuto,
                contentDescription = "Auto Brightness",
                tint = Color.White,
                modifier = Modifier.size(16.dp),
            )
        }
    }
}

// =================================================================================================
// THEME 2 RENDERER: ColorOS Control Center + Real-Scene HyperLight Liquid Glass
// =================================================================================================

@Composable
private fun PrismColorOSQuickQuickSettingsLayout(
    spec: PrismSystemTheme.QsPanel,
    tiles: List<TileViewModel>,
    brightnessViewModel: BrightnessSliderViewModel,
    showBrightness: Boolean,
    listening: () -> Boolean,
    expansion: () -> Float,
    modifier: Modifier = Modifier,
) {
    val visibleTiles = remember(tiles) { tiles.take(4) }
    TileListener(visibleTiles, listening)

    val regionGlassShader = remember(spec.renderEngine.regionGlassShader) {
        PrismSystemTheme.readShaderSource(spec.renderEngine.regionGlassShader)
    }
    val glassParams = remember(spec) { spec.toGlassParams() }
    val activeAccent = spec.tiles.activeColor?.let { Color(it) } ?: COLOROS_ACTIVE_BLUE

    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(COLOROS_GAP),
        ) {
            visibleTiles.forEach { tile ->
                ColorOSRoundTile(
                    tile = tile,
                    tileSize = 62.dp,
                    glassParams = glassParams,
                    regionGlassShader = regionGlassShader,
                    cardSurfaceShader = null,
                    activeAccent = activeAccent,
                    showLabel = false,
                    modifier = Modifier.weight(1f),
                )
            }
        }
    }
}

@Composable
private fun PrismColorOSQuickSettingsLayout(
    spec: PrismSystemTheme.QsPanel,
    tiles: List<TileViewModel>,
    brightnessViewModel: BrightnessSliderViewModel,
    footerActionsViewModel: FooterActionsViewModel,
    showBrightness: Boolean,
    showMedia: Boolean,
    media: @Composable () -> Unit,
    regionGlassShader: String?,
    cardSurfaceShader: String?,
    listening: () -> Boolean,
    expansion: () -> Float,
    onEditClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val hostView = LocalView.current
    val glassParams = remember(spec) { spec.toGlassParams() }
    val activeAccent = spec.tiles.activeColor?.let { Color(it) } ?: COLOROS_ACTIVE_BLUE

    // ColorOS pinned tile resolution: Wi-Fi + Bluetooth (with graceful fallback)
    val (pinnedPair, remainingTiles) = remember(tiles) { resolveColorOSPinnedTiles(tiles) }
    TileListener(tiles, listening)

    val settingsButton by footerActionsViewModel.settings.collectAsState(initial = null)
    val powerButton = footerActionsViewModel.power

    BoxWithConstraints(modifier = modifier.fillMaxWidth()) {
        // Strict ColorOS 4-column grid math (17dp gap)
        val columnSize = ((maxWidth - COLOROS_GAP * 3) / 4).coerceAtLeast(48.dp)
        val tileSize = columnSize.coerceIn(56.dp, 74.dp)
        val moduleHeight = tileSize * 2 + COLOROS_GAP
        val sliderWidth = minOf(columnSize, moduleHeight / COLOROS_SLIDER_ASPECT)
        val mediaWidth = columnSize * 2 + COLOROS_GAP
        val cardRadius = spec.surface.cardCornerRadiusDp.dp
        val cardShape = RoundedCornerShape(cardRadius)

        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(COLOROS_GAP),
        ) {
            // ColorOS Floating Top Action Buttons (Edit / Settings / Power)
            if (spec.footer.showEdit || spec.footer.showSettings || spec.footer.showPower) {
                Row(
                    modifier = Modifier.fillMaxWidth().colorOSCascadeReveal(0, expansion),
                    horizontalArrangement = Arrangement.End,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        if (spec.footer.showEdit) {
                            ColorOSHeaderCircleButton(
                                icon = PrismIcons.Edit,
                                contentDescription = "Edit",
                                glassParams = glassParams,
                                regionGlassShader = regionGlassShader,
                                onClick = onEditClick,
                            )
                        }
                        if (spec.footer.showSettings && settingsButton != null) {
                            ColorOSHeaderCircleButton(
                                icon = PrismIcons.Settings,
                                contentDescription = "Settings",
                                glassParams = glassParams,
                                regionGlassShader = regionGlassShader,
                                onClick = {
                                    settingsButton?.onClick?.invoke(
                                        com.android.systemui.animation.Expandable.fromView(hostView)
                                    )
                                },
                            )
                        }
                        if (spec.footer.showPower && powerButton != null) {
                            ColorOSHeaderCircleButton(
                                icon = PrismIcons.PowerSettingsNew,
                                contentDescription = "Power",
                                glassParams = glassParams,
                                regionGlassShader = regionGlassShader,
                                onClick = {
                                    powerButton.onClick(
                                        com.android.systemui.animation.Expandable.fromView(hostView)
                                    )
                                },
                            )
                        }
                    }
                }
            }

            // Row 1: Two Pinned Wide Pill Cards (Wi-Fi + Bluetooth)
            if (pinnedPair.isNotEmpty()) {
                Row(
                    modifier = Modifier.fillMaxWidth().colorOSCascadeReveal(1, expansion),
                    horizontalArrangement = Arrangement.spacedBy(COLOROS_GAP),
                ) {
                    pinnedPair.forEach { tile ->
                        ColorOSWidePillTile(
                            tile = tile,
                            height = tileSize,
                            glassParams = glassParams,
                            regionGlassShader = regionGlassShader,
                            cardSurfaceShader = cardSurfaceShader,
                            activeAccent = activeAccent,
                            modifier = Modifier.weight(1f),
                        )
                    }
                    if (pinnedPair.size < 2) {
                        Spacer(modifier = Modifier.weight(1f))
                    }
                }
            }

            // Row 2: 2-Column Media Card + Tall Vertical Brightness Slider + Tall Vertical Volume Slider
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(moduleHeight)
                    .colorOSCascadeReveal(2, expansion),
                horizontalArrangement = Arrangement.spacedBy(COLOROS_GAP),
            ) {
                // Media Card (Columns 1-2) with real-scene HyperLight Liquid Glass
                Box(
                    modifier = Modifier
                        .width(mediaWidth)
                        .fillMaxHeight()
                        .cosSpringPress(spec.motion.pressScale)
                        .prismThemeSurfaceGlass(
                            params = glassParams,
                            customAgslSource = regionGlassShader,
                            cornerRadiusOverrideDp = spec.surface.cardCornerRadiusDp,
                        )
                        .clip(cardShape)
                        .background(Color.White.copy(alpha = 0.08f), cardShape)
                        .prismThemeCardShader(
                            agslSource = cardSurfaceShader,
                            cornerRadiusDp = spec.surface.cardCornerRadiusDp,
                            pressAmount = 0f,
                            accentColor = activeAccent,
                        ),
                    contentAlignment = Alignment.Center,
                ) {
                    if (showMedia) {
                        media()
                    } else {
                        ColorOSIdleMediaCard()
                    }
                }

                // Tall Vertical Brightness Slider (Column 3)
                Box(
                    modifier = Modifier.width(columnSize).fillMaxHeight(),
                    contentAlignment = Alignment.Center,
                ) {
                    if (showBrightness) {
                        ColorOSVerticalBrightnessSlider(
                            viewModel = brightnessViewModel,
                            glassParams = glassParams,
                            regionGlassShader = regionGlassShader,
                            cornerRadiusDp = spec.surface.sliderCornerRadiusDp,
                            modifier = Modifier.width(sliderWidth).fillMaxHeight(),
                        )
                    }
                }

                // Tall Vertical Volume Slider (Column 4)
                Box(
                    modifier = Modifier.width(columnSize).fillMaxHeight(),
                    contentAlignment = Alignment.Center,
                ) {
                    ColorOSVerticalVolumeSlider(
                        glassParams = glassParams,
                        regionGlassShader = regionGlassShader,
                        cornerRadiusDp = spec.surface.sliderCornerRadiusDp,
                        modifier = Modifier.width(sliderWidth).fillMaxHeight(),
                    )
                }
            }

            // Row 3: My Devices Pill + 3-Way Ringer Mode Switch (Ring / Vibrate / Silent)
            Row(
                modifier = Modifier.fillMaxWidth().colorOSCascadeReveal(3, expansion),
                horizontalArrangement = Arrangement.spacedBy(COLOROS_GAP),
            ) {
                ColorOSMyDevicesPill(
                    height = tileSize,
                    glassParams = glassParams,
                    regionGlassShader = regionGlassShader,
                    cardSurfaceShader = cardSurfaceShader,
                    activeAccent = activeAccent,
                    onClick = {
                        runCatching {
                            val intent = Intent(Settings.ACTION_BLUETOOTH_SETTINGS).apply {
                                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            }
                            context.startActivity(intent)
                        }
                    },
                    modifier = Modifier.weight(1f),
                )
                ColorOSRingerModeSwitch(
                    height = tileSize,
                    glassParams = glassParams,
                    regionGlassShader = regionGlassShader,
                    activeAccent = activeAccent,
                    modifier = Modifier.weight(1f),
                )
            }

            // Row 4+: 4-Column Circular Icon Tile Grid with Labels Below
            if (remainingTiles.isNotEmpty()) {
                val tileRows = remember(remainingTiles) { remainingTiles.chunked(4) }
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .colorOSCascadeReveal(4, expansion),
                    verticalArrangement = Arrangement.spacedBy(14.dp),
                ) {
                    tileRows.forEach { rowTiles ->
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(COLOROS_GAP),
                        ) {
                            rowTiles.forEach { tile ->
                                ColorOSRoundTile(
                                    tile = tile,
                                    tileSize = tileSize,
                                    glassParams = glassParams,
                                    regionGlassShader = regionGlassShader,
                                    cardSurfaceShader = cardSurfaceShader,
                                    activeAccent = activeAccent,
                                    showLabel = spec.tiles.showLabels,
                                    modifier = Modifier.weight(1f),
                                )
                            }
                            repeat((4 - rowTiles.size).coerceAtLeast(0)) {
                                Spacer(modifier = Modifier.weight(1f))
                            }
                        }
                    }
                }
            }
        }
    }
}

private fun resolveColorOSPinnedTiles(
    tiles: List<TileViewModel>
): Pair<List<TileViewModel>, List<TileViewModel>> {
    val bySpec = tiles.associateBy { it.spec.spec }
    val chosen = mutableListOf<TileViewModel>()
    val first = COLOROS_WIFI_SPECS.firstNotNullOfOrNull { bySpec[it] }
        ?: COLOROS_FALLBACK_SPECS.firstNotNullOfOrNull { bySpec[it] }
    if (first != null) chosen.add(first)
    val second = COLOROS_BT_SPECS.firstNotNullOfOrNull { bySpec[it] }
        ?: COLOROS_FALLBACK_SPECS.firstNotNullOfOrNull { spec ->
            bySpec[spec]?.takeIf { it !in chosen }
        }
    if (second != null && second !in chosen) chosen.add(second)
    val remaining = tiles.filterNot { it in chosen }
    return chosen to remaining
}

private fun Modifier.colorOSCascadeReveal(index: Int, expansion: () -> Float): Modifier =
    this.graphicsLayer {
        val p = expansion().coerceIn(0f, 1f)
        val start = (index * 0.06f).coerceAtMost(0.35f)
        val local = ((p - start) / (1f - start).coerceAtLeast(0.01f)).coerceIn(0f, 1f)
        alpha = local
        translationY = (1f - local) * 18f * density
    }

@Composable
private fun ColorOSHeaderCircleButton(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    contentDescription: String,
    glassParams: PrismGlassParams?,
    regionGlassShader: String?,
    onClick: () -> Unit,
) {
    Box(
        modifier = Modifier
            .size(38.dp)
            .cosSpringPress(0.92f)
            .prismThemeSurfaceGlass(
                params = glassParams,
                customAgslSource = regionGlassShader,
                cornerRadiusOverrideDp = 19f,
            )
            .clip(CircleShape)
            .background(Color.White.copy(alpha = 0.12f), CircleShape)
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = contentDescription,
            tint = Color.White,
            modifier = Modifier.size(18.dp),
        )
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ColorOSWidePillTile(
    tile: TileViewModel,
    height: Dp,
    glassParams: PrismGlassParams?,
    regionGlassShader: String?,
    cardSurfaceShader: String?,
    activeAccent: Color,
    modifier: Modifier = Modifier,
) {
    val state by produceState(tile.currentState, tile) {
        tile.state.collect { value = it }
    }
    val isActive = state.state == Tile.STATE_ACTIVE
    val isUnavailable = state.state == Tile.STATE_UNAVAILABLE
    val pillRadiusDp = height.value * 0.5f
    val pillShape = RoundedCornerShape(pillRadiusDp.dp)

    // Translucent glass tint so real-scene HyperLight liquid glass shines through!
    val bgTint by animateColorAsState(
        targetValue = if (isActive) activeAccent.copy(alpha = 0.42f) else Color.White.copy(alpha = 0.10f),
        animationSpec = tween(180),
        label = "ColorOSWideTint",
    )
    val iconBadgeBg by animateColorAsState(
        targetValue = if (isActive) Color.White.copy(alpha = 0.24f) else Color.White.copy(alpha = 0.14f),
        animationSpec = tween(180),
        label = "ColorOSWideIconBg",
    )

    Row(
        modifier = modifier
            .height(height)
            .cosSpringPress(0.96f)
            .prismThemeSurfaceGlass(
                params = glassParams,
                customAgslSource = regionGlassShader,
                cornerRadiusOverrideDp = pillRadiusDp,
            )
            .clip(pillShape)
            .background(bgTint, pillShape)
            .prismThemeCardShader(
                agslSource = cardSurfaceShader,
                cornerRadiusDp = pillRadiusDp,
                pressAmount = if (isActive) 1f else 0f,
                accentColor = activeAccent,
            )
            .combinedClickable(
                enabled = !isUnavailable,
                onClick = { tile.mainClick(tile.expandable) },
                onLongClick = { tile.settingsClick(tile.expandable) },
            )
            .padding(horizontal = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        val resources = LocalContext.current.resources
        val handlesToggle = remember(state, resources) {
            state.toUiState(resources).handlesToggleClick
        }
        // Dual-target icon circle: tap directly to toggle
        Box(
            modifier = Modifier
                .size((height - 18.dp).coerceAtLeast(36.dp))
                .clip(CircleShape)
                .background(iconBadgeBg, CircleShape)
                .clickable(enabled = !isUnavailable) {
                    if (handlesToggle) tile.toggleClick() else tile.mainClick(tile.expandable)
                },
            contentAlignment = Alignment.Center,
        ) {
            PrismTileIcon(
                state = state,
                tint = Color.White,
                size = 20.dp,
            )
        }
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = state.label?.toString().orEmpty(),
                color = Color.White,
                fontSize = 13.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            val sub = state.secondaryLabel?.toString().orEmpty()
            if (sub.isNotBlank()) {
                Text(
                    text = sub,
                    color = Color.White.copy(alpha = 0.72f),
                    fontSize = 11.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
private fun ColorOSIdleMediaCard() {
    Column(
        modifier = Modifier.fillMaxSize().padding(14.dp),
        verticalArrangement = Arrangement.SpaceBetween,
    ) {
        Box(
            modifier = Modifier
                .size(36.dp)
                .clip(CircleShape)
                .background(Color.White.copy(alpha = 0.16f)),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = PrismIcons.MusicNote,
                contentDescription = null,
                tint = Color.White,
                modifier = Modifier.size(20.dp),
            )
        }
        Column {
            Text(
                text = "未在播放",
                color = Color.White,
                fontSize = 14.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
            )
            Text(
                text = "媒体控制",
                color = Color.White.copy(alpha = 0.65f),
                fontSize = 12.sp,
                maxLines = 1,
            )
        }
    }
}

@Composable
private fun ColorOSVerticalBrightnessSlider(
    viewModel: BrightnessSliderViewModel,
    glassParams: PrismGlassParams?,
    regionGlassShader: String?,
    cornerRadiusDp: Float,
    modifier: Modifier = Modifier,
) {
    val scope = rememberCoroutineScope()
    val minGamma = viewModel.minBrightness.value
    val maxGamma = viewModel.maxBrightness.value
    val range = (maxGamma - minGamma).coerceAtLeast(1)
    val currentGamma = viewModel.currentBrightness.value
    var fraction by remember(currentGamma) {
        mutableFloatStateOf(((currentGamma - minGamma).toFloat() / range).coerceIn(0f, 1f))
    }
    val hostView = LocalView.current
    val shape = RoundedCornerShape(cornerRadiusDp.dp)

    Box(
        modifier = modifier
            .then(if (viewModel.showMirror) Modifier.drawInOverlay() else Modifier)
            .prismThemeSurfaceGlass(
                params = glassParams,
                customAgslSource = regionGlassShader,
                cornerRadiusOverrideDp = cornerRadiusDp,
            )
            .clip(shape)
            .background(Color.White.copy(alpha = 0.10f), shape)
            .pointerInteropFilter { ev ->
                when (ev.actionMasked) {
                    MotionEvent.ACTION_DOWN ->
                        hostView.parent?.requestDisallowInterceptTouchEvent(true)
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL ->
                        hostView.parent?.requestDisallowInterceptTouchEvent(false)
                }
                false
            }
            .pointerInput(minGamma, maxGamma) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    down.consume()
                    viewModel.setIsDragging(true)
                    val startF = (1f - down.position.y / size.height.coerceAtLeast(1)).coerceIn(0f, 1f)
                    fraction = startF
                    scope.launch {
                        viewModel.onDrag(Drag.Dragging(GammaBrightness(minGamma + (startF * range).roundToInt())))
                    }
                    var completed = false
                    while (true) {
                        val event = awaitPointerEvent(PointerEventPass.Main)
                        val change = event.changes.firstOrNull { it.id == down.id } ?: break
                        if (!change.pressed) {
                            change.consume()
                            completed = true
                            break
                        }
                        change.consume()
                        val f = (1f - change.position.y / size.height.coerceAtLeast(1)).coerceIn(0f, 1f)
                        fraction = f
                        val g = minGamma + (f * range).roundToInt()
                        scope.launch { viewModel.onDrag(Drag.Dragging(GammaBrightness(g))) }
                    }
                    viewModel.setIsDragging(false)
                    if (completed) {
                        val g = minGamma + (fraction * range).roundToInt()
                        scope.launch { viewModel.onDrag(Drag.Stopped(GammaBrightness(g))) }
                    }
                }
            },
        contentAlignment = Alignment.BottomCenter,
    ) {
        // Rising white glass fill from bottom (canonical ColorOS tall slider)
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .fillMaxHeight(fraction.coerceIn(0.02f, 1f))
                .background(Color.White.copy(alpha = 0.88f)),
        )
        Icon(
            imageVector = when {
                fraction < 0.33f -> PrismIcons.BrightnessLow
                fraction < 0.66f -> PrismIcons.BrightnessMedium
                else -> PrismIcons.BrightnessHigh
            },
            contentDescription = "Brightness",
            tint = if (fraction > 0.22f) Color(0xFF1C1C1E) else Color.White,
            modifier = Modifier.padding(bottom = 14.dp).size(22.dp),
        )
    }
}

@Composable
private fun ColorOSVerticalVolumeSlider(
    glassParams: PrismGlassParams?,
    regionGlassShader: String?,
    cornerRadiusDp: Float,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val audioManager = remember(context) { context.getSystemService(AudioManager::class.java) }
    val maxVol = remember(audioManager) {
        (audioManager?.getStreamMaxVolume(AudioManager.STREAM_MUSIC) ?: 15).coerceAtLeast(1)
    }
    var fraction by remember {
        val cur = audioManager?.getStreamVolume(AudioManager.STREAM_MUSIC) ?: 0
        mutableFloatStateOf((cur.toFloat() / maxVol).coerceIn(0f, 1f))
    }

    DisposableEffect(context, audioManager) {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context?, intent: Intent?) {
                val cur = audioManager?.getStreamVolume(AudioManager.STREAM_MUSIC) ?: return
                fraction = (cur.toFloat() / maxVol).coerceIn(0f, 1f)
            }
        }
        val filter = IntentFilter("android.media.VOLUME_CHANGED_ACTION")
        runCatching { context.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED) }
        onDispose { runCatching { context.unregisterReceiver(receiver) } }
    }

    val hostView = LocalView.current
    val shape = RoundedCornerShape(cornerRadiusDp.dp)
    Box(
        modifier = modifier
            .prismThemeSurfaceGlass(
                params = glassParams,
                customAgslSource = regionGlassShader,
                cornerRadiusOverrideDp = cornerRadiusDp,
            )
            .clip(shape)
            .background(Color.White.copy(alpha = 0.10f), shape)
            .pointerInteropFilter { ev ->
                when (ev.actionMasked) {
                    MotionEvent.ACTION_DOWN ->
                        hostView.parent?.requestDisallowInterceptTouchEvent(true)
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL ->
                        hostView.parent?.requestDisallowInterceptTouchEvent(false)
                }
                false
            }
            .pointerInput(audioManager, maxVol) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    down.consume()
                    val startF = (1f - down.position.y / size.height.coerceAtLeast(1)).coerceIn(0f, 1f)
                    fraction = startF
                    audioManager?.setStreamVolume(
                        AudioManager.STREAM_MUSIC,
                        (startF * maxVol).roundToInt(),
                        0,
                    )
                    while (true) {
                        val event = awaitPointerEvent(PointerEventPass.Main)
                        val change = event.changes.firstOrNull { it.id == down.id } ?: break
                        if (!change.pressed) {
                            change.consume()
                            break
                        }
                        change.consume()
                        val f = (1f - change.position.y / size.height.coerceAtLeast(1)).coerceIn(0f, 1f)
                        fraction = f
                        audioManager?.setStreamVolume(
                            AudioManager.STREAM_MUSIC,
                            (f * maxVol).roundToInt(),
                            0,
                        )
                    }
                }
            },
        contentAlignment = Alignment.BottomCenter,
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .fillMaxHeight(fraction.coerceIn(0.02f, 1f))
                .background(Color.White.copy(alpha = 0.88f)),
        )
        Icon(
            imageVector = when {
                fraction <= 0.02f -> PrismIcons.VolumeOff
                fraction < 0.5f -> PrismIcons.VolumeDown
                else -> PrismIcons.VolumeUp
            },
            contentDescription = "Volume",
            tint = if (fraction > 0.22f) Color(0xFF1C1C1E) else Color.White,
            modifier = Modifier.padding(bottom = 14.dp).size(22.dp),
        )
    }
}

@Composable
private fun ColorOSMyDevicesPill(
    height: Dp,
    glassParams: PrismGlassParams?,
    regionGlassShader: String?,
    cardSurfaceShader: String?,
    activeAccent: Color,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val radiusDp = height.value * 0.5f
    val shape = RoundedCornerShape(radiusDp.dp)
    Row(
        modifier = modifier
            .height(height)
            .cosSpringPress(0.96f)
            .prismThemeSurfaceGlass(
                params = glassParams,
                customAgslSource = regionGlassShader,
                cornerRadiusOverrideDp = radiusDp,
            )
            .clip(shape)
            .background(Color.White.copy(alpha = 0.10f), shape)
            .prismThemeCardShader(
                agslSource = cardSurfaceShader,
                cornerRadiusDp = radiusDp,
                pressAmount = 0f,
                accentColor = activeAccent,
            )
            .clickable(onClick = onClick)
            .padding(horizontal = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Icon(
            imageVector = PrismIcons.DevicesOther,
            contentDescription = null,
            tint = Color.White,
            modifier = Modifier.size(20.dp),
        )
        Text(
            text = "我的设备",
            color = Color.White,
            fontSize = 13.sp,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun ColorOSRingerModeSwitch(
    height: Dp,
    glassParams: PrismGlassParams?,
    regionGlassShader: String?,
    activeAccent: Color,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val audioManager = remember(context) { context.getSystemService(AudioManager::class.java) }
    var ringerMode by remember {
        mutableIntStateOf(audioManager?.ringerMode ?: AudioManager.RINGER_MODE_NORMAL)
    }

    DisposableEffect(context, audioManager) {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context?, intent: Intent?) {
                ringerMode = audioManager?.ringerMode ?: return
            }
        }
        val filter = IntentFilter(AudioManager.RINGER_MODE_CHANGED_ACTION)
        runCatching { context.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED) }
        onDispose { runCatching { context.unregisterReceiver(receiver) } }
    }

    val radiusDp = height.value * 0.5f
    val shape = RoundedCornerShape(radiusDp.dp)
    val modes = listOf(
        AudioManager.RINGER_MODE_NORMAL to PrismIcons.NotificationsActive,
        AudioManager.RINGER_MODE_VIBRATE to PrismIcons.Vibration,
        AudioManager.RINGER_MODE_SILENT to PrismIcons.NotificationsOff,
    )
    val selectedIdx = modes.indexOfFirst { it.first == ringerMode }.coerceAtLeast(0)

    BoxWithConstraints(
        modifier = modifier
            .height(height)
            .prismThemeSurfaceGlass(
                params = glassParams,
                customAgslSource = regionGlassShader,
                cornerRadiusOverrideDp = radiusDp,
            )
            .clip(shape)
            .background(Color.White.copy(alpha = 0.10f), shape)
            .padding(4.dp),
    ) {
        val slotWidth = maxWidth / 3
        val bubbleOffset by animateDpAsState(
            targetValue = slotWidth * selectedIdx,
            animationSpec = spring(stiffness = 500f, dampingRatio = 0.78f),
            label = "ColorOSRingerBubble",
        )
        Box(
            modifier = Modifier
                .offset(x = bubbleOffset)
                .width(slotWidth)
                .fillMaxHeight()
                .clip(CircleShape)
                .background(activeAccent.copy(alpha = 0.75f), CircleShape),
        )
        Row(modifier = Modifier.fillMaxSize()) {
            modes.forEachIndexed { idx, (mode, icon) ->
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight()
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null,
                        ) {
                            ringerMode = mode
                            runCatching { audioManager?.ringerModeInternal = mode }
                                .onFailure { runCatching { audioManager?.ringerMode = mode } }
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = icon,
                        contentDescription = null,
                        tint = if (idx == selectedIdx) Color.White else Color.White.copy(alpha = 0.65f),
                        modifier = Modifier.size(20.dp),
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ColorOSRoundTile(
    tile: TileViewModel,
    tileSize: Dp,
    glassParams: PrismGlassParams?,
    regionGlassShader: String?,
    cardSurfaceShader: String?,
    activeAccent: Color,
    showLabel: Boolean,
    modifier: Modifier = Modifier,
) {
    val state by produceState(tile.currentState, tile) {
        tile.state.collect { value = it }
    }
    val isActive = state.state == Tile.STATE_ACTIVE
    val isUnavailable = state.state == Tile.STATE_UNAVAILABLE

    val bgTint by animateColorAsState(
        targetValue = when {
            isActive -> activeAccent.copy(alpha = 0.44f)
            isUnavailable -> Color.White.copy(alpha = 0.05f)
            else -> Color.White.copy(alpha = 0.10f)
        },
        animationSpec = tween(160),
        label = "ColorOSRoundTint",
    )

    Column(
        modifier = modifier,
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Box(
            modifier = Modifier
                .size(tileSize)
                .cosSpringPress(0.92f)
                .prismThemeSurfaceGlass(
                    params = glassParams,
                    customAgslSource = regionGlassShader,
                    cornerRadiusOverrideDp = tileSize.value * 0.5f,
                )
                .clip(CircleShape)
                .background(bgTint, CircleShape)
                .prismThemeCardShader(
                    agslSource = cardSurfaceShader,
                    cornerRadiusDp = tileSize.value * 0.5f,
                    pressAmount = if (isActive) 1f else 0f,
                    accentColor = activeAccent,
                )
                .combinedClickable(
                    enabled = !isUnavailable,
                    onClick = { tile.mainClick(tile.expandable) },
                    onLongClick = { tile.settingsClick(tile.expandable) },
                ),
            contentAlignment = Alignment.Center,
        ) {
            PrismTileIcon(
                state = state,
                tint = if (isUnavailable) Color.White.copy(alpha = 0.35f) else Color.White,
                size = 24.dp,
            )
        }
        if (showLabel) {
            Text(
                text = state.label?.toString().orEmpty(),
                color = Color.White.copy(alpha = if (isUnavailable) 0.45f else 0.90f),
                fontSize = 11.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                textAlign = TextAlign.Center,
            )
        }
    }
}

/**
 * Zero-dependency vector glyphs built with core Compose `ImageVector.Builder`,
 * avoiding any reliance on `material-icons-extended` in SystemUI's Soong graph.
 */
private object PrismIcons {
    private fun strokeIcon(
        name: String,
        block: ImageVector.Builder.() -> Unit,
    ): ImageVector = ImageVector.Builder(
        name = name,
        defaultWidth = 24.dp,
        defaultHeight = 24.dp,
        viewportWidth = 24f,
        viewportHeight = 24f,
    ).apply(block).build()

    val ExpandMore: ImageVector by lazy {
        strokeIcon("ExpandMore") {
            path(
                stroke = SolidColor(Color.White),
                strokeLineWidth = 2.2f,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round,
            ) {
                moveTo(6f, 9f)
                lineTo(12f, 15f)
                lineTo(18f, 9f)
            }
        }
    }

    val ExpandLess: ImageVector by lazy {
        strokeIcon("ExpandLess") {
            path(
                stroke = SolidColor(Color.White),
                strokeLineWidth = 2.2f,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round,
            ) {
                moveTo(6f, 15f)
                lineTo(12f, 9f)
                lineTo(18f, 15f)
            }
        }
    }

    val PowerSettingsNew: ImageVector by lazy {
        strokeIcon("PowerSettingsNew") {
            path(
                stroke = SolidColor(Color.White),
                strokeLineWidth = 2.2f,
                strokeLineCap = StrokeCap.Round,
            ) {
                moveTo(12f, 3f)
                lineTo(12f, 11f)
                moveTo(7.05f, 6.05f)
                arcTo(7.5f, 7.5f, 0f, true, false, 16.95f, 6.05f)
            }
        }
    }

    val Edit: ImageVector by lazy {
        strokeIcon("Edit") {
            path(
                stroke = SolidColor(Color.White),
                strokeLineWidth = 2f,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round,
            ) {
                moveTo(4f, 20f)
                lineTo(8.5f, 19f)
                lineTo(19f, 8.5f)
                lineTo(15.5f, 5f)
                lineTo(5f, 15.5f)
                close()
            }
        }
    }

    val Settings: ImageVector by lazy {
        strokeIcon("Settings") {
            path(
                stroke = SolidColor(Color.White),
                strokeLineWidth = 2f,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round,
            ) {
                moveTo(12f, 8.5f)
                arcTo(3.5f, 3.5f, 0f, true, false, 12.01f, 8.5f)
                moveTo(12f, 3f)
                lineTo(12f, 5f)
                moveTo(12f, 19f)
                lineTo(12f, 21f)
                moveTo(3f, 12f)
                lineTo(5f, 12f)
                moveTo(19f, 12f)
                lineTo(21f, 12f)
                moveTo(5.6f, 5.6f)
                lineTo(7.1f, 7.1f)
                moveTo(16.9f, 16.9f)
                lineTo(18.4f, 18.4f)
                moveTo(18.4f, 5.6f)
                lineTo(16.9f, 7.1f)
                moveTo(7.1f, 16.9f)
                lineTo(5.6f, 18.4f)
            }
        }
    }

    val BrightnessLow: ImageVector by lazy {
        strokeIcon("BrightnessLow") {
            path(
                stroke = SolidColor(Color.White),
                strokeLineWidth = 2f,
                strokeLineCap = StrokeCap.Round,
            ) {
                moveTo(12f, 8f)
                arcTo(4f, 4f, 0f, true, false, 12.01f, 8f)
            }
        }
    }

    val BrightnessMedium: ImageVector by lazy {
        strokeIcon("BrightnessMedium") {
            path(
                stroke = SolidColor(Color.White),
                strokeLineWidth = 2f,
                strokeLineCap = StrokeCap.Round,
            ) {
                moveTo(12f, 8f)
                arcTo(4f, 4f, 0f, true, false, 12.01f, 8f)
                moveTo(12f, 3f)
                lineTo(12f, 5f)
                moveTo(12f, 19f)
                lineTo(12f, 21f)
                moveTo(3f, 12f)
                lineTo(5f, 12f)
                moveTo(19f, 12f)
                lineTo(21f, 12f)
            }
        }
    }

    val BrightnessHigh: ImageVector by lazy {
        strokeIcon("BrightnessHigh") {
            path(
                stroke = SolidColor(Color.White),
                strokeLineWidth = 2f,
                strokeLineCap = StrokeCap.Round,
            ) {
                moveTo(12f, 7.5f)
                arcTo(4.5f, 4.5f, 0f, true, false, 12.01f, 7.5f)
                moveTo(12f, 2.5f)
                lineTo(12f, 4.5f)
                moveTo(12f, 19.5f)
                lineTo(12f, 21.5f)
                moveTo(2.5f, 12f)
                lineTo(4.5f, 12f)
                moveTo(19.5f, 12f)
                lineTo(21.5f, 12f)
                moveTo(5.3f, 5.3f)
                lineTo(6.8f, 6.8f)
                moveTo(17.2f, 17.2f)
                lineTo(18.7f, 18.7f)
                moveTo(18.7f, 5.3f)
                lineTo(17.2f, 6.8f)
                moveTo(6.8f, 17.2f)
                lineTo(5.3f, 18.7f)
            }
        }
    }

    val BrightnessAuto: ImageVector by lazy {
        strokeIcon("BrightnessAuto") {
            path(
                stroke = SolidColor(Color.White),
                strokeLineWidth = 2f,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round,
            ) {
                moveTo(9f, 16f)
                lineTo(12f, 8f)
                lineTo(15f, 16f)
                moveTo(10f, 13.5f)
                lineTo(14f, 13.5f)
                moveTo(12f, 3f)
                arcTo(9f, 9f, 0f, true, false, 12.01f, 3f)
            }
        }
    }

    val VolumeOff: ImageVector by lazy {
        strokeIcon("VolumeOff") {
            path(
                stroke = SolidColor(Color.White),
                strokeLineWidth = 2f,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round,
            ) {
                moveTo(4f, 9.5f)
                lineTo(8f, 9.5f)
                lineTo(12.5f, 5.5f)
                lineTo(12.5f, 18.5f)
                lineTo(8f, 14.5f)
                lineTo(4f, 14.5f)
                close()
                moveTo(16f, 9f)
                lineTo(21f, 15f)
                moveTo(21f, 9f)
                lineTo(16f, 15f)
            }
        }
    }

    val VolumeDown: ImageVector by lazy {
        strokeIcon("VolumeDown") {
            path(
                stroke = SolidColor(Color.White),
                strokeLineWidth = 2f,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round,
            ) {
                moveTo(4f, 9.5f)
                lineTo(8f, 9.5f)
                lineTo(12.5f, 5.5f)
                lineTo(12.5f, 18.5f)
                lineTo(8f, 14.5f)
                lineTo(4f, 14.5f)
                close()
                moveTo(16f, 9f)
                quadTo(18.5f, 12f, 16f, 15f)
            }
        }
    }

    val VolumeUp: ImageVector by lazy {
        strokeIcon("VolumeUp") {
            path(
                stroke = SolidColor(Color.White),
                strokeLineWidth = 2f,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round,
            ) {
                moveTo(4f, 9.5f)
                lineTo(8f, 9.5f)
                lineTo(12.5f, 5.5f)
                lineTo(12.5f, 18.5f)
                lineTo(8f, 14.5f)
                lineTo(4f, 14.5f)
                close()
                moveTo(15.5f, 9f)
                quadTo(17.8f, 12f, 15.5f, 15f)
                moveTo(18.5f, 6.5f)
                quadTo(22f, 12f, 18.5f, 17.5f)
            }
        }
    }

    val MusicNote: ImageVector by lazy {
        strokeIcon("MusicNote") {
            path(
                stroke = SolidColor(Color.White),
                strokeLineWidth = 2f,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round,
            ) {
                moveTo(10f, 17f)
                lineTo(10f, 6f)
                lineTo(18f, 4.5f)
                lineTo(18f, 15f)
                moveTo(7.5f, 17f)
                arcTo(2.5f, 2.5f, 0f, true, false, 7.51f, 17f)
                moveTo(15.5f, 15f)
                arcTo(2.5f, 2.5f, 0f, true, false, 15.51f, 15f)
            }
        }
    }

    val DevicesOther: ImageVector by lazy {
        strokeIcon("DevicesOther") {
            path(
                stroke = SolidColor(Color.White),
                strokeLineWidth = 2f,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round,
            ) {
                moveTo(4f, 6f)
                lineTo(18f, 6f)
                moveTo(4f, 6f)
                lineTo(4f, 17f)
                lineTo(11f, 17f)
                moveTo(15f, 10f)
                lineTo(20f, 10f)
                lineTo(20f, 18f)
                lineTo(15f, 18f)
                close()
            }
        }
    }

    val NotificationsActive: ImageVector by lazy {
        strokeIcon("NotificationsActive") {
            path(
                stroke = SolidColor(Color.White),
                strokeLineWidth = 2f,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round,
            ) {
                moveTo(12f, 4f)
                curveTo(8.5f, 4f, 7f, 6.5f, 7f, 10f)
                lineTo(7f, 14f)
                lineTo(5f, 16.5f)
                lineTo(19f, 16.5f)
                lineTo(17f, 14f)
                lineTo(17f, 10f)
                curveTo(17f, 6.5f, 15.5f, 4f, 12f, 4f)
                moveTo(10f, 19.5f)
                quadTo(12f, 21f, 14f, 19.5f)
            }
        }
    }

    val Vibration: ImageVector by lazy {
        strokeIcon("Vibration") {
            path(
                stroke = SolidColor(Color.White),
                strokeLineWidth = 2f,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round,
            ) {
                moveTo(8f, 5f)
                lineTo(16f, 5f)
                lineTo(16f, 19f)
                lineTo(8f, 19f)
                close()
                moveTo(4.5f, 8f)
                lineTo(4.5f, 16f)
                moveTo(19.5f, 8f)
                lineTo(19.5f, 16f)
            }
        }
    }

    val NotificationsOff: ImageVector by lazy {
        strokeIcon("NotificationsOff") {
            path(
                stroke = SolidColor(Color.White),
                strokeLineWidth = 2f,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round,
            ) {
                moveTo(12f, 4f)
                curveTo(8.5f, 4f, 7f, 6.5f, 7f, 10f)
                lineTo(7f, 14f)
                lineTo(5f, 16.5f)
                lineTo(19f, 16.5f)
                lineTo(17f, 14f)
                lineTo(17f, 10f)
                curveTo(17f, 6.5f, 15.5f, 4f, 12f, 4f)
                moveTo(4f, 4f)
                lineTo(20f, 20f)
            }
        }
    }
}
