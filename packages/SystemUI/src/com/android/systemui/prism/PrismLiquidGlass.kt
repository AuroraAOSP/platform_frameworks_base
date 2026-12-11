// SPDX-License-Identifier: Apache-2.0
/*
 * Optical shaders verbatim-derived from Kyant0's AndroidLiquidGlass:
 *     https://github.com/Kyant0/AndroidLiquidGlass
 *     Copyright 2025 Kyant — Licensed under the Apache License, Version 2.0
 */
package com.android.systemui.prism

import android.app.WallpaperManager
import android.content.Context
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.BlendMode
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.PorterDuff
import android.graphics.Rect
import android.graphics.RenderEffect
import android.graphics.RuntimeShader
import android.graphics.Shader
import android.graphics.drawable.BitmapDrawable
import android.os.IBinder
import android.provider.Settings
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import android.view.SurfaceControl
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import com.android.systemui.res.R
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.WeakHashMap
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import org.json.JSONObject

/**
 * Optics of a Prism Kyant0 liquid-glass surface, mirrored from `/data/system/prism/active/glass.json`.
 * Defaults align with Kyant0 ControlCenterContent & LockScreenContent (light 3dp blur, vibrancy 1.5).
 */
internal data class PrismGlassParams(
    val enabled: Boolean = true,
    /** "kyant" (Kyant0 optical liquid glass) or "hyperlight" (HyperLight soft/liquid glass). */
    val style: String = "hyperlight",
    val refraction: Float = 0.85f,
    val refractionHeightDp: Float = 22f,
    val depthEffect: Float = 0.45f,
    val blurRadiusDp: Float = 14f,
    val edgeHighlight: Float = 0.50f,
    val chromatic: Float = 0.08f,
    val saturation: Float = 1.35f,
    val lightAngleDeg: Float = 235f,
    val cornerRadiusDp: Float = 28f,
    val tint: Int? = null,
    // HyperLight-style dedicated controls
    val softGlow: Float = 0.25f,
    val brightness: Float = 1.05f,
    val reflection: Float = 0.35f,
    val directionalLight: Float = 0.55f,
    val innerTint: Int? = null,
    val burn: Float = 0.10f,
    val borderThicknessDp: Float = 0.85f,
    val dynamicBorder: Boolean = true,
    /** HyperLight public day/night highlight-glass palette strength; 0 disables the blend. */
    val blendStrength: Float = 0.35f,
    val qs: Boolean = true,
    val lock: Boolean = true,
    val volumePanel: Boolean = true,
    val powerMenu: Boolean = true,
    val qsOverride: SurfaceOverride? = null,
    val lockClockOverride: SurfaceOverride? = null,
    val volumePanelOverride: SurfaceOverride? = null,
    val powerMenuOverride: SurfaceOverride? = null,
) {
    val isHyperLight: Boolean
        get() = style.equals("hyperlight", ignoreCase = true)

    internal data class SurfaceOverride(
        val style: String? = null,
        val refraction: Float? = null,
        val refractionHeightDp: Float? = null,
        val depthEffect: Float? = null,
        val blurRadiusDp: Float? = null,
        val edgeHighlight: Float? = null,
        val chromatic: Float? = null,
        val saturation: Float? = null,
        val lightAngleDeg: Float? = null,
        val cornerRadiusDp: Float? = null,
        val tint: Int? = null,
        val softGlow: Float? = null,
        val brightness: Float? = null,
        val reflection: Float? = null,
        val directionalLight: Float? = null,
        val innerTint: Int? = null,
        val burn: Float? = null,
        val borderThicknessDp: Float? = null,
        val dynamicBorder: Boolean? = null,
    )

    fun resolved(override: SurfaceOverride?): PrismGlassParams {
        if (override == null) return this
        return copy(
            style = override.style ?: style,
            refraction = override.refraction ?: refraction,
            refractionHeightDp = override.refractionHeightDp ?: refractionHeightDp,
            depthEffect = override.depthEffect ?: depthEffect,
            blurRadiusDp = override.blurRadiusDp ?: blurRadiusDp,
            edgeHighlight = override.edgeHighlight ?: edgeHighlight,
            chromatic = override.chromatic ?: chromatic,
            saturation = override.saturation ?: saturation,
            lightAngleDeg = override.lightAngleDeg ?: lightAngleDeg,
            cornerRadiusDp = override.cornerRadiusDp ?: cornerRadiusDp,
            tint = override.tint ?: tint,
            softGlow = override.softGlow ?: softGlow,
            brightness = override.brightness ?: brightness,
            reflection = override.reflection ?: reflection,
            directionalLight = override.directionalLight ?: directionalLight,
            innerTint = override.innerTint ?: innerTint,
            burn = override.burn ?: burn,
            borderThicknessDp = override.borderThicknessDp ?: borderThicknessDp,
            dynamicBorder = override.dynamicBorder ?: dynamicBorder,
        )
    }
}

internal object PrismGlassConfig {
    private const val TAG = "PrismGlassConfig"
    private val PATHS = arrayOf(
        "/data/system/prism/active/glass.json",
        "/data/system/prism/active/system/glass.json",
    )
    private const val CHECK_INTERVAL_MS = 500L
    const val SECURE_KEY = "prism_glass_json"

    @Volatile var appContext: Context? = null
    @Volatile private var lastSecure: String? = null
    @Volatile private var lastCheckMs = 0L
    @Volatile private var lastModified = -1L
    @Volatile private var lastPath: String? = null
    @Volatile private var cached: PrismGlassParams? = null
    private val listeners = mutableSetOf<() -> Unit>()

    fun params(): PrismGlassParams? {
        val now = SystemClock.uptimeMillis()
        if (now - lastCheckMs < CHECK_INTERVAL_MS && lastModified != -1L) return cached
        lastCheckMs = now
        // Settings/SettingsExt may not be allowed to write /data/system/prism; the full config is
        // also mirrored to a secure setting so switches work without file permissions.
        val secure = runCatching {
            appContext?.let {
                Settings.Secure.getString(it.contentResolver, SECURE_KEY)
            }
        }.getOrNull()
        if (!secure.isNullOrEmpty()) {
            if (secure != lastSecure) {
                cached = runCatching { parse(JSONObject(secure)) }.onFailure {
                    Log.w(TAG, "Invalid secure glass config, liquid glass disabled", it)
                }.getOrNull()
                lastSecure = secure
                lastModified = -1L
                lastPath = null
                Log.i(TAG, "loaded glass config from Settings.Secure")
            }
            return cached
        }
        lastSecure = null
        val file = PATHS.map(::File).firstOrNull { it.isFile }
        if (file == null) {
            // Fall back to Kyant0 default optics when glass.json has not been created yet.
            cached = PrismGlassParams()
            lastModified = 0L
            lastPath = null
            return cached
        }
        val mtime = file.lastModified()
        if (mtime == lastModified && file.path == lastPath) return cached
        cached = runCatching { parse(JSONObject(file.readText())) }.onFailure {
            Log.w(TAG, "Invalid glass.json, liquid glass disabled", it)
        }.getOrNull()
        lastModified = mtime
        lastPath = file.path
        Log.i(TAG, "loaded $cached from ${file.path}")
        return cached
    }

    fun paramsForQs(): PrismGlassParams? {
        val base = params() ?: return null
        if (!base.enabled || !base.qs) return null
        return base.resolved(base.qsOverride)
    }

    fun paramsForLockClock(): PrismGlassParams? {
        val base = params() ?: return null
        if (!base.enabled || !base.lock) return null
        return base.resolved(base.lockClockOverride)
    }

    fun paramsForVolumePanel(): PrismGlassParams? {
        val base = params() ?: return null
        if (!base.enabled || !base.volumePanel) return null
        return base.resolved(base.volumePanelOverride)
    }

    fun paramsForPowerMenu(): PrismGlassParams? {
        val base = params() ?: return null
        if (!base.enabled || !base.powerMenu) return null
        return base.resolved(base.powerMenuOverride)
    }

    fun qsEnabled(): Boolean = paramsForQs() != null

    fun lockEnabled(): Boolean = paramsForLockClock() != null

    fun volumePanelEnabled(): Boolean = paramsForVolumePanel() != null

    fun powerMenuEnabled(): Boolean = paramsForPowerMenu() != null

    fun registerListener(listener: () -> Unit) {
        synchronized(listeners) { listeners.add(listener) }
    }

    fun unregisterListener(listener: () -> Unit) {
        synchronized(listeners) { listeners.remove(listener) }
    }

    fun notifyChanged() = reload()

    fun reload() {
        lastCheckMs = 0L
        lastModified = -1L
        lastSecure = null
        params()
        val snapshot = synchronized(listeners) { listeners.toList() }
        snapshot.forEach {
            runCatching(it).onFailure { e -> Log.w(TAG, "Glass listener failed", e) }
        }
    }

    private fun parse(json: JSONObject): PrismGlassParams = PrismGlassParams(
        enabled = json.optBoolean("enabled", true),
        style = json.optString("style", "hyperlight").trim().ifEmpty { "hyperlight" },
        refraction = json.optDouble("refraction", 0.85).toFloat().coerceIn(0f, 1f),
        refractionHeightDp = json.optDouble("refractionHeightDp", 22.0).toFloat().coerceIn(4f, 64f),
        depthEffect = json.optDouble("depthEffect", 0.45).toFloat().coerceIn(0f, 1f),
        blurRadiusDp = json.optDouble("blurRadiusDp", 14.0).toFloat().coerceIn(0f, 48f),
        edgeHighlight = json.optDouble("edgeHighlight", 0.50).toFloat().coerceIn(0f, 1f),
        chromatic = json.optDouble("chromatic", 0.08).toFloat().coerceIn(0f, 0.5f),
        saturation = json.optDouble("saturation", 1.35).toFloat().coerceIn(0.5f, 2f),
        lightAngleDeg = json.optDouble("lightAngleDeg", 235.0).toFloat().coerceIn(0f, 360f),
        cornerRadiusDp = json.optDouble("cornerRadiusDp", 28.0).toFloat().coerceIn(0f, 48f),
        tint = parseColor(json, "tint"),
        softGlow = json.optDouble("softGlow", 0.25).toFloat().coerceIn(0f, 1f),
        brightness = json.optDouble("brightness", 1.05).toFloat().coerceIn(0.6f, 1.6f),
        reflection = json.optDouble("reflection", 0.35).toFloat().coerceIn(0f, 1f),
        directionalLight = json.optDouble("directionalLight", 0.55).toFloat().coerceIn(0f, 1f),
        innerTint = parseColor(json, "innerTint"),
        burn = json.optDouble("burn", 0.10).toFloat().coerceIn(0f, 1f),
        borderThicknessDp = json.optDouble("borderThicknessDp", 0.85).toFloat().coerceIn(0.25f, 2.5f),
        dynamicBorder = json.optBoolean("dynamicBorder", true),
        blendStrength = json.optDouble("blendStrength", 0.35).toFloat().coerceIn(0f, 1f),
        qs = json.optBoolean("qs", true),
        lock = json.optBoolean("lock", true),
        volumePanel = json.optBoolean("volumePanel", true),
        powerMenu = json.optBoolean("powerMenu", true),
        qsOverride = parseOverride(json.optJSONObject("qsOverride")),
        lockClockOverride = parseOverride(json.optJSONObject("lockClockOverride")),
        volumePanelOverride = parseOverride(json.optJSONObject("volumePanelOverride")),
        powerMenuOverride = parseOverride(json.optJSONObject("powerMenuOverride")),
    )

    private fun parseOverride(obj: JSONObject?): PrismGlassParams.SurfaceOverride? {
        obj ?: return null
        return PrismGlassParams.SurfaceOverride(
            style = if (obj.has("style") && !obj.isNull("style")) obj.optString("style").trim().ifEmpty { null } else null,
            refraction = obj.optFloatOrNull("refraction")?.coerceIn(0f, 1f),
            refractionHeightDp = obj.optFloatOrNull("refractionHeightDp")?.coerceIn(4f, 64f),
            depthEffect = obj.optFloatOrNull("depthEffect")?.coerceIn(0f, 1f),
            blurRadiusDp = obj.optFloatOrNull("blurRadiusDp")?.coerceIn(0f, 48f),
            edgeHighlight = obj.optFloatOrNull("edgeHighlight")?.coerceIn(0f, 1f),
            chromatic = obj.optFloatOrNull("chromatic")?.coerceIn(0f, 0.5f),
            saturation = obj.optFloatOrNull("saturation")?.coerceIn(0.5f, 2f),
            lightAngleDeg = obj.optFloatOrNull("lightAngleDeg")?.coerceIn(0f, 360f),
            cornerRadiusDp = obj.optFloatOrNull("cornerRadiusDp")?.coerceIn(0f, 48f),
            tint = parseColor(obj, "tint"),
            softGlow = obj.optFloatOrNull("softGlow")?.coerceIn(0f, 1f),
            brightness = obj.optFloatOrNull("brightness")?.coerceIn(0.6f, 1.6f),
            reflection = obj.optFloatOrNull("reflection")?.coerceIn(0f, 1f),
            directionalLight = obj.optFloatOrNull("directionalLight")?.coerceIn(0f, 1f),
            innerTint = parseColor(obj, "innerTint"),
            burn = obj.optFloatOrNull("burn")?.coerceIn(0f, 1f),
            borderThicknessDp = obj.optFloatOrNull("borderThicknessDp")?.coerceIn(0.25f, 2.5f),
            dynamicBorder = if (obj.has("dynamicBorder") && !obj.isNull("dynamicBorder")) obj.optBoolean("dynamicBorder") else null,
        )
    }

    private fun JSONObject.optFloatOrNull(key: String): Float? =
        if (has(key) && !isNull(key)) optDouble(key).toFloat() else null

    private fun parseColor(json: JSONObject, key: String = "tint"): Int? {
        if (!json.has(key) || json.isNull(key)) return null
        val raw = json.optString(key, "").trim()
        if (raw.isEmpty()) return null
        return runCatching { Color.parseColor(raw) }.getOrNull()
    }
}

private object PrismGlassCapabilities {
    private const val TAG = "PrismGlassCap"
    @Volatile private var agslSupported = false

    fun isAgslSupported(shaderSource: String): Boolean {
        if (agslSupported) return true
        synchronized(this) {
            if (agslSupported) return true
            val ok = runCatching {
                val token = SurfaceControl.registerShader("PrismLiquidGlassProbe", shaderSource)
                if (token != null) {
                    runCatching { SurfaceControl.unregisterShader(token) }
                    true
                } else {
                    false
                }
            }.onFailure {
                Log.w(TAG, "AGSL post-process probe failed (will retry later)", it)
            }.getOrDefault(false)
            if (ok) {
                agslSupported = true
                Log.i(TAG, "AGSL post-process supported=true")
            }
            return ok
        }
    }
}

/**
 * Renders a stock Kyant0 liquid-glass surface behind a container rect (Quick Settings panel).
 * Uses Kyant0's exact `RoundedRectRefractionWithDispersionShaderString` (`coord + d * grad`,
 * clear interior outside `refractionHeight`) + `vibrancy()` + `DefaultHighlightShaderString`.
 */
internal class PrismLiquidGlass(
    private val onLayoutChanged: () -> Unit = {},
    private val boundsResolver: (View, Rect) -> Boolean = ::resolveQsGlassBounds,
    private val paramsProvider: () -> PrismGlassParams? = PrismGlassConfig::paramsForQs,
) : View.OnAttachStateChangeListener {
    private var root: View? = null
    private var parent: SurfaceControl? = null
    private var lensLayer: SurfaceControl? = null
    private var shader: IBinder? = null
    private var shaderBroken = false
    private var failed = false

    private var lastExpansion = 0f
    private var pressAmount = 0f
    private val bounds = Rect()
    private val lastBounds = Rect()
    private var lastStamp = Long.MIN_VALUE
    private val layoutListener = View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
        onLayoutChanged()
    }

    val isActive: Boolean
        get() = lensLayer != null

    fun attach(view: View?) {
        if (view === root) return
        root?.let {
            it.removeOnAttachStateChangeListener(this)
            it.removeOnLayoutChangeListener(layoutListener)
        }
        release()
        root = view
        failed = false
        shaderBroken = !PrismGlassCapabilities.isAgslSupported(CONTAINER_SHADER)
        view?.let {
            it.addOnAttachStateChangeListener(this)
            it.addOnLayoutChangeListener(layoutListener)
        }
    }

    fun setPress(amount: Float) {
        val clamped = amount.coerceIn(0f, 1f)
        if (clamped == pressAmount) return
        pressAmount = clamped
        if (lastExpansion > 0f) update(lastExpansion)
    }

    fun update(expansion: Float) {
        val params = paramsProvider()
        val exp = expansion.coerceIn(0f, 1f)
        lastExpansion = exp
        if (params == null || exp <= 0.01f || failed) {
            release()
            return
        }
        val root = root ?: return
        val surface = root.viewRootImpl?.surfaceControl
        bounds.setEmpty()
        if (surface == null || !surface.isValid || !boundsResolver(root, bounds) || bounds.isEmpty) {
            release()
            return
        }
        val density = root.resources.displayMetrics.density
        if (parent !== surface) release()

        val interactiveScale = 1f + pressAmount * 0.14f
        val effectiveCorner = min(
            (params.cornerRadiusDp * (1f + pressAmount * 0.08f)) * density,
            min(bounds.width(), bounds.height()) / 2f,
        )
        val effectiveBlurPx = (params.blurRadiusDp * density * exp).roundToInt().coerceAtLeast(0)
        val effectiveRefraction = (params.refraction * exp * interactiveScale).coerceIn(0f, 1f)
        val effectiveHighlight = (params.edgeHighlight * exp * interactiveScale).coerceIn(0f, 1f)
        val effectiveChromatic = (params.chromatic * exp).coerceIn(0f, 0.5f)

        val stamp = computeStamp(
            params, bounds, effectiveCorner, effectiveBlurPx,
            effectiveRefraction, effectiveHighlight, effectiveChromatic,
        )
        if (isActive && stamp == lastStamp) return

        try {
            if (shaderBroken) {
                applyHardwareBlurOnly(surface, effectiveBlurPx, effectiveCorner)
            } else {
                applyOpticalLens(
                    surface = surface,
                    params = params,
                    density = density,
                    blurPx = effectiveBlurPx,
                    radius = effectiveCorner,
                    refraction = effectiveRefraction,
                    highlight = effectiveHighlight,
                    chromatic = effectiveChromatic,
                )
            }
            lastBounds.set(bounds)
            lastStamp = stamp
        } catch (error: RuntimeException) {
            if (shaderBroken) {
                Log.w(TAG, "Hardware blur fallback failed, disabling liquid glass", error)
                release()
                failed = true
            } else {
                Log.w(TAG, "AGSL lens failed at runtime, degrading to hardware blur", error)
                shaderBroken = true
                release()
                runCatching { applyHardwareBlurOnly(surface, max(effectiveBlurPx, 8), effectiveCorner) }
                    .onFailure {
                        Log.w(TAG, "Hardware blur unsupported, liquid glass disabled", it)
                        release()
                        failed = true
                    }
            }
        }
    }

    private fun ensureLensLayer(surface: SurfaceControl): SurfaceControl = lensLayer ?: run {
        SurfaceControl.Builder()
            .setName(NAME)
            .setParent(surface)
            .setEffectLayer()
            .setHidden(true)
            .build()
            .also {
                lensLayer = it
                parent = surface
            }
    }

    private fun applyOpticalLens(
        surface: SurfaceControl,
        params: PrismGlassParams,
        density: Float,
        blurPx: Int,
        radius: Float,
        refraction: Float,
        highlight: Float,
        chromatic: Float,
    ) {
        val token = shader ?: SurfaceControl.registerShader(NAME, CONTAINER_SHADER)?.also { shader = it }
            ?: error("Could not register Prism liquid glass shader")
        val lensSc = ensureLensLayer(surface)

        val minDim = min(bounds.width(), bounds.height()).toFloat()
        val refractionHeight = (params.refractionHeightDp * density).coerceIn(8f * density, minDim * 0.45f)
        // Matches Kyant0 Lens.kt:49 (negative refractionAmount so `coord + d * grad` samples inward).
        val refractionAmount = -(48f * density * refraction).coerceIn(0f, 64f * density)
        val angleRad = Math.toRadians(params.lightAngleDeg.toDouble())
        val lightX = cos(angleRad).toFloat()
        val lightY = sin(angleRad).toFloat()

        val tint = params.tint
        val tintAlpha = if (tint == null) {
            0.05f * lastExpansion
        } else {
            ((Color.alpha(tint) / 255f) * (1f + pressAmount * 0.15f)).coerceIn(0f, 0.45f)
        }
        val tintR = if (tint == null) 0f else Color.red(tint) / 255f
        val tintG = if (tint == null) 0f else Color.green(tint) / 255f
        val tintB = if (tint == null) 0f else Color.blue(tint) / 255f

        val uniforms = ByteBuffer.allocate(64).order(ByteOrder.nativeOrder())
            .putFloat(bounds.width().toFloat())
            .putFloat(bounds.height().toFloat())
            .putFloat(radius)
            .putFloat(refractionHeight)
            .putFloat(refractionAmount)
            .putFloat(params.depthEffect)
            .putFloat(highlight)
            .putFloat(chromatic)
            .putFloat(lightX)
            .putFloat(lightY)
            .putFloat(params.saturation)
            .putFloat(1f)
            .putFloat(tintR)
            .putFloat(tintG)
            .putFloat(tintB)
            .putFloat(tintAlpha)
            .array()

        SurfaceControl.Transaction().use { tx ->
            tx.setLayer(lensSc, -1)
                .setPosition(lensSc, bounds.left.toFloat(), bounds.top.toFloat())
                .setWindowCrop(lensSc, bounds.width(), bounds.height())
                .setCornerRadius(lensSc, radius)
                .setBackgroundBlurRadius(lensSc, blurPx)
                .setPostProcess(lensSc, token, uniforms, SurfaceControl.Transaction.SAMPLE_BEHIND)
                .show(lensSc)
                .apply()
        }
    }

    private fun applyHardwareBlurOnly(surface: SurfaceControl, blurPx: Int, radius: Float) {
        val sc = ensureLensLayer(surface)
        SurfaceControl.Transaction().use { tx ->
            tx.setLayer(sc, -1)
                .setPosition(sc, bounds.left.toFloat(), bounds.top.toFloat())
                .setWindowCrop(sc, bounds.width(), bounds.height())
                .setCornerRadius(sc, radius)
                .setBackgroundBlurRadius(sc, max(blurPx, 1))
                .show(sc)
                .apply()
        }
    }

    override fun onViewAttachedToWindow(view: View) {
        failed = false
        val expansion = lastExpansion
        if (expansion <= 0f) return
        view.postOnAnimation { update(expansion) }
        view.postDelayed({ update(expansion) }, HOST_ATTACH_RETRY_MS)
    }

    override fun onViewDetachedFromWindow(view: View) {
        release()
        shader?.let { token ->
            runCatching { SurfaceControl.unregisterShader(token) }
                .onFailure { Log.w(TAG, "Could not unregister Prism liquid glass shader", it) }
        }
        shader = null
    }

    private fun release() {
        releaseLayer(lensLayer)
        lensLayer = null
        parent = null
        lastStamp = Long.MIN_VALUE
    }

    private fun releaseLayer(layer: SurfaceControl?) {
        layer ?: return
        try {
            if (layer.isValid) {
                SurfaceControl.Transaction().use { it.remove(layer).apply() }
            }
        } catch (error: RuntimeException) {
            Log.w(TAG, "Could not remove Prism liquid glass layer", error)
        } finally {
            layer.release()
        }
    }

    private fun computeStamp(
        params: PrismGlassParams,
        rect: Rect,
        radius: Float,
        blurPx: Int,
        refraction: Float,
        highlight: Float,
        chromatic: Float,
    ): Long {
        var h = params.hashCode().toLong()
        h = 31 * h + rect.left
        h = 31 * h + rect.top
        h = 31 * h + rect.width()
        h = 31 * h + rect.height()
        h = 31 * h + radius.roundToInt()
        h = 31 * h + blurPx
        h = 31 * h + (refraction * 1000f).roundToInt()
        h = 31 * h + (highlight * 1000f).roundToInt()
        h = 31 * h + (chromatic * 1000f).roundToInt()
        return h
    }

    companion object {
        private const val TAG = "PrismLiquidGlass"
        private const val NAME = "PrismLiquidGlass"
        private const val HOST_ATTACH_RETRY_MS = 300L

        // Stock Kyant0 RoundedRectRefractionWithDispersionShaderString + DefaultHighlightShaderString
        internal val CONTAINER_SHADER = """
            uniform shader inLayer;
            uniform float4 geometry;
            uniform float4 optics;
            uniform float4 lightSat;
            uniform float4 tintColor;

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
                    float gradX = step(cornerCoord.y, cornerCoord.x);
                    return sgn * float2(gradX, 1.0 - gradX);
                }
            }

            float circleMap(float x) {
                float c = clamp(x, 0.0, 0.9995);
                return 1.0 - sqrt(1.0 - c * c);
            }

            half4 main(float2 coord) {
                float2 size = geometry.xy;
                float2 halfSize = max(size * 0.5, float2(1.0));
                float radius = min(geometry.z, min(halfSize.x, halfSize.y));
                float refractionHeight = max(geometry.w, 4.0);
                float refractionAmount = optics.x;
                float depthEffect = optics.y;
                float edgeHighlight = optics.z;
                float chromaticAberration = optics.w;
                float2 lightNormal = normalize(lightSat.xy);
                float saturation = lightSat.z;

                float2 centeredCoord = coord - halfSize;
                float sd = sdRoundedRect(centeredCoord, halfSize, radius);

                float gradRadius = min(radius * 1.5, min(halfSize.x, halfSize.y));
                float2 sdGrad = gradSdRoundedRect(centeredCoord, halfSize, gradRadius);

                half4 color;
                if (-sd >= refractionHeight) {
                    color = inLayer.eval(coord);
                } else {
                    float clampedSd = min(sd, 0.0);
                    float d = circleMap(1.0 - -clampedSd / refractionHeight) * refractionAmount;
                    float centerLen = length(centeredCoord);
                    float2 radial = centerLen > 0.001 ? (centeredCoord / centerLen) : float2(0.0, -1.0);
                    float2 rawGrad = sdGrad + depthEffect * radial;
                    float rawLen = length(rawGrad);
                    float2 grad = rawLen > 0.0001 ? (rawGrad / rawLen) : sdGrad;
                    // Kyant0 stock refraction direction: coord + d * grad (with negative refractionAmount)
                    float2 refractedCoord = clamp(coord + d * grad, float2(0.0), size - 1.0);

                    if (chromaticAberration > 0.002 && abs(d) > 0.25) {
                        float dispersionIntensity = chromaticAberration * ((centeredCoord.x * centeredCoord.y) / max(halfSize.x * halfSize.y, 1.0));
                        float2 dispersedCoord = d * grad * dispersionIntensity;

                        color = half4(0.0);
                        half4 red    = inLayer.eval(clamp(refractedCoord + dispersedCoord, float2(0.0), size - 1.0));
                        half4 orange = inLayer.eval(clamp(refractedCoord + dispersedCoord * (2.0 / 3.0), float2(0.0), size - 1.0));
                        half4 yellow = inLayer.eval(clamp(refractedCoord + dispersedCoord * (1.0 / 3.0), float2(0.0), size - 1.0));
                        half4 green  = inLayer.eval(refractedCoord);
                        half4 cyan   = inLayer.eval(clamp(refractedCoord - dispersedCoord * (1.0 / 3.0), float2(0.0), size - 1.0));
                        half4 blue   = inLayer.eval(clamp(refractedCoord - dispersedCoord * (2.0 / 3.0), float2(0.0), size - 1.0));
                        half4 purple = inLayer.eval(clamp(refractedCoord - dispersedCoord, float2(0.0), size - 1.0));

                        color.r = (red.r + orange.r + yellow.r) / half(3.5) + purple.r / half(7.0);
                        color.g = orange.g / half(7.0) + (yellow.g + green.g + cyan.g) / half(3.5);
                        color.b = (cyan.b + blue.b + purple.b) / half(3.0);
                        color.a = (red.a + orange.a + yellow.a + green.a + cyan.a + blue.a + purple.a) / half(7.0);
                    } else {
                        color = inLayer.eval(refractedCoord);
                    }
                }

                // Kyant0 vibrancy() + subtle container surface tint
                half lum = dot(color.rgb, half3(0.213, 0.715, 0.072));
                color.rgb = clamp(mix(half3(lum), color.rgb, half(saturation)), half3(0.0), half3(1.0));
                color.rgb = mix(color.rgb, tintColor.rgb, half(tintColor.a));

                // Kyant0 DefaultHighlightShaderString (falloff = 1.0) on a crisp luminous rim
                float insideDist = max(-sd, 0.0);
                float rimMask = 1.0 - smoothstep(0.0, 2.2, insideDist);
                float hDot = dot(sdGrad, lightNormal);
                float hIntensity = pow(abs(hDot), 1.0) * edgeHighlight * rimMask;
                color.rgb = clamp(color.rgb + half3(hIntensity, hIntensity, hIntensity), half3(0.0), half3(1.0));

                return color;
            }
        """.trimIndent()
    }
}

/**
 * Shared cached wallpaper [BitmapShader] (decoded once at 0.5x screen size, refreshed on wallpaper
 * change) used by native `View.setRenderEffect` clock glass so lockscreen & AOD animations run
 * at 120fps directly on the clock View with ZERO external SurfaceControls and ZERO per-frame
 * screenshot overhead.
 */
internal object PrismWallpaperBackdropCache {
    private const val TAG = "PrismWallpaperCache"
    private const val REFRESH_MIN_MS = 10_000L
    @Volatile private var cachedShader: BitmapShader? = null
    @Volatile private var cachedFlag: Int = 0
    @Volatile private var lastLoadedMs: Long = 0L

    fun invalidate() {
        lastLoadedMs = 0L
        cachedShader = null
    }

    fun getShader(context: Context, flag: Int = WallpaperManager.FLAG_LOCK): BitmapShader? {
        val now = SystemClock.uptimeMillis()
        cachedShader?.let { existing ->
            if (cachedFlag == flag && now - lastLoadedMs < REFRESH_MIN_MS) return existing
        }
        synchronized(this) {
            cachedShader?.let { existing ->
                if (cachedFlag == flag && now - lastLoadedMs < REFRESH_MIN_MS) return existing
            }
            val dm = context.resources.displayMetrics
            val screenW = dm.widthPixels.coerceAtLeast(1)
            val screenH = dm.heightPixels.coerceAtLeast(1)
            val targetW = (screenW / 2).coerceAtLeast(180)
            val targetH = (screenH / 2).coerceAtLeast(320)

            val bmp = loadWallpaperBitmap(context, flag, targetW, targetH)
                ?: buildColorFallbackBitmap(context, flag, targetW, targetH)
            val shader = BitmapShader(bmp, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
            val matrix = Matrix().apply {
                setScale(screenW.toFloat() / bmp.width.toFloat(), screenH.toFloat() / bmp.height.toFloat())
            }
            shader.setLocalMatrix(matrix)
            cachedShader = shader
            cachedFlag = flag
            lastLoadedMs = now
            return shader
        }
    }

    private fun loadWallpaperBitmap(context: Context, flag: Int, targetW: Int, targetH: Int): Bitmap? {
        return runCatching {
            val wm = WallpaperManager.getInstance(context)
            val drawable = runCatching { wm.getDrawable(flag) }.getOrNull()
                ?: runCatching { wm.getDrawable(WallpaperManager.FLAG_SYSTEM) }.getOrNull()
                ?: runCatching { wm.drawable }.getOrNull()
            if (drawable is BitmapDrawable && drawable.bitmap != null && !drawable.bitmap.isRecycled) {
                val srcBmp = drawable.bitmap
                val out = Bitmap.createBitmap(targetW, targetH, Bitmap.Config.ARGB_8888)
                val c = Canvas(out)
                val scale = max(targetW.toFloat() / srcBmp.width, targetH.toFloat() / srcBmp.height)
                val dx = (targetW - srcBmp.width * scale) * 0.5f
                val dy = (targetH - srcBmp.height * scale) * 0.5f
                val m = Matrix().apply {
                    setScale(scale, scale)
                    postTranslate(dx, dy)
                }
                c.drawBitmap(srcBmp, m, Paint(Paint.FILTER_BITMAP_FLAG))
                out
            } else {
                null
            }
        }.onFailure {
            Log.w(TAG, "Wallpaper bitmap unavailable, using WallpaperColors gradient fallback", it)
        }.getOrNull()
    }

    private fun buildColorFallbackBitmap(context: Context, flag: Int, w: Int, h: Int): Bitmap {
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val c = Canvas(out)
        val colors = runCatching {
            val wm = WallpaperManager.getInstance(context)
            wm.getWallpaperColors(flag) ?: wm.getWallpaperColors(WallpaperManager.FLAG_SYSTEM)
        }.getOrNull()
        val c1 = colors?.primaryColor?.toArgb() ?: 0xFF3A4E7A.toInt()
        val c2 = colors?.secondaryColor?.toArgb() ?: 0xFF6B5B95.toInt()
        val c3 = colors?.tertiaryColor?.toArgb() ?: 0xFF283048.toInt()
        val p = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = LinearGradient(
                0f, 0f, w.toFloat(), h.toFloat(),
                intArrayOf(c1, c2, c3),
                floatArrayOf(0f, 0.55f, 1f),
                Shader.TileMode.CLAMP,
            )
        }
        c.drawRect(0f, 0f, w.toFloat(), h.toFloat(), p)
        return out
    }
}

/**
 * Real-scene glyph liquid glass for ALL lock-screen clock styles (AOSP FlexClock, ColorOS
 * FluidDigits and all Penguin `ClockStyle` faces), including AOD:
 *   - A dedicated child `SurfaceControl` of the clock window with `SAMPLE_BEHIND` samples the REAL
 *     composited scene behind the clock (wallpaper / depth / dynamic wallpaper), not a stale
 *     wallpaper bitmap.
 *   - The clock View itself is drawn into the layer buffer every frame as the glyph mask; a
 *     2-child AGSL shader refracts and tints the live backdrop through that mask.
 *   - The host View is hidden with `View.INVISIBLE` (never by hijacking `alpha`), so the host keeps
 *     full control of its own alpha/scale animations and the glass strength follows them live.
 *   - The layer buffer is quantized and reused; only the crop follows the live clock size, so
 *     stretch / flight animations never destroy and recreate the layer per frame.
 */
internal class PrismClockGlyphGlass {
    private var attachedView: View? = null
    private var preDrawListener: ViewTreeObserver.OnPreDrawListener? = null
    private var parent: SurfaceControl? = null
    private var glyphLayer: SurfaceControl? = null
    private var glyphSurface: Surface? = null
    private var shader: IBinder? = null
    private var bufferW = 0
    private var bufferH = 0
    private var consecutiveFailures = 0
    private var hiddenView: View? = null
    private var hiddenViewPrevVisibility = View.VISIBLE
    private val tmpLoc = IntArray(2)

    val isActive: Boolean
        get() = glyphLayer != null

    /** Only a sustained run of failures disables the glass; a single transient error must not. */
    private val giveUp: Boolean
        get() = consecutiveFailures >= MAX_CONSECUTIVE_FAILURES

    /**
     * Renders the lock-screen clock as pure glass glyphs sampled from the REAL scene behind the
     * clock: a child SurfaceControl at z=1 with SAMPLE_BEHIND + the clock view rendered into its
     * mask buffer. Unlike View.setRenderEffect, this reads the live window/wallpaper composition
     * (depth wallpaper, dynamic wallpaper, keyguard content), not a stale wallpaper bitmap.
     *
     * The layer transform/alpha and mask are refreshed on every pre-draw so AOD, unlock, keyguard
     * fades and workspace transitions keep the glass glued to the animated clock.
     */
    fun renderView(clockView: View, forceRebuildSdf: Boolean = false) {
        val params = PrismGlassConfig.paramsForLockClock()
        if (params == null || !PrismGlassSupport.isClockGlassSettingEnabled(clockView.context) ||
            !clockView.isAttachedToWindow
        ) {
            hideLayerOnly()
            return
        }
        if (giveUp) {
            hideLayerOnly()
            return
        }
        if (attachedView !== clockView) {
            hideLayerOnly()
            attachedView = clockView
            val listener = ViewTreeObserver.OnPreDrawListener {
                attachedView?.let { view ->
                    if (view.isAttachedToWindow) updateLayer(view, force = false)
                }
                true
            }
            preDrawListener = listener
            clockView.viewTreeObserver.addOnPreDrawListener(listener)
            Log.i(TAG, "attach " + clockView.javaClass.simpleName + " " + clockView.width + "x" + clockView.height)
        }
        updateLayer(clockView, force = forceRebuildSdf)
    }

    /**
     * Fluid/custom glyph path used by the unlock flight and ColorOS fluid digits: [drawMask] is
     * rendered into the layer buffer, so the glass follows every frame of the glyph morph.
     */
    fun renderCustomGlyphs(
        hostView: View,
        boundsInSurface: Rect,
        alpha: Float,
        drawMask: (Canvas) -> Unit,
    ): Boolean {
        if (!PrismGlassSupport.isClockGlassSettingEnabled(hostView.context)) {
            hideLayerOnly()
            return false
        }
        val params = PrismGlassConfig.paramsForLockClock() ?: return false
        val a = alpha.coerceIn(0f, 1f)
        if (giveUp || a <= 0.01f || boundsInSurface.width() < 8 || boundsInSurface.height() < 8) {
            hideLayerOnly()
            return false
        }
        val parentSc = hostView.viewRootImpl?.surfaceControl ?: return false
        if (!parentSc.isValid) return false
        val w = boundsInSurface.width()
        val h = boundsInSurface.height()
        if (!ensureLayer(parentSc, w, h)) return false
        val surface = glyphSurface ?: return false
        return runCatching {
            val canvas = surface.lockCanvas(null)
            try {
                canvas.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR)
                drawMask(canvas)
            } finally {
                surface.unlockCanvasAndPost(canvas)
            }
            val doze = if (PrismGlassSupport.isDozing) 1f else PrismGlassSupport.dozeAmount
            val strength = a * (1f - 0.42f * doze) * PrismGlassSupport.lockscreenAlpha
            val darkMode = (hostView.context.resources.configuration.uiMode
                and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
            val applied = applyLayer(
                boundsInSurface.left.toFloat(),
                boundsInSurface.top.toFloat(),
                1f, 1f, w, h, strength.coerceIn(0f, 1f), params,
                hostView.resources.displayMetrics.density,
                darkMode = darkMode,
            )
            if (!applied) {
                noteFailure("custom glyph transaction")
                return@runCatching false
            }
            consecutiveFailures = 0
            restoreHostVisibility()
            true
        }.onFailure {
            Log.w(TAG, "Custom glyph glass failed", it)
            noteFailure("custom glyph")
            release()
            false
        }.getOrDefault(false)
    }

    fun hideLayerOnly() {
        glyphLayer?.let { sc ->
            runCatching {
                val tx = SurfaceControl.Transaction()
                tx.hide(sc).apply()
            }
        }
        restoreHostVisibility()
    }

    fun hideForDoze() = hideLayerOnly()

    fun release() {
        val view = attachedView
        val listener = preDrawListener
        if (view != null && listener != null) {
            runCatching {
                if (view.viewTreeObserver.isAlive) view.viewTreeObserver.removeOnPreDrawListener(listener)
            }
        }
        restoreHostVisibility()
        releaseSurfaceOnly()
        shader?.let { token ->
            runCatching { SurfaceControl.unregisterShader(token) }
                .onFailure { Log.w(TAG, "Could not unregister clock glyph shader", it) }
        }
        shader = null
        attachedView = null
        preDrawListener = null
        consecutiveFailures = 0
    }

    private fun updateLayer(view: View, force: Boolean) {
        val params = PrismGlassConfig.paramsForLockClock() ?: run {
            hideLayerOnly()
            return
        }
        if (giveUp || !PrismGlassSupport.isClockGlassSettingEnabled(view.context) ||
            !view.isAttachedToWindow || view.width < 8 || view.height < 8
        ) {
            hideLayerOnly()
            return
        }
        // The host stays in charge of its own alpha/scale; the glass only mirrors it. A host that is
        // not visible (or has an invisible ancestor) must not produce a floating glass layer.
        val hostAlpha = effectiveHostAlpha(view)
        if (hostAlpha <= 0.01f) {
            hideLayerOnly()
            return
        }
        val strength = if (PrismGlassSupport.isShadeCovered) {
            0f
        } else {
            val doze = if (PrismGlassSupport.isDozing) 1f else PrismGlassSupport.dozeAmount
            // AOD keeps the glass layer alive; keyguard unlock alpha must not blank it during doze.
            val interactive = (view.context.getSystemService(android.content.Context.POWER_SERVICE)
                as? android.os.PowerManager)?.isInteractive ?: true
            val lockAlpha = if (PrismGlassSupport.isDozing || !interactive) 1f else PrismGlassSupport.lockscreenAlpha
            ((1f - 0.42f * doze) * lockAlpha * hostAlpha).coerceIn(0f, 1f)
        }
        if (strength <= 0.01f) {
            hideLayerOnly()
            return
        }
        // Missing / invalid window SurfaceControl is a transient state (window rebuild, rotation,
        // unlock), so it must NOT count towards the failure budget.
        val parentSc = view.viewRootImpl?.surfaceControl ?: run {
            hideLayerOnly()
            return
        }
        if (!parentSc.isValid) {
            hideLayerOnly()
            return
        }
        if (!ensureLayer(parentSc, view.width, view.height)) {
            hideLayerOnly()
            return
        }
        val surface = glyphSurface ?: run {
            hideLayerOnly()
            return
        }
        val maskOk = runCatching {
            val canvas = surface.lockCanvas(null)
            try {
                canvas.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR)
                // The host is hidden with INVISIBLE, so its own alpha is untouched and the mask is
                // drawn exactly as the host would draw itself on screen.
                view.draw(canvas)
            } finally {
                surface.unlockCanvasAndPost(canvas)
            }
            true
        }.onFailure {
            Log.w(TAG, "Clock mask render failed", it)
        }.getOrDefault(false)
        if (!maskOk) {
            noteFailure("mask render")
            hideLayerOnly()
            return
        }
        view.getLocationInSurface(tmpLoc)
        val sx = view.scaleX.coerceAtLeast(0.01f)
        val sy = view.scaleY.coerceAtLeast(0.01f)
        val darkMode = (view.context.resources.configuration.uiMode
            and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
        val applied = applyLayer(
            tmpLoc[0].toFloat(), tmpLoc[1].toFloat(), sx, sy,
            view.width, view.height, strength, params, view.resources.displayMetrics.density,
            darkMode = darkMode,
        )
        if (!applied) {
            noteFailure("layer transaction")
            hideLayerOnly()
            return
        }
        consecutiveFailures = 0
        hideHost(view)
    }

    /** Live alpha of the host including its ancestors; 0 when anything in the chain is hidden. */
    private fun effectiveHostAlpha(view: View): Float {
        // The host we hid ourselves must still count as visible, otherwise the layer would be
        // dropped on the very next frame and the glass would flicker every other frame.
        val hiddenByUs = hiddenView === view
        if (!hiddenByUs && view.visibility != View.VISIBLE) return 0f
        var alpha = view.alpha
        var parent = view.parent
        while (parent is View) {
            if (parent.visibility != View.VISIBLE) return 0f
            alpha *= parent.alpha
            if (alpha <= 0.01f) return 0f
            parent = parent.parent
        }
        return alpha.coerceIn(0f, 1f)
    }

    /**
     * Hides the host without touching its alpha, so host-side alpha/scale animations keep running
     * and the glass strength can follow them. Only called after a frame was successfully shown.
     */
    private fun hideHost(view: View) {
        if (hiddenView !== view) {
            restoreHostVisibility()
            hiddenView = view
            hiddenViewPrevVisibility = view.visibility
        }
        if (view.visibility == View.VISIBLE) view.visibility = View.INVISIBLE
    }

    private fun restoreHostVisibility() {
        val view = hiddenView ?: return
        hiddenView = null
        if (view.visibility == View.INVISIBLE) {
            runCatching { view.visibility = hiddenViewPrevVisibility }
        }
    }

    private fun noteFailure(what: String) {
        consecutiveFailures++
        Log.w(TAG, "clock glass failure ($what) count=$consecutiveFailures")
    }

    private fun applyLayer(
        x: Float,
        y: Float,
        sx: Float,
        sy: Float,
        w: Int,
        h: Int,
        strength: Float,
        params: PrismGlassParams,
        density: Float,
        layerZ: Int = DEFAULT_LAYER_Z,
        darkMode: Boolean = false,
    ): Boolean {
        val sc = glyphLayer ?: return false
        val token = shader ?: SurfaceControl.registerShader(NAME, GLYPH_SHADER)?.also { shader = it }
            ?: return false
        return runCatching {
            val blurPx = (params.blurRadiusDp * density * 0.65f).roundToInt().coerceAtLeast(0)
            val refractionHeight = (params.refractionHeightDp * density * 0.5f)
                .coerceIn(4f * density, 22f * density)
            val refractionAmount = (22f * density * params.refraction).coerceIn(0f, 32f * density)
            val stepPx = (2.0f * density).coerceIn(1.5f, 6.0f)
            val angleRad = Math.toRadians(params.lightAngleDeg.toDouble())
            val lightX = cos(angleRad).toFloat()
            val lightY = sin(angleRad).toFloat()
            val isHl = params.isHyperLight
            val tint = params.tint
            val tintAlpha = if (tint == null) {
                if (isHl) 0f else 0.12f
            } else {
                (Color.alpha(tint) / 255f).coerceIn(0f, 0.45f)
            }
            val tintR = if (tint == null) 1f else Color.red(tint) / 255f
            val tintG = if (tint == null) 1f else Color.green(tint) / 255f
            val tintB = if (tint == null) 1f else Color.blue(tint) / 255f
            val inner = if (isHl) params.innerTint else null
            val innerAlpha = if (inner == null) 0f else (Color.alpha(inner) / 255f).coerceIn(0f, 1f)
            val innerR = if (inner == null) 1f else Color.red(inner) / 255f
            val innerG = if (inner == null) 1f else Color.green(inner) / 255f
            val innerB = if (inner == null) 1f else Color.blue(inner) / 255f
            val borderThicknessPx = (if (isHl) params.borderThicknessDp else 0.75f) * density
            val specStrength = (if (isHl) params.directionalLight else params.edgeHighlight).coerceIn(0f, 1f)
            // 8 float4 uniforms = 128 bytes matching GLYPH_SHADER layout.
            val uniforms = ByteBuffer.allocate(128).order(ByteOrder.nativeOrder())
                // geometry (0..3)
                .putFloat(w.toFloat())
                .putFloat(h.toFloat())
                .putFloat(refractionHeight)
                .putFloat(blurPx.toFloat())
                // optics (4..7): refractionPx, stepPx, depthEffect, chromatic
                .putFloat(refractionAmount)
                .putFloat(stepPx)
                .putFloat(params.depthEffect.coerceIn(0f, 1f))
                .putFloat(params.chromatic.coerceIn(0f, 0.35f))
                // lightSat (8..11): lightX, lightY, saturation, brightness
                .putFloat(lightX)
                .putFloat(lightY)
                .putFloat(params.saturation.coerceIn(0.5f, 2f))
                .putFloat(params.brightness.coerceIn(0.6f, 1.6f))
                // tintColor (12..15)
                .putFloat(tintR)
                .putFloat(tintG)
                .putFloat(tintB)
                .putFloat(tintAlpha)
                // hlCore (16..19): softGlow, reflection, directionalLight, burn
                .putFloat(params.softGlow.coerceIn(0f, 1f))
                .putFloat(params.reflection.coerceIn(0f, 1f))
                .putFloat(params.directionalLight.coerceIn(0f, 1f))
                .putFloat(params.burn.coerceIn(0f, 1f))
                // hlBorder (20..23): specStrength, borderThicknessPx, dynamicBorder, innerAlpha
                .putFloat(specStrength)
                .putFloat(borderThicknessPx)
                .putFloat(if (params.dynamicBorder) 1f else 0f)
                .putFloat(innerAlpha)
                // innerTint (24..27)
                .putFloat(innerR)
                .putFloat(innerG)
                .putFloat(innerB)
                .putFloat(innerAlpha)
                // misc (28..31): darkMode, normalWidthPx, bloomWidthPx, blendStrength
                .putFloat(if (darkMode) 1f else 0f)
                .putFloat(borderThicknessPx)
                .putFloat(0.8f * density)
                .putFloat(if (isHl) params.blendStrength.coerceIn(0f, 1f) else 0f)
                .array()
            val tx = SurfaceControl.Transaction()
            tx.setLayer(sc, layerZ)
                .setPosition(sc, x, y)
                .setMatrix(sc, sx, 0f, 0f, sy)
                .setCrop(sc, Rect(0, 0, w, h))
                .setBackgroundBlurRadius(sc, blurPx)
                .setPostProcess(sc, token, uniforms, SurfaceControl.Transaction.SAMPLE_BEHIND)
                .setAlpha(sc, strength)
                .show(sc)
                .apply()
            true
        }.onFailure {
            Log.w(TAG, "Clock glyph layer transaction failed", it)
        }.getOrDefault(false)
    }

    /**
     * Keeps the layer alive across size changes: the buffer is allocated on a coarse grid and only
     * grows, while the live clock size is applied through `setCrop`. Stretch / flight animations
     * therefore never destroy and recreate the SurfaceControl.
     */
    private fun ensureLayer(parentSc: SurfaceControl, w: Int, h: Int): Boolean {
        val needW = quantize(w)
        val needH = quantize(h)
        if (parent === parentSc && glyphLayer != null && bufferW >= needW && bufferH >= needH) return true
        releaseSurfaceOnly()
        return runCatching {
            val sc = SurfaceControl.Builder()
                .setName(NAME)
                .setParent(parentSc)
                .setBufferSize(needW, needH)
                .setFormat(PixelFormat.TRANSLUCENT)
                .setHidden(true)
                .build()
            glyphLayer = sc
            glyphSurface = Surface(sc)
            parent = parentSc
            bufferW = needW
            bufferH = needH
            true
        }.onFailure {
            Log.w(TAG, "Clock glyph layer creation failed", it)
            noteFailure("layer creation")
        }.getOrDefault(false)
    }

    private fun quantize(value: Int): Int {
        if (value <= 0) return BUFFER_QUANTUM
        val q = ((value + BUFFER_QUANTUM - 1) / BUFFER_QUANTUM) * BUFFER_QUANTUM
        return q.coerceIn(BUFFER_QUANTUM, MAX_BUFFER_SIZE)
    }

    private fun releaseSurfaceOnly() {
        glyphSurface?.release()
        glyphSurface = null
        glyphLayer?.let { sc ->
            runCatching {
                if (sc.isValid) {
                    val tx = SurfaceControl.Transaction()
                    tx.remove(sc).apply()
                }
            }
            sc.release()
        }
        glyphLayer = null
        parent = null
        bufferW = 0
        bufferH = 0
    }

    companion object {
        private const val TAG = "PrismClockGlyphGlass"
        private const val NAME = "PrismClockGlyphGlass"
        /** Consecutive real failures before the glass gives up until the next attach/release. */
        private const val MAX_CONSECUTIVE_FAILURES = 3
        private const val BUFFER_QUANTUM = 128
        private const val MAX_BUFFER_SIZE = 4096
        private const val DEFAULT_LAYER_Z = 1

        internal val GLYPH_SHADER = """
            uniform shader inLayer;
            uniform shader inMask;
            uniform float4 geometry;
            uniform float4 optics;
            uniform float4 lightSat;
            uniform float4 tintColor;
            uniform float4 hlCore;
            uniform float4 hlBorder;
            uniform float4 innerTint;
            uniform float4 misc;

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
            // Same HyperLight highlight-glass palette as the QS Region Glass.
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
            float circleMap(float x) {
                float c = clamp(x, 0.0, 0.9995);
                return 1.0 - sqrt(1.0 - c * c);
            }

            half4 main(float2 coord) {
                float2 size = max(geometry.xy, float2(2.0));
                float centerA = float(inMask.eval(coord).a);
                if (centerA < 0.006) {
                    return half4(0.0);
                }
                float stepPx = max(optics.y, 1.0);
                float aL = float(inMask.eval(clamp(coord - float2(stepPx, 0.0), float2(0.0), size - 1.0)).a);
                float aR = float(inMask.eval(clamp(coord + float2(stepPx, 0.0), float2(0.0), size - 1.0)).a);
                float aT = float(inMask.eval(clamp(coord - float2(0.0, stepPx), float2(0.0), size - 1.0)).a);
                float aB = float(inMask.eval(clamp(coord + float2(0.0, stepPx), float2(0.0), size - 1.0)).a);
                float2 grad = float2(aL - aR, aT - aB);
                float gradLen = length(grad);
                float2 normal = gradLen > 0.002 ? (grad / gradLen) : float2(0.0, -1.0);
                float edgeFactor = clamp(gradLen * 1.65, 0.0, 1.0);

                float refractionPx = optics.x;
                float chromatic = optics.w;
                float2 refracted = clamp(
                    coord - normal * refractionPx * (0.30 + 0.70 * edgeFactor),
                    float2(0.0), size - 1.0
                );
                half3 bg;
                if (chromatic > 0.002 && edgeFactor > 0.08) {
                    float2 disp = normal * refractionPx * chromatic * 0.55 * edgeFactor;
                    half r = inLayer.eval(clamp(refracted + disp, float2(0.0), size - 1.0)).r;
                    half g = inLayer.eval(refracted).g;
                    half b = inLayer.eval(clamp(refracted - disp, float2(0.0), size - 1.0)).b;
                    bg = half3(r, g, b);
                } else {
                    bg = inLayer.eval(refracted).rgb;
                }

                float darkMode = misc.x;
                float blendStrength = misc.w;
                half3 c = hyperLightPalette(bg, darkMode, blendStrength);
                // Tint / inner tint on top of the highlight-glass palette.
                c = mix(c, tintColor.rgb, half(tintColor.a));
                c = mix(c, innerTint.rgb, half(innerTint.a));
                float lum = dot(c, half3(0.213, 0.715, 0.072));
                c = mix(half3(lum), c, half(lightSat.z));
                c = clamp(c * half(lightSat.w), half3(0.0), half3(1.0));

                float2 lightDir = normalize(lightSat.xy);
                float bevel = clamp(dot(normal, lightDir), 0.0, 1.0);
                float backBevel = clamp(dot(normal, -lightDir), 0.0, 1.0);
                float spec = hlBorder.x * (pow(bevel, 1.6) * 0.65 + pow(backBevel, 2.2) * 0.30)
                    * (0.35 + 0.65 * edgeFactor);
                c = clamp(c + half3(spec), half3(0.0), half3(1.0));
                c = clamp(c + half3(hlCore.x * 0.16), half3(0.0), half3(1.0));
                c = clamp(c + half3(hlCore.y * 0.10 * edgeFactor), half3(0.0), half3(1.0));
                c = clamp(c * half(1.0 + hlCore.w * 0.22 * edgeFactor), half3(0.0), half3(1.0));

                float outA = clamp(centerA, 0.0, 1.0);
                return half4(c * half(outA), half(outA));
            }
        """.trimIndent()
    }
}

internal fun resolveQsGlassBounds(root: View, outRect: Rect): Boolean {
    val panel = root.findViewById<View>(R.id.quick_settings_panel)
    val target = panel ?: root.findViewById<View>(R.id.qs_frame) ?: return false
    if (!target.getLocalVisibleRect(outRect) || outRect.isEmpty) return false
    val loc = IntArray(2)
    target.getLocationInSurface(loc)
    outRect.offset(loc[0], loc[1])
    if (panel == null) {
        val density = root.resources.displayMetrics.density
        val insetX = (12f * density).roundToInt()
        val insetTop = (44f * density).roundToInt()
        val insetBottom = (16f * density).roundToInt()
        if (outRect.width() > insetX * 4 && outRect.height() > insetTop + insetBottom + 100) {
            outRect.inset(insetX, 0)
            outRect.top += insetTop
            outRect.bottom -= insetBottom
        }
    }
    return !outRect.isEmpty
}

internal fun viewRectInSurface(view: View, out: Rect): Boolean {
    if (!view.isAttachedToWindow || view.width <= 0 || view.height <= 0) return false
    if (view.visibility != View.VISIBLE) return false
    val loc = IntArray(2)
    view.getLocationInSurface(loc)
    val scaledW = (view.width * view.scaleX).roundToInt()
    val scaledH = (view.height * view.scaleY).roundToInt()
    if (scaledW <= 0 || scaledH <= 0) return false
    out.set(loc[0], loc[1], loc[0] + scaledW, loc[1] + scaledH)
    return !out.isEmpty
}

internal fun findLockClockView(root: View): View? {
    val stack = ArrayDeque<View>()
    stack.addLast(root)
    var best: View? = null
    var bestShown: View? = null
    while (stack.isNotEmpty()) {
        val view = stack.removeLast()
        val name = view.javaClass.simpleName
        val sized = view.width > 0 && view.height > 0
        if (name.contains("Clock", ignoreCase = true) && sized) {
            val current = best
            if (current == null || view.width * view.height > current.width * current.height) best = view
            if (view.visibility == View.VISIBLE) {
                val shown = bestShown
                if (shown == null || view.width * view.height > shown.width * shown.height) {
                    bestShown = view
                }
            }
        }
        if (view is ViewGroup && view.childCount > 0) {
            for (index in 0 until view.childCount) stack.addLast(view.getChildAt(index))
        }
    }
    return bestShown ?: best
}

/**
 * Single-owner manager for universal Kyant0 SDF glyph liquid glass across ALL lock-screen clocks
 * (AOSP FlexClock, ColorOS FluidDigits, and all 94 Penguin ClockStyle faces).
 *
 * Guarantees at most ONE [PrismClockGlyphGlass] SurfaceControl exists at any instant so multiple
 * clocks can never stack, race, or flash over each other.
 */
object PrismGlassSupport {
    private const val TAG = "PrismGlassSupport"
    const val KEY_CLOCK_LIQUID_GLASS = "lock_screen_clock_liquid_glass"

    private val activeGlyph = PrismClockGlyphGlass()
    private var activeView: View? = null
    @Volatile private var fluidOwnsLockClock = false
    @Volatile var isShadeCovered: Boolean = false
        private set
    @Volatile var isDozing: Boolean = false
        private set
    @Volatile var dozeAmount: Float = 0f
        private set
    @Volatile var lockscreenAlpha: Float = 1f
        private set

    fun setLockscreenAlpha(alpha: Float) {
        val clamped = alpha.coerceIn(0f, 1f)
        if (kotlin.math.abs(lockscreenAlpha - clamped) < 0.005f) return
        lockscreenAlpha = clamped
        val interactive = activeView?.let { view ->
            (view.context.getSystemService(android.content.Context.POWER_SERVICE)
                as? android.os.PowerManager)?.isInteractive ?: true
        } ?: true
        if (clamped <= 0.02f && !isDozing && interactive) {
            activeGlyph.hideLayerOnly()
        } else if (!isShadeCovered && !fluidOwnsLockClock && PrismGlassConfig.lockEnabled()) {
            activeView?.let { v ->
                if (v.isAttachedToWindow) activeGlyph.renderView(v, forceRebuildSdf = false)
            }
        }
    }

    fun isClockGlassSettingEnabled(context: android.content.Context): Boolean =
        runCatching {
            android.provider.Settings.Secure.getIntForUser(
                context.contentResolver,
                KEY_CLOCK_LIQUID_GLASS,
                1,
                android.os.UserHandle.USER_CURRENT,
            ) != 0
        }.getOrDefault(true)

    fun setLockscreenVisibility(
        shadeCovered: Boolean,
        isDozing: Boolean,
        dozeAmount: Float = if (isDozing) 1f else 0f,
    ) {
        val clampedDoze = dozeAmount.coerceIn(0f, 1f)
        if (this.isShadeCovered == shadeCovered && this.isDozing == isDozing &&
            kotlin.math.abs(this.dozeAmount - clampedDoze) < 0.005f
        ) return
        this.isShadeCovered = shadeCovered
        this.isDozing = isDozing
        this.dozeAmount = clampedDoze
        if (!fluidOwnsLockClock && PrismGlassConfig.lockEnabled()) {
            activeView?.let { v ->
                if (v.isAttachedToWindow) activeGlyph.renderView(v, forceRebuildSdf = false)
            }
        }
    }

    init {
        PrismGlassConfig.registerListener {
            if (!PrismGlassConfig.lockEnabled() || isShadeCovered) {
                activeGlyph.release()
            } else if (!fluidOwnsLockClock) {
                activeView?.let { v ->
                    if (v.isAttachedToWindow) activeGlyph.renderView(v, forceRebuildSdf = true)
                }
            }
        }
    }

    fun renderFluidClockGlyphs(
        hostView: View,
        boundsInSurface: Rect,
        alpha: Float,
        drawMask: (Canvas) -> Unit,
    ): Boolean {
        if (!PrismGlassConfig.lockEnabled() || isShadeCovered) {
            releaseFluidClockGlyphs()
            return false
        }
        if (!fluidOwnsLockClock) {
            activeGlyph.release()
            activeView = null
            fluidOwnsLockClock = true
        }
        return activeGlyph.renderCustomGlyphs(hostView, boundsInSurface, alpha, drawMask)
    }

    fun releaseFluidClockGlyphs() {
        if (fluidOwnsLockClock) {
            fluidOwnsLockClock = false
            activeGlyph.release()
        }
    }

    /** Re-evaluate the per-clock glass switch without waiting for a style/attach change. */
    fun refreshClockGlass() {
        val view = activeView ?: return
        if (!isClockGlassSettingEnabled(view.context)) {
            activeGlyph.release()
            activeView = null
            fluidOwnsLockClock = false
        } else if (!fluidOwnsLockClock && !isShadeCovered && view.isAttachedToWindow) {
            activeGlyph.renderView(view, forceRebuildSdf = true)
        }
    }

    @Deprecated("No-op: single-owner attachToClock replaces heuristic shade scraping")
    fun attachLockToShade(@Suppress("UNUSED_PARAMETER") shade: View) = Unit

    @Deprecated("No-op: single-owner detach replaces heuristic shade scraping")
    fun detachLock() = Unit

    fun attachToClock(view: View) {
        if (!PrismGlassConfig.lockEnabled() || fluidOwnsLockClock || isShadeCovered) {
            if (activeView === view) detach(view)
            return
        }
        // If custom Penguin clock style is active, do not let AOSP FlexClock steal the single glass layer.
        val isCustomStyle = runCatching {
            android.provider.Settings.Secure.getIntForUser(
                view.context.contentResolver,
                "lock_screen_custom_clock_style",
                0,
                android.os.UserHandle.USER_CURRENT,
            ) != 0
        }.getOrDefault(false)
        val incomingPriority = hostPriority(view)
        if (isCustomStyle && incomingPriority < PRIORITY_CLOCK_STYLE) {
            if (activeView === view) detach(view)
            return
        }
        val current = activeView
        if (current != null && current !== view) {
            // Never tear down a healthy owner for a lower-or-equal priority host: that swap is what
            // made the clock glass appear and disappear on style / attach races.
            val currentUsable = isUsableHost(current)
            if (currentUsable && hostPriority(current) >= incomingPriority) {
                Log.i(TAG, "keep owner " + current.javaClass.simpleName + " over " + view.javaClass.simpleName)
                return
            }
            activeGlyph.release()
            activeView = null
        }
        if (activeView !== view) {
            activeGlyph.release()
            activeView = view
        }
        activeGlyph.renderView(view, forceRebuildSdf = true)
    }

    private const val PRIORITY_CLOCK_STYLE = 2
    private const val PRIORITY_OTHER = 1

    /** `ClockStyle` (and anything inside it) owns the layer over the stock AOSP large clock. */
    private fun hostPriority(view: View): Int {
        if (view.javaClass.simpleName == "ClockStyle") return PRIORITY_CLOCK_STYLE
        val insideClockStyle = generateSequence(view.parent) { (it as? View)?.parent }
            .any { it is View && it.javaClass.simpleName == "ClockStyle" }
        return if (insideClockStyle) PRIORITY_CLOCK_STYLE else PRIORITY_OTHER
    }

    private fun isUsableHost(view: View): Boolean =
        runCatching {
            view.isAttachedToWindow && view.visibility == View.VISIBLE && view.width > 0 && view.height > 0
        }.getOrDefault(false)

    fun detach(view: View) {
        Log.i(TAG, "detach view=" + view.javaClass.simpleName + " active=" + activeView?.javaClass?.simpleName)
        if (activeView === view) {
            activeGlyph.release()
            activeView = null
        }
    }
}
