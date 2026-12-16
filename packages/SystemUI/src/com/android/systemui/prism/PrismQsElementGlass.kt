// SPDX-License-Identifier: Apache-2.0
/*
 * ROM-native single-pass HyperLight & Kyant0 Region Glass for SystemUI Compose & Views:
 *   - ZERO per-element SurfaceControls (uses native HWUI BackgroundBlurDrawable + SkiaRenderEngine
 *     single-pass BlurRegion post-process, taking 1 backdrop snapshot per frame across all elements).
 *   - Supports dual styles: Kyant0 optical liquid glass ("kyant") and HyperLight soft/liquid glass
 *     ("hyperlight") with Adreno-safe pow() guards (no NaN on zero dot products).
 *   - Exact sibling-plate occlusion clipping (`LocalSystemUiGlassOccluder`) so QS liquid glass
 *     under the Notification Center background plate stays 100% hidden when covered, flat-clips
 *     cleanly along the plate edge as it emerges, and reliably restores on every re-expansion.
 */
package com.android.systemui.prism

import android.content.res.Configuration
import android.graphics.Color as AndroidColor
import android.graphics.Path as AndroidPath
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.RuntimeShader
import android.os.IBinder
import android.util.Log
import android.view.SurfaceControl
import android.view.View
import android.view.ViewTreeObserver
import androidx.compose.foundation.shape.CornerBasedShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Rect as ComposeRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.dp
import com.android.internal.graphics.drawable.BackgroundBlurDrawable
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.WeakHashMap
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Visibility, alpha, clip-aperture, and sibling-plate occlusion hooks provided by SystemUI
 * containers (`ShadeScene`, `QuickSettingsScene`, `QSFragmentCompose`) so `BackgroundBlurDrawable`
 * regions stay strictly clipped against the Notification Center background plate and reliably
 * restore when revealed again.
 */
val LocalSystemUiGlassVisible = compositionLocalOf { true }
val LocalSystemUiGlassAlpha = compositionLocalOf<() -> Float> { { 1f } }
val LocalSystemUiGlassClipBounds = compositionLocalOf<() -> ComposeRect?> { { null } }
val LocalSystemUiGlassOccluder = compositionLocalOf<() -> ComposeRect?> { { null } }

private const val REGION_GLASS_MAGIC = 170184.0f

// Single-pass dual-style (Kyant0 + HyperLight) AGSL shader executed by SkiaRenderEngine
// for every BlurRegion on the window, sharing ONE backdrop snapshot & ONE downsampled blur pass.
internal val PRISM_REGION_GLASS_SHADER = """
    uniform shader inLayer;
    uniform float4 regionRect;  // (left, top, width, height) written per-region by SkiaRenderEngine
    uniform float4 regionMeta;  // (cornerRadiusPx, alpha, blurRadiusPx, styleMode: 0=kyant, 1=hyperlight)
    uniform float4 optics;      // (refractionAmountPx NEGATIVE, refractionHeightPx, depthEffect, chromatic)
    uniform float4 lightSat;    // (cos(angle), sin(angle), saturation, brightness)
    uniform float4 tintColor;   // (tintR, tintG, tintB, tintA)
    uniform float4 hlCore;      // (softGlow, reflection, directionalLight, burn)
    uniform float4 hlBorder;    // (edgeHighlight, borderThicknessPx, dynamicBorder, innerTintA)
    uniform float4 innerTint;   // (innerR, innerG, innerB, innerA)
    uniform float4 misc;        // (darkMode 0/1, normalWidthPx, bloomWidthPx, blendStrength)
    uniform float4 reserved;    // future: touch glow / optical margin

    float sdRoundedRect(float2 coord, float2 halfSize, float radius) {
        float2 cornerCoord = abs(coord) - (halfSize - float2(radius));
        float outside = length(max(cornerCoord, 0.0)) - radius;
        float inside = min(max(cornerCoord.x, cornerCoord.y), 0.0);
        return outside + inside;
    }

    float2 gradSdRoundedRect(float2 coord, float2 halfSize, float radius) {
        float2 cornerCoord = abs(coord) - (halfSize - float2(radius));
        float2 sgn = float2(coord.x >= 0.0 ? 1.0 : -1.0, coord.y >= 0.0 ? 1.0 : -1.0);
        if (cornerCoord.x >= 0.0 || cornerCoord.y >= 0.0) {
            float2 clamped = max(cornerCoord, 0.0);
            float len = length(clamped);
            return sgn * (len > 0.0001 ? (clamped / len) : float2(0.0, 1.0));
        } else {
            float t = smoothstep(-2.5, 2.5, cornerCoord.x - cornerCoord.y);
            float2 g = float2(t, 1.0 - t);
            float len = length(g);
            return sgn * (len > 0.0001 ? (g / len) : float2(0.7071, 0.7071));
        }
    }

    float circleMap(float x) {
        float c = clamp(x, 0.0, 0.9995);
        return 1.0 - sqrt(1.0 - c * c);
    }

    float3 blendOverlay(float3 b, float3 s) {
        return float3(
            b.r < 0.5 ? 2.0 * b.r * s.r : 1.0 - 2.0 * (1.0 - b.r) * (1.0 - s.r),
            b.g < 0.5 ? 2.0 * b.g * s.g : 1.0 - 2.0 * (1.0 - b.g) * (1.0 - s.g),
            b.b < 0.5 ? 2.0 * b.b * s.b : 1.0 - 2.0 * (1.0 - b.b) * (1.0 - s.b));
    }

    float3 blendColorDodge(float3 b, float3 s) {
        return float3(
            b.r <= 0.0 ? 0.0 : (s.r >= 1.0 ? 1.0 : min(1.0, b.r / (1.0 - s.r))),
            b.g <= 0.0 ? 0.0 : (s.g >= 1.0 ? 1.0 : min(1.0, b.g / (1.0 - s.g))),
            b.b <= 0.0 ? 0.0 : (s.b >= 1.0 ? 1.0 : min(1.0, b.b / (1.0 - s.b))));
    }

    float3 blendColorBurn(float3 b, float3 s) {
        return float3(
            b.r >= 1.0 ? 1.0 : (s.r <= 0.0 ? 0.0 : 1.0 - min(1.0, (1.0 - b.r) / s.r)),
            b.g >= 1.0 ? 1.0 : (s.g <= 0.0 ? 0.0 : 1.0 - min(1.0, (1.0 - b.g) / s.g)),
            b.b >= 1.0 ? 1.0 : (s.b <= 0.0 ? 0.0 : 1.0 - min(1.0, (1.0 - b.b) / s.b)));
    }

    float3 applyBlendLayer(float3 base, float4 color, int mode) {
        float3 blended = color.rgb;
        if (mode == 1) blended = blendOverlay(base, color.rgb);
        else if (mode == 2) blended = blendColorDodge(base, color.rgb);
        else if (mode == 3) blended = blendColorBurn(base, color.rgb);
        return mix(base, blended, color.a);
    }

    float3 hyperLightPalette(float3 base, float darkMode, float strength) {
        float3 c = base;
        if (darkMode >= 0.5) {
            c = applyBlendLayer(c, float4(0.80, 0.80, 0.80, 0.78 * strength), 3);
            c = applyBlendLayer(c, float4(0.322, 0.322, 0.322, 0.18 * strength), 0);
        } else {
            c = applyBlendLayer(c, float4(0.455, 0.455, 0.455, 0.90 * strength), 1);
            c = applyBlendLayer(c, float4(0.322, 0.322, 0.322, 0.60 * strength), 2);
            c = applyBlendLayer(c, float4(0.82, 0.82, 0.82, 0.20 * strength), 0);
        }
        return c;
    }

    half4 main(float2 coord) {
        float2 origin = regionRect.xy;
        float2 size = max(regionRect.zw, float2(2.0));
        float2 halfSize = max(size * 0.5, float2(1.0));
        float styleMode = regionMeta.w;

        float refractionAmount = optics.x;
        float refractionHeight = clamp(optics.y, 4.0, min(halfSize.x, halfSize.y) * 0.92);
        float depthEffect = clamp(optics.z, 0.0, 1.0);
        float chromatic = clamp(optics.w, 0.0, 1.0);

        float2 lightNormal = normalize(lightSat.xy);
        float saturation = lightSat.z;
        float brightness = lightSat.w;

        float2 localCoord = coord - origin;
        float2 centeredCoord = localCoord - halfSize;
        // Per-corner radii (TL, TR, BR, BL) packed in reserved by SkiaRenderEngine;
        // fall back to regionMeta.x when all four are zero.
        float hasPerCorner = reserved.x + reserved.y + reserved.z + reserved.w;
        float quadRadius = hasPerCorner > 0.01
            ? (centeredCoord.x < 0.0
                ? (centeredCoord.y < 0.0 ? reserved.x : reserved.w)
                : (centeredCoord.y < 0.0 ? reserved.y : reserved.z))
            : regionMeta.x;
        float radius = clamp(quadRadius, 0.0, min(halfSize.x, halfSize.y));
        float sd = sdRoundedRect(centeredCoord, halfSize, radius);
        float gradRadius = clamp(max(radius * 1.5, refractionHeight), 1.0, min(halfSize.x, halfSize.y));
        float2 sdGrad = gradSdRoundedRect(centeredCoord, halfSize, gradRadius);
        float insideDist = max(-sd, 0.0);

        float2 sampleCoord = coord;
        float displacement = 0.0;
        float2 radial = length(centeredCoord) > 0.001
            ? (centeredCoord / length(centeredCoord)) : float2(0.0, -1.0);
        float2 rawGrad = sdGrad + depthEffect * radial;
        float2 refractionGrad = length(rawGrad) > 0.0001 ? normalize(rawGrad) : sdGrad;
        if (-sd < refractionHeight && abs(refractionAmount) >= 0.1) {
            displacement = circleMap(1.0 - insideDist / refractionHeight) * refractionAmount;
            sampleCoord = coord + displacement * refractionGrad;
        }

        half4 backdrop;
        if (chromatic > 0.002 && abs(displacement) > 0.25) {
            float dispersionIntensity = chromatic
                * ((centeredCoord.x * centeredCoord.y) / max(halfSize.x * halfSize.y, 1.0));
            float2 disp = displacement * refractionGrad * dispersionIntensity;
            half4 red    = inLayer.eval(sampleCoord + disp);
            half4 orange = inLayer.eval(sampleCoord + disp * (2.0 / 3.0));
            half4 yellow = inLayer.eval(sampleCoord + disp * (1.0 / 3.0));
            half4 green  = inLayer.eval(sampleCoord);
            half4 cyan   = inLayer.eval(sampleCoord - disp * (1.0 / 3.0));
            half4 blue   = inLayer.eval(sampleCoord - disp * (2.0 / 3.0));
            half4 purple = inLayer.eval(sampleCoord - disp);
            backdrop = half4(0.0);
            backdrop.r = (red.r + orange.r + yellow.r) / half(3.5) + purple.r / half(7.0);
            backdrop.g = orange.g / half(7.0) + (yellow.g + green.g + cyan.g) / half(3.5);
            backdrop.b = (cyan.b + blue.b + purple.b) / half(3.0);
            backdrop.a = (red.a + orange.a + yellow.a + green.a + cyan.a + blue.a + purple.a) / half(7.0);
        } else {
            backdrop = inLayer.eval(sampleCoord);
        }

        float3 color = float3(backdrop.rgb);
        color = mix(float3(dot(color, float3(0.213, 0.715, 0.072))), color, saturation);

        float darkMode = misc.x;
        float normalWidth = max(misc.y, 1.0);
        float bloomWidth = max(misc.z, 0.8);
        float blendStrength = clamp(misc.w, 0.0, 1.0);
        float dynamicBorder = hlBorder.z;
        float edgeHighlight = clamp(hlBorder.x, 0.0, 1.0);

        if (styleMode >= 0.5) {
            color = hyperLightPalette(color, darkMode, blendStrength);
            color = clamp(color * brightness, float3(0.0), float3(1.0));

            float2 normPos = centeredCoord / max(halfSize, float2(1.0));
            float radialGlow = clamp(1.0 - length(normPos * float2(0.85, 1.0)) * 0.72, 0.0, 1.0);
            color += float3(0.10 * hlCore.x * radialGlow);

            float sheen = clamp(dot(normPos, -lightNormal) * 0.5 + 0.5, 0.0, 1.0);
            color += float3(0.10 * hlCore.y * smoothstep(0.25, 1.0, sheen));

            color = mix(color, float3(tintColor.rgb), clamp(tintColor.a, 0.0, 1.0));
            float centerMask = clamp(1.0 - length(normPos), 0.0, 1.0);
            color = mix(color, float3(innerTint.rgb),
                        clamp(innerTint.a, 0.0, 1.0) * (0.35 + 0.65 * centerMask));

            float burn = clamp(hlCore.w, 0.0, 1.0);
            color = clamp(color + burn * 0.35 * smoothstep(0.38, 1.0, color),
                          float3(0.0), float3(1.0));

            float2 light2 = dynamicBorder >= 0.5
                ? float2(lightNormal.x * 0.85 - lightNormal.y * 0.53,
                         lightNormal.x * 0.53 + lightNormal.y * 0.85)
                : float2(0.47, 0.88);
            float rim = 1.0 - smoothstep(0.0, normalWidth * 1.35, insideDist);
            float bloom = 1.0 - smoothstep(0.0, max(bloomWidth * 4.0, normalWidth * 1.8), insideDist);
            float d1 = max(dot(sdGrad, lightNormal), 0.0);
            float d2 = max(dot(sdGrad, light2), 0.0);
            float lobe1 = (d1 > 0.0001 ? pow(d1, 1.2) : 0.0) * 0.60;
            float lobe2 = (d2 > 0.0001 ? pow(d2, 1.6) : 0.0) * 0.35;
            float rimIntensity = clamp(hlCore.z, 0.0, 1.0)
                * (rim * (lobe1 + lobe2) + bloom * 0.05);
            color += float3(rimIntensity);
            color += float3(reserved.x * 0.02 * rim);
        } else {
            color = mix(color, float3(tintColor.rgb), clamp(tintColor.a, 0.0, 1.0));
            float rim = 1.0 - smoothstep(0.0, max(normalWidth * 1.9, 2.0), insideDist);
            float lobe = abs(dot(sdGrad, lightNormal));
            color += float3(edgeHighlight * lobe * rim * 0.72);
        }

        color = clamp(color, float3(0.0), float3(1.0));
        return half4(half3(color), half(1.0));
    }
""".trimIndent()

// Foreground luminous specular border (drawn crisp on top of content with BlendMode.Plus).
private val KYANT_HIGHLIGHT_BORDER_SHADER = """
    uniform float2 size;
    uniform float radius;
    uniform float angle;
    uniform float intensityScale;
    uniform float dynamicBorder;

    float2 gradSdRoundedRect(float2 coord, float2 halfSize, float r) {
        float2 cornerCoord = abs(coord) - (halfSize - float2(r));
        float2 sgn = float2(coord.x >= 0.0 ? 1.0 : -1.0, coord.y >= 0.0 ? 1.0 : -1.0);
        if (cornerCoord.x >= 0.0 || cornerCoord.y >= 0.0) {
            float2 clamped = max(cornerCoord, 0.0);
            float len = length(clamped);
            return sgn * (len > 0.0001 ? (clamped / len) : float2(0.0, 1.0));
        } else {
            float gradX = step(cornerCoord.y, cornerCoord.x);
            return sgn * float2(gradX, 1.0 - gradX);
        }
    }

    half4 main(float2 coord) {
        float2 halfSize = max(size * 0.5, float2(1.0));
        float2 centeredCoord = coord - halfSize;
        float gradRadius = min(radius * 1.5, min(halfSize.x, halfSize.y));
        float2 grad = gradSdRoundedRect(centeredCoord, halfSize, gradRadius);
        float2 normal = float2(cos(angle), sin(angle));
        float angular = dynamicBorder >= 0.5 ? abs(dot(grad, normal)) : 0.72;
        float intensity = angular * intensityScale;
        return half4(1.0, 1.0, 1.0, 1.0) * half(clamp(intensity, 0.0, 1.0));
    }
""".trimIndent()

/**
 * Registers the single-pass Region Glass shader ONCE on a host window's [SurfaceControl].
 * Zero child SurfaceControls are created; SkiaRenderEngine executes the shader once per
 * active HWUI [BackgroundBlurDrawable] region from a single backdrop snapshot.
 */
internal object PrismWindowRegionGlass {
    private const val TAG = "PrismWindowRegionGlass"
    @Volatile private var sharedToken: IBinder? = null
    private val customTokens = LinkedHashMap<String, IBinder>()
    private val failedShaderHashes = HashSet<String>()
    private val attachedStamps = WeakHashMap<SurfaceControl, Long>()
    private val autoSyncHolders = WeakHashMap<View, AutoSyncHolder>()

    private class AutoSyncHolder(
        val preDraw: ViewTreeObserver.OnPreDrawListener,
        val attach: View.OnAttachStateChangeListener,
    )

    private fun sha256Hex(source: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(source.toByteArray(Charsets.UTF_8))
        val sb = StringBuilder(digest.size * 2)
        for (b in digest) {
            sb.append(String.format("%02x", b))
        }
        return sb.toString()
    }

    private fun ensureToken(customAgslSource: String? = null): IBinder? {
        val trimmed = customAgslSource?.trim()
        if (!trimmed.isNullOrEmpty() && trimmed.length <= 32 * 1024 && trimmed.contains("main(")) {
            val hash = sha256Hex(trimmed)
            synchronized(this) {
                customTokens[hash]?.let { return it }
                if (!failedShaderHashes.contains(hash)) {
                    val registered = runCatching {
                        SurfaceControl.registerShader("PrismThemeGlass_${hash.take(12)}", trimmed)
                    }.onFailure {
                        Log.w(TAG, "Theme AGSL shader registration failed (falling back to built-in)", it)
                    }.getOrNull()
                    if (registered != null) {
                        if (customTokens.size >= 8) {
                            val oldest = customTokens.keys.firstOrNull()
                            if (oldest != null) customTokens.remove(oldest)
                        }
                        customTokens[hash] = registered
                        return registered
                    } else {
                        failedShaderHashes.add(hash)
                    }
                }
            }
        }
        sharedToken?.let { return it }
        synchronized(this) {
            sharedToken?.let { return it }
            return runCatching {
                SurfaceControl.registerShader("PrismRegionGlass", PRISM_REGION_GLASS_SHADER)
            }.onFailure {
                Log.e(TAG, "Failed to register PrismRegionGlass AGSL shader", it)
            }.getOrNull()?.also { sharedToken = it }
        }
    }

    /**
     * Ensures standalone Dialog windows (Volume Dialog, Power Menu, etc.) bind the Region Glass
     * shader as soon as their `ViewRootImpl.surfaceControl` becomes valid on the first pre-draw,
     * and keeps it updated on config/theme changes.
     */
    fun attachAutoSync(hostView: View, paramsProvider: () -> PrismGlassParams?) {
        synchronized(autoSyncHolders) {
            if (autoSyncHolders.containsKey(hostView)) {
                val params = paramsProvider()
                if (params != null) syncWindow(hostView, params) else clearWindow(hostView)
                return
            }
            val preDraw = ViewTreeObserver.OnPreDrawListener {
                val p = paramsProvider()
                if (p != null) {
                    syncWindow(hostView, p)
                } else if (isBound(hostView)) {
                    clearWindow(hostView)
                }
                true
            }
            val attach = object : View.OnAttachStateChangeListener {
                override fun onViewAttachedToWindow(v: View) {
                    val p = paramsProvider()
                    if (p != null) syncWindow(v, p)
                    runCatching {
                        if (v.viewTreeObserver.isAlive) {
                            v.viewTreeObserver.removeOnPreDrawListener(preDraw)
                            v.viewTreeObserver.addOnPreDrawListener(preDraw)
                        }
                    }
                }

                override fun onViewDetachedFromWindow(v: View) {
                    runCatching {
                        if (v.viewTreeObserver.isAlive) {
                            v.viewTreeObserver.removeOnPreDrawListener(preDraw)
                        }
                    }
                    v.removeOnAttachStateChangeListener(this)
                    synchronized(autoSyncHolders) { autoSyncHolders.remove(v) }
                }
            }
            autoSyncHolders[hostView] = AutoSyncHolder(preDraw, attach)
            hostView.addOnAttachStateChangeListener(attach)
            if (hostView.isAttachedToWindow) {
                runCatching {
                    if (hostView.viewTreeObserver.isAlive) {
                        hostView.viewTreeObserver.removeOnPreDrawListener(preDraw)
                        hostView.viewTreeObserver.addOnPreDrawListener(preDraw)
                    }
                }
                val p = paramsProvider()
                if (p != null) syncWindow(hostView, p)
            }
        }
    }

    fun syncWindow(hostView: View, params: PrismGlassParams, customAgslSource: String? = null) {
        if (!hostView.isAttachedToWindow) return
        val windowSc = hostView.viewRootImpl?.surfaceControl ?: return
        if (!windowSc.isValid) return
        val density = hostView.resources.displayMetrics.density
        val darkMode = (hostView.context.resources.configuration.uiMode
            and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
        val shaderStamp = customAgslSource?.hashCode()?.toLong() ?: 0L
        val stamp = 31L * (31L * params.hashCode() + shaderStamp) +
            (density * 100f).roundToInt() + (if (darkMode) 7L else 0L)
        synchronized(attachedStamps) {
            if (attachedStamps[windowSc] == stamp) return
        }
        val token = ensureToken(customAgslSource) ?: return
        val uniforms = buildRegionUniforms(params, density, darkMode)
        runCatching {
            SurfaceControl.Transaction().use { tx ->
                tx.setPostProcess(
                    windowSc,
                    token,
                    uniforms,
                    SurfaceControl.Transaction.SAMPLE_BEHIND,
                ).apply()
            }
            synchronized(attachedStamps) { attachedStamps[windowSc] = stamp }
        }.onFailure {
            Log.w(TAG, "Failed to bind PrismRegionGlass on window SurfaceControl", it)
        }
    }

    fun isBound(hostView: View): Boolean {
        val windowSc = hostView.viewRootImpl?.surfaceControl ?: return false
        synchronized(attachedStamps) { return attachedStamps.containsKey(windowSc) }
    }

    fun clearWindow(hostView: View) {
        val windowSc = hostView.viewRootImpl?.surfaceControl ?: return
        synchronized(attachedStamps) { attachedStamps.remove(windowSc) }
        runCatching {
            SurfaceControl.Transaction().use { tx ->
                tx.setPostProcess(
                    windowSc,
                    null,
                    null,
                    SurfaceControl.Transaction.SAMPLE_BEHIND,
                ).apply()
            }
        }.onFailure {
            Log.w(TAG, "Failed to clear PrismRegionGlass post-process", it)
        }
    }

    internal fun buildRegionUniforms(
        params: PrismGlassParams,
        density: Float,
        darkMode: Boolean,
    ): ByteArray {
        val isHl = params.isHyperLight
        val refractionHeightPx = (params.refractionHeightDp * density)
            .coerceIn(6f * density, 64f * density)
        val refractionAmountPx = -(48f * density * params.refraction)
            .coerceIn(0f, 64f * density)
        val angleRad = Math.toRadians(params.lightAngleDeg.toDouble())
        val baseTint = params.tint
        val tintAlpha = if (baseTint == null) {
            if (isHl) 0f else 0.05f
        } else {
            (AndroidColor.alpha(baseTint) / 255f).coerceIn(0f, 0.45f)
        }
        val tintR = if (baseTint == null) 1f else AndroidColor.red(baseTint) / 255f
        val tintG = if (baseTint == null) 1f else AndroidColor.green(baseTint) / 255f
        val tintB = if (baseTint == null) 1f else AndroidColor.blue(baseTint) / 255f
        val inner = if (isHl) params.innerTint else null
        val innerAlpha = if (inner == null) 0f else
            (AndroidColor.alpha(inner) / 255f).coerceIn(0f, 1f)
        val innerR = if (inner == null) 1f else AndroidColor.red(inner) / 255f
        val innerG = if (inner == null) 1f else AndroidColor.green(inner) / 255f
        val innerB = if (inner == null) 1f else AndroidColor.blue(inner) / 255f

        return ByteBuffer.allocate(160).order(ByteOrder.nativeOrder())
            .putFloat(REGION_GLASS_MAGIC)
            .putFloat(0f)
            .putFloat(0f)
            .putFloat(0f)
            .putFloat(0f)
            .putFloat(1f)
            .putFloat(0f)
            .putFloat(if (isHl) 1f else 0f)
            .putFloat(refractionAmountPx)
            .putFloat(refractionHeightPx)
            .putFloat(params.depthEffect.coerceIn(0f, 1f))
            .putFloat(params.chromatic.coerceIn(0f, 0.5f))
            .putFloat(cos(angleRad).toFloat())
            .putFloat(sin(angleRad).toFloat())
            .putFloat(params.saturation.coerceIn(0.5f, 2f))
            .putFloat(params.brightness.coerceIn(0.6f, 1.6f))
            .putFloat(tintR)
            .putFloat(tintG)
            .putFloat(tintB)
            .putFloat(tintAlpha)
            .putFloat(params.softGlow.coerceIn(0f, 1f))
            .putFloat(params.reflection.coerceIn(0f, 1f))
            .putFloat(params.directionalLight.coerceIn(0f, 1f))
            .putFloat(params.burn.coerceIn(0f, 1f))
            .putFloat(params.edgeHighlight.coerceIn(0f, 1f))
            .putFloat((if (isHl) params.borderThicknessDp else 0.75f) * density)
            .putFloat(if (params.dynamicBorder) 1f else 0f)
            .putFloat(innerAlpha)
            .putFloat(innerR)
            .putFloat(innerG)
            .putFloat(innerB)
            .putFloat(innerAlpha)
            .putFloat(if (darkMode) 1f else 0f)
            .putFloat((if (isHl) params.borderThicknessDp else 0.75f) * density)
            .putFloat(0.8f * density)
            .putFloat(if (isHl) params.blendStrength.coerceIn(0f, 1f) else 0f)
            .putFloat(0f)
            .putFloat(0f)
            .putFloat(0f)
            .putFloat(0f)
            .array()
    }
}

@Composable
internal fun rememberPrismQsGlassParams(): PrismGlassParams? {
    var params by remember { mutableStateOf(PrismGlassConfig.paramsForQs()) }
    DisposableEffect(Unit) {
        val listener = { params = PrismGlassConfig.paramsForQs() }
        PrismGlassConfig.registerListener(listener)
        onDispose { PrismGlassConfig.unregisterListener(listener) }
    }
    return params
}

@Composable
internal fun rememberPrismVolumeGlassParams(): PrismGlassParams? {
    var params by remember { mutableStateOf(PrismGlassConfig.paramsForVolumePanel()) }
    DisposableEffect(Unit) {
        val listener = { params = PrismGlassConfig.paramsForVolumePanel() }
        PrismGlassConfig.registerListener(listener)
        onDispose { PrismGlassConfig.unregisterListener(listener) }
    }
    return params
}

@Composable
internal fun rememberPrismPowerMenuGlassParams(): PrismGlassParams? {
    var params by remember { mutableStateOf(PrismGlassConfig.paramsForPowerMenu()) }
    DisposableEffect(Unit) {
        val listener = { params = PrismGlassConfig.paramsForPowerMenu() }
        PrismGlassConfig.registerListener(listener)
        onDispose { PrismGlassConfig.unregisterListener(listener) }
    }
    return params
}

/**
 * Pure geometric occlusion solver: intersects [vis] with [aperture] and [hostVis], then subtracts
 * the occluding sibling plate [occluder] (e.g. Notification Center background scrim). Returns the
 * unoccluded window rect, or `null` if completely occluded.
 */
internal fun computeUnoccludedGlassRect(
    vis: ComposeRect,
    aperture: ComposeRect?,
    hostVis: Rect?,
    occluder: ComposeRect?,
): ComposeRect? {
    var effL = vis.left
    var effT = vis.top
    var effR = vis.right
    var effB = vis.bottom

    if (aperture != null) {
        effL = max(effL, aperture.left)
        effT = max(effT, aperture.top)
        effR = min(effR, aperture.right)
        effB = min(effB, aperture.bottom)
    }

    if (hostVis != null && !hostVis.isEmpty) {
        effL = max(effL, hostVis.left.toFloat())
        effT = max(effT, hostVis.top.toFloat())
        effR = min(effR, hostVis.right.toFloat())
        effB = min(effB, hostVis.bottom.toFloat())
    }

    if (effR - effL < 2f || effB - effT < 2f) return null

    if (occluder != null && occluder.width > 4f && occluder.height > 4f) {
        val horizOverlap = min(effR, occluder.right) - max(effL, occluder.left)
        if (horizOverlap > (effR - effL) * 0.25f) {
            val oT = occluder.top
            val oB = occluder.bottom
            if (oT <= effT + 1f && oB >= effB - 1f) {
                // Fully covered behind the notification background plate.
                return null
            } else if (oT > effT && oT < effB && oB >= effB - 1f) {
                // Plate covers the bottom portion -> clip bottom to plate's top edge.
                effB = oT
            } else if (oB > effT && oB < effB && oT <= effT + 1f) {
                // Plate covers the top portion -> clip top to plate's bottom edge.
                effT = oB
            }
        }
    }

    if (effR - effL < 2f || effB - effT < 2f) return null
    return ComposeRect(effL, effT, effR, effB)
}

internal fun Modifier.prismQsElementGlass(shape: Shape): Modifier = composed {
    val params = rememberPrismQsGlassParams() ?: return@composed this
    prismSurfaceGlass(shape = shape, params = params)
}

private fun tintWithAlpha(baseColor: Int?, alphaFraction: Float): Int? {
    if (baseColor == null && alphaFraction <= 0.005f) return null
    val rgb = (baseColor ?: 0xFF121824.toInt()) and 0x00FFFFFF
    val a = (alphaFraction.coerceIn(0f, 0.9f) * 255f).roundToInt().coerceIn(0, 255)
    return (a shl 24) or rgb
}

internal fun PrismSystemTheme.QsPanel.toGlassParams(): PrismGlassParams? {
    if (!surface.useRegionGlass && !renderEngine.useRealSceneGlass) return null
    if (renderEngine.mode == "metro_flat") return null
    return PrismGlassParams(
        enabled = true,
        style = "hyperlight",
        refraction = (renderEngine.refractionAmountDp / 48f).coerceIn(0f, 1.35f),
        refractionHeightDp = renderEngine.refractionHeightDp,
        depthEffect = if (renderEngine.depthEffect) 0.48f else 0f,
        blurRadiusDp = renderEngine.blurRadiusDp,
        chromatic = if (renderEngine.chromaticAberration) 0.14f else 0f,
        saturation = renderEngine.saturation,
        cornerRadiusDp = surface.cardCornerRadiusDp,
        tint = tintWithAlpha(renderEngine.tintColor, renderEngine.tintAlpha),
        directionalLight = renderEngine.directionalLight,
    )
}

internal fun Modifier.prismThemeSurfaceGlass(
    params: PrismGlassParams?,
    customAgslSource: String? = null,
    cornerRadiusOverrideDp: Float? = null,
    shape: Shape = androidx.compose.foundation.shape.RoundedCornerShape(
        (cornerRadiusOverrideDp ?: params?.cornerRadiusDp ?: 20f).dp
    ),
): Modifier = prismSurfaceGlass(
    shape = shape,
    params = params,
    cornerRadiusOverrideDp = cornerRadiusOverrideDp,
    customAgslSource = customAgslSource,
)

internal fun Modifier.prismSurfaceGlass(
    shape: Shape,
    params: PrismGlassParams?,
    cornerRadiusOverrideDp: Float? = null,
    customAgslSource: String? = null,
): Modifier = composed {
    val hostView = LocalView.current
    if (params == null) {
        LaunchedEffect(hostView) { PrismWindowRegionGlass.clearWindow(hostView) }
        return@composed this
    }
    val glassVisible = LocalSystemUiGlassVisible.current
    val alphaProvider = LocalSystemUiGlassAlpha.current
    val clipBoundsProvider = LocalSystemUiGlassClipBounds.current
    val occluderProvider = LocalSystemUiGlassOccluder.current
    val densityObj = LocalDensity.current
    val density = densityObj.density

    var unclippedBounds by remember { mutableStateOf<ComposeRect?>(null) }
    var clippedBounds by remember { mutableStateOf<ComposeRect?>(null) }
    var redrawTick by remember { mutableIntStateOf(0) }

    val drawableHolder = remember(hostView) {
        object {
            var drawable: BackgroundBlurDrawable? = null
            var lastViewRoot: android.view.ViewRootImpl? = null
            fun getOrCreate(): BackgroundBlurDrawable? {
                val vr = hostView.viewRootImpl ?: return null
                if (drawable != null && lastViewRoot === vr) return drawable
                hide()
                return runCatching {
                    vr.createBackgroundBlurDrawable().apply {
                        setColor(AndroidColor.TRANSPARENT)
                        setBlurRadius(0)
                        setVisible(false, false)
                        alpha = 0
                    }
                }.getOrNull()?.also {
                    drawable = it
                    lastViewRoot = vr
                }
            }
            fun hide() {
                drawable?.let {
                    it.setBlurRadius(0)
                    it.setVisible(false, false)
                    it.alpha = 0
                }
            }
        }
    }

    LaunchedEffect(hostView, params, customAgslSource) {
        PrismWindowRegionGlass.syncWindow(hostView, params, customAgslSource)
    }

    LaunchedEffect(glassVisible, drawableHolder) {
        if (!glassVisible) {
            drawableHolder.hide()
        } else {
            redrawTick++
            hostView.invalidate()
        }
    }

    DisposableEffect(drawableHolder) {
        onDispose {
            drawableHolder.hide()
        }
    }

    fun resolveRadiusPx(w: Float, h: Float): Float {
        if (cornerRadiusOverrideDp != null) {
            return min(cornerRadiusOverrideDp * density, min(w, h) * 0.5f)
        }
        if (shape is CornerBasedShape) {
            return shape.topStart.toPx(Size(w, h), densityObj).coerceIn(0f, min(w, h) * 0.5f)
        }
        return min(params.cornerRadiusDp * density, min(w, h) * 0.5f)
    }

    this
        .onGloballyPositioned { coords ->
            if (!coords.isAttached) {
                unclippedBounds = null
                clippedBounds = null
                return@onGloballyPositioned
            }
            val full = coords.boundsInWindow(clipBounds = false)
            val vis = coords.boundsInWindow(clipBounds = true)
            if (unclippedBounds != full || clippedBounds != vis) {
                unclippedBounds = full
                clippedBounds = vis
            }
        }
        .drawWithContent {
            @Suppress("UNUSED_VARIABLE")
            val tick = redrawTick

            val w = size.width
            val h = size.height
            val wInt = w.roundToInt()
            val hInt = h.roundToInt()
            val liveAlpha = if (glassVisible) {
                (alphaProvider() * effectiveViewAlpha(hostView)).coerceIn(0f, 1f)
            } else {
                0f
            }

            var localL = 0
            var localT = 0
            var localR = wInt
            var localB = hInt
            var occluded = false

            val full = unclippedBounds
            val vis = clippedBounds
            if (full != null && vis != null && full.width > 1f && full.height > 1f) {
                val hostVis = Rect()
                val hasHostVis = hostView.getGlobalVisibleRect(hostVis) && !hostVis.isEmpty
                if (!hasHostVis) {
                    occluded = true
                } else {
                    val unoccluded = computeUnoccludedGlassRect(
                        vis = vis,
                        aperture = clipBoundsProvider(),
                        hostVis = hostVis,
                        occluder = occluderProvider(),
                    )
                    if (unoccluded == null) {
                        occluded = true
                    } else {
                        val scaleX = w / full.width
                        val scaleY = h / full.height
                        localL = floor((unoccluded.left - full.left) * scaleX).toInt().coerceIn(0, wInt)
                        localT = floor((unoccluded.top - full.top) * scaleY).toInt().coerceIn(0, hInt)
                        localR = ceil((unoccluded.right - full.left) * scaleX).toInt().coerceIn(localL, wInt)
                        localB = ceil((unoccluded.bottom - full.top) * scaleY).toInt().coerceIn(localT, hInt)
                        if (localR - localL < 2 || localB - localT < 2) {
                            occluded = true
                        }
                    }
                }
            }

            if (!occluded && liveAlpha > 0.02f && w > 4f && h > 4f) {
                val bd = drawableHolder.getOrCreate()
                if (bd != null) {
                    if (!PrismWindowRegionGlass.isBound(hostView)) {
                        PrismWindowRegionGlass.syncWindow(hostView, params, customAgslSource)
                    }
                    val blurPx = (params.blurRadiusDp * density).roundToInt().coerceIn(1, 64)
                    val rPx = resolveRadiusPx(w, h)
                    val tl = if (localT <= 1 && localL <= 1) rPx else 0f
                    val tr = if (localT <= 1 && localR >= wInt - 1) rPx else 0f
                    val bl = if (localB >= hInt - 1 && localL <= 1) rPx else 0f
                    val br = if (localB >= hInt - 1 && localR >= wInt - 1) rPx else 0f
                    val wasHidden = !bd.isVisible || bd.alpha == 0
                    bd.setVisible(true, false)
                    bd.alpha = (liveAlpha * 255f).roundToInt().coerceIn(1, 255)
                    bd.setBlurRadius(blurPx)
                    bd.setCornerRadius(tl, tr, bl, br)
                    bd.setBounds(localL, localT, localR, localB)
                    bd.draw(drawContext.canvas.nativeCanvas)
                    if (wasHidden) {
                        hostView.postInvalidateOnAnimation()
                    }
                }
            } else {
                drawableHolder.hide()
            }
            drawContent()
        }
}

private fun effectiveViewAlpha(view: View): Float {
    if (!view.isShown) return 0f
    var a = view.alpha
    var p = view.parent
    while (p is View && a > 0.01f) {
        if (p.visibility != View.VISIBLE) return 0f
        a *= p.alpha
        p = p.parent
    }
    return a.coerceIn(0f, 1f)
}

/**
 * Optical liquid glass for individual notification cards (`NotificationBackgroundView`).
 */
object PrismNotificationGlass {
    private val borderPaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
        style = android.graphics.Paint.Style.STROKE
        blendMode = android.graphics.BlendMode.PLUS
    }
    private val borderPath = AndroidPath()
    private val borderRect = RectF()
    private val radiiBuf = FloatArray(8)
    private val visRect = Rect()
    private var cachedBorderShader: RuntimeShader? = null

    private class CardHolder(
        var drawable: BackgroundBlurDrawable? = null,
        var viewRoot: android.view.ViewRootImpl? = null,
        var attachListener: View.OnAttachStateChangeListener? = null,
        var preDrawListener: ViewTreeObserver.OnPreDrawListener? = null,
        var activeInDisplayList: Boolean = false,
        var lastAlpha: Float = 0f,
    ) {
        fun hide() {
            activeInDisplayList = false
            lastAlpha = 0f
            drawable?.let {
                it.setBlurRadius(0)
                it.setVisible(false, false)
                it.alpha = 0
            }
        }
    }

    private val cardHolders = WeakHashMap<View, CardHolder>()

    private fun obtainBorderShader(): RuntimeShader? =
        cachedBorderShader ?: runCatching {
            RuntimeShader(KYANT_HIGHLIGHT_BORDER_SHADER).also { cachedBorderShader = it }
        }.getOrNull()

    private fun ensureHolder(view: View): CardHolder {
        return synchronized(cardHolders) {
            cardHolders.getOrPut(view) {
                val h = CardHolder()
                val preDraw = ViewTreeObserver.OnPreDrawListener {
                    if (!isEnabled()) {
                        if (h.activeInDisplayList || h.drawable != null) h.hide()
                        return@OnPreDrawListener true
                    }
                    val effAlpha = effectiveViewAlpha(view)
                    val vis = effAlpha > 0.02f &&
                        view.isShown &&
                        view.width > 4 &&
                        view.height > 4 &&
                        view.getGlobalVisibleRect(visRect) &&
                        !visRect.isEmpty
                    if (vis) {
                        if (!h.activeInDisplayList) {
                            // Row became visible via RenderNode alpha/translation animation (e.g.
                            // expanding a grouped/stacked notification) without invalidating
                            // NotificationBackgroundView. Force a redraw so BackgroundBlurDrawable
                            // is recorded into the DisplayList immediately without needing a touch.
                            view.invalidate()
                        } else if (kotlin.math.abs(effAlpha - h.lastAlpha) > 0.03f) {
                            h.lastAlpha = effAlpha
                            h.drawable?.alpha = (effAlpha * 255f).roundToInt().coerceIn(1, 255)
                        }
                    } else if (h.activeInDisplayList) {
                        h.hide()
                    }
                    true
                }
                val l = object : View.OnAttachStateChangeListener {
                    override fun onViewAttachedToWindow(v: View) {
                        runCatching {
                            if (v.viewTreeObserver.isAlive) {
                                v.viewTreeObserver.removeOnPreDrawListener(preDraw)
                                v.viewTreeObserver.addOnPreDrawListener(preDraw)
                            }
                        }
                    }
                    override fun onViewDetachedFromWindow(v: View) {
                        runCatching {
                            if (v.viewTreeObserver.isAlive) {
                                v.viewTreeObserver.removeOnPreDrawListener(preDraw)
                            }
                        }
                        h.hide()
                        h.drawable = null
                        h.viewRoot = null
                    }
                }
                h.attachListener = l
                h.preDrawListener = preDraw
                view.addOnAttachStateChangeListener(l)
                if (view.isAttachedToWindow) {
                    runCatching {
                        if (view.viewTreeObserver.isAlive) {
                            view.viewTreeObserver.removeOnPreDrawListener(preDraw)
                            view.viewTreeObserver.addOnPreDrawListener(preDraw)
                        }
                    }
                }
                h
            }
        }
    }

    private fun obtainCardBlur(view: View): Pair<CardHolder, BackgroundBlurDrawable?> {
        val holder = ensureHolder(view)
        val vr = view.viewRootImpl ?: return holder to null
        if (holder.drawable != null && holder.viewRoot === vr) return holder to holder.drawable
        holder.hide()
        val bd = runCatching {
            vr.createBackgroundBlurDrawable().apply {
                setColor(AndroidColor.TRANSPARENT)
                setBlurRadius(0)
                setVisible(false, false)
                alpha = 0
            }
        }.getOrNull()?.also {
            holder.drawable = it
            holder.viewRoot = vr
        }
        return holder to bd
    }

    private val metroBorderPaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
        style = android.graphics.Paint.Style.STROKE
    }
    private val metroStripePaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
        style = android.graphics.Paint.Style.FILL
    }

    @JvmStatic
    fun isEnabled(): Boolean =
        PrismSystemTheme.notificationShade() != null || PrismGlassConfig.qsEnabled()

    @JvmStatic
    fun cardAlphaScale(): Float {
        val themeNs = PrismSystemTheme.notificationShade()
        if (themeNs != null) {
            return when (themeNs.style) {
                "metro_flat" -> themeNs.cardAlphaScale.coerceIn(0.82f, 1f)
                "coloros_glass" -> themeNs.cardAlphaScale.coerceIn(0.14f, 0.65f)
                else -> themeNs.cardAlphaScale
            }
        }
        return if (PrismGlassConfig.qsEnabled()) 0.36f else 1f
    }

    /**
     * Allows a declarative Prism Notification Shade theme to override card corner radii
     * (e.g. 0dp razor-sharp corners for `win10-metro-qs`, 24dp pill-rounded corners for
     * `coloros-liquid-glass`).
     */
    @JvmStatic
    fun overrideCornerRadii(radii: FloatArray?, density: Float) {
        if (radii == null || radii.size < 8) return
        val themeNs = PrismSystemTheme.notificationShade() ?: return
        val targetDp = themeNs.cornerRadiusDp ?: return
        val px = (targetDp * density).coerceAtLeast(0f)
        for (i in 0 until 8) {
            radii[i] = px
        }
    }

    @JvmStatic
    fun hideCardGlass(view: View) {
        synchronized(cardHolders) { cardHolders[view] }?.hide()
    }

    @JvmStatic
    fun drawCardOverlay(
        view: View,
        canvas: android.graphics.Canvas,
        bounds: Rect?,
        cornerRadii: FloatArray?,
    ) {
        val themeNs = PrismSystemTheme.notificationShade()
        if (bounds == null || bounds.isEmpty) {
            hideCardGlass(view)
            view.setBackdropRenderEffect(null)
            return
        }

        // Pure Metro 0-blur notification card: zero BlurRegions, sharp hairline + accent stripe.
        if (themeNs != null && themeNs.style == "metro_flat") {
            hideCardGlass(view)
            view.setBackdropRenderEffect(null)
            val effAlpha = effectiveViewAlpha(view)
            if (effAlpha <= 0.02f) return
            val density = view.resources.displayMetrics.density
            if (themeNs.borderWidthDp > 0f) {
                val bw = themeNs.borderWidthDp * density
                metroBorderPaint.strokeWidth = bw
                val baseBorder = themeNs.borderColor ?: 0x4DFFFFFF
                metroBorderPaint.color = baseBorder
                metroBorderPaint.alpha =
                    (((baseBorder ushr 24) and 0xFF) * effAlpha).roundToInt().coerceIn(0, 255)
                val half = bw * 0.5f
                canvas.drawRect(
                    bounds.left + half,
                    bounds.top + half,
                    bounds.right - half,
                    bounds.bottom - half,
                    metroBorderPaint,
                )
            }
            if (themeNs.accentStripeWidthDp > 0f) {
                val sw = themeNs.accentStripeWidthDp * density
                val baseAccent = themeNs.accentColor ?: 0xFF0078D7.toInt()
                metroStripePaint.color = baseAccent
                metroStripePaint.alpha =
                    (((baseAccent ushr 24) and 0xFF) * effAlpha).roundToInt().coerceIn(0, 255)
                canvas.drawRect(
                    bounds.left.toFloat(),
                    bounds.top.toFloat(),
                    bounds.left + sw,
                    bounds.bottom.toFloat(),
                    metroStripePaint,
                )
            }
            return
        }

        val customShader = if (themeNs != null && themeNs.useRealSceneGlass) {
            PrismSystemTheme.readShaderSource(themeNs.regionGlassShaderPath)
                ?: PrismSystemTheme.qsPanel()?.renderEngine?.regionGlassShader?.let {
                    PrismSystemTheme.readShaderSource(it)
                }
        } else {
            null
        }

        val params = when {
            themeNs != null && themeNs.useRealSceneGlass -> {
                val re = PrismSystemTheme.qsPanel()?.renderEngine
                PrismGlassParams(
                    enabled = true,
                    style = "hyperlight",
                    refraction = ((re?.refractionAmountDp ?: 44f) / 48f).coerceIn(0f, 1.35f),
                    refractionHeightDp = re?.refractionHeightDp ?: 22f,
                    depthEffect = if (re?.depthEffect != false) 0.48f else 0f,
                    blurRadiusDp = re?.blurRadiusDp ?: 26f,
                    chromatic = if (re?.chromaticAberration != false) 0.14f else 0f,
                    saturation = re?.saturation ?: 1.24f,
                    cornerRadiusDp = themeNs.cornerRadiusDp ?: 24f,
                    tint = tintWithAlpha(re?.tintColor, re?.tintAlpha ?: 0.22f),
                    directionalLight = re?.directionalLight ?: 0.42f,
                )
            }
            else -> PrismGlassConfig.paramsForQs()
        }
        if (params == null) {
            hideCardGlass(view)
            view.setBackdropRenderEffect(null)
            return
        }
        val holder = ensureHolder(view)
        val effAlpha = effectiveViewAlpha(view)
        if (effAlpha <= 0.02f || !view.getGlobalVisibleRect(visRect) || visRect.isEmpty) {
            holder.hide()
            return
        }

        val density = view.resources.displayMetrics.density
        val w = bounds.width().toFloat()
        val h = bounds.height().toFloat()
        if (w <= 4f || h <= 4f) {
            hideCardGlass(view)
            return
        }

        val maxR = min(w, h) * 0.5f
        val defaultR = min(params.cornerRadiusDp * density, maxR)
        val tl = if (cornerRadii != null && cornerRadii.size >= 8) {
            cornerRadii[0].coerceIn(0f, maxR)
        } else {
            defaultR
        }
        val tr = if (cornerRadii != null && cornerRadii.size >= 8) {
            cornerRadii[2].coerceIn(0f, maxR)
        } else {
            tl
        }
        val br = if (cornerRadii != null && cornerRadii.size >= 8) {
            cornerRadii[4].coerceIn(0f, maxR)
        } else {
            tl
        }
        val bl = if (cornerRadii != null && cornerRadii.size >= 8) {
            cornerRadii[6].coerceIn(0f, maxR)
        } else {
            br
        }

        if (!PrismWindowRegionGlass.isBound(view) || customShader != null) {
            PrismWindowRegionGlass.syncWindow(view, params, customShader)
        }
        val (_, bd) = obtainCardBlur(view)
        if (bd != null) {
            val wasHidden = !bd.isVisible || bd.alpha == 0
            val blurPx = (params.blurRadiusDp * density).roundToInt().coerceIn(1, 64)
            bd.setColor(AndroidColor.TRANSPARENT)
            bd.setVisible(true, false)
            bd.alpha = (effAlpha * 255f).roundToInt().coerceIn(1, 255)
            bd.setBlurRadius(blurPx)
            bd.setCornerRadius(tl, tr, bl, br)
            bd.setBounds(bounds)
            bd.draw(canvas)
            if (wasHidden) {
                view.postInvalidateOnAnimation()
            }
            holder.activeInDisplayList = true
            holder.lastAlpha = effAlpha
        }

        val strength = if (params.isHyperLight) params.directionalLight else params.edgeHighlight
        if (strength > 0.01f) {
            runCatching {
                val sh = obtainBorderShader() ?: return@runCatching
                val avgR = (tl + tr + br + bl) * 0.25f
                sh.setFloatUniform("size", w, h)
                sh.setFloatUniform("radius", avgR)
                sh.setFloatUniform("angle", Math.toRadians(params.lightAngleDeg.toDouble()).toFloat())
                sh.setFloatUniform("intensityScale", (strength * 0.55f * effAlpha).coerceIn(0f, 0.80f))
                sh.setFloatUniform("dynamicBorder", if (params.isHyperLight && !params.dynamicBorder) 0f else 1f)
                borderPaint.shader = sh
                val strokeW = (if (params.isHyperLight) params.borderThicknessDp else 0.75f) * density
                borderPaint.strokeWidth = strokeW
                val halfStroke = strokeW * 0.5f

                radiiBuf[0] = (tl - halfStroke).coerceAtLeast(0f); radiiBuf[1] = radiiBuf[0]
                radiiBuf[2] = (tr - halfStroke).coerceAtLeast(0f); radiiBuf[3] = radiiBuf[2]
                radiiBuf[4] = (br - halfStroke).coerceAtLeast(0f); radiiBuf[5] = radiiBuf[4]
                radiiBuf[6] = (bl - halfStroke).coerceAtLeast(0f); radiiBuf[7] = radiiBuf[6]
                borderRect.set(halfStroke, halfStroke, (w - halfStroke).coerceAtLeast(halfStroke), (h - halfStroke).coerceAtLeast(halfStroke))
                borderPath.reset()
                borderPath.addRoundRect(borderRect, radiiBuf, AndroidPath.Direction.CW)

                canvas.save()
                canvas.translate(bounds.left.toFloat(), bounds.top.toFloat())
                canvas.drawPath(borderPath, borderPaint)
                canvas.restore()
            }
        }
    }
}
