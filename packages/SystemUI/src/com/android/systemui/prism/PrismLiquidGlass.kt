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
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.PorterDuff
import android.graphics.Rect
import android.graphics.Shader
import android.graphics.drawable.BitmapDrawable
import android.os.IBinder
import android.os.SystemClock
import android.os.UserHandle
import android.provider.Settings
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
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import org.json.JSONObject

/**
 * Optics of a Prism liquid-glass surface, mirrored from `Settings.Secure.prism_glass_json`
 * or `/data/system/prism/active/glass.json`.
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
    val blendStrength: Float = 0.35f,
    val qs: Boolean = true,
    val lock: Boolean = true,
    val volumePanel: Boolean = true,
    val powerMenu: Boolean = true,
    val dynamicBar: Boolean = true,
    val qsOverride: SurfaceOverride? = null,
    val lockClockOverride: SurfaceOverride? = null,
    val volumePanelOverride: SurfaceOverride? = null,
    val powerMenuOverride: SurfaceOverride? = null,
    val dynamicBarOverride: SurfaceOverride? = null,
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
    @Volatile private var cached: PrismGlassParams? = PrismGlassParams()
    private val listeners = mutableSetOf<() -> Unit>()

    fun params(): PrismGlassParams? {
        val now = SystemClock.uptimeMillis()
        if (now - lastCheckMs < CHECK_INTERVAL_MS && (lastModified != -1L || lastSecure != null)) {
            return cached
        }
        lastCheckMs = now
        val secure = runCatching {
            appContext?.let {
                Settings.Secure.getStringForUser(
                    it.contentResolver,
                    SECURE_KEY,
                    UserHandle.USER_CURRENT,
                )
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

    fun paramsForDynamicBar(): PrismGlassParams? {
        val base = params() ?: return null
        if (!base.enabled || !base.dynamicBar) return null
        return base.resolved(base.dynamicBarOverride)
    }

    fun qsEnabled(): Boolean = paramsForQs() != null

    fun lockEnabled(): Boolean = paramsForLockClock() != null

    fun volumePanelEnabled(): Boolean = paramsForVolumePanel() != null

    fun powerMenuEnabled(): Boolean = paramsForPowerMenu() != null

    fun dynamicBarEnabled(): Boolean = paramsForDynamicBar() != null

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
        dynamicBar = json.optBoolean("dynamicBar", true),
        qsOverride = parseOverride(json.optJSONObject("qsOverride")),
        lockClockOverride = parseOverride(json.optJSONObject("lockClockOverride")),
        volumePanelOverride = parseOverride(json.optJSONObject("volumePanelOverride")),
        powerMenuOverride = parseOverride(json.optJSONObject("powerMenuOverride")),
        dynamicBarOverride = parseOverride(json.optJSONObject("dynamicBarOverride")),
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
 * Renders a stock Kyant0 liquid-glass surface behind a container rect.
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

                half lum = dot(color.rgb, half3(0.213, 0.715, 0.072));
                color.rgb = clamp(mix(half3(lum), color.rgb, half(saturation)), half3(0.0), half3(1.0));
                color.rgb = mix(color.rgb, tintColor.rgb, half(tintColor.a));

                float insideDist = max(-sd, 0.0);
                float rimMask = 1.0 - smoothstep(0.0, 2.2, insideDist);
                float hIntensity = abs(dot(sdGrad, lightNormal)) * edgeHighlight * rimMask;
                color.rgb = clamp(color.rgb + half3(hIntensity, hIntensity, hIntensity), half3(0.0), half3(1.0));

                return color;
            }
        """.trimIndent()
    }
}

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
 * Real-scene dual-style (Kyant0 + QS-aligned HyperLight) 3-ring bevel glyph liquid glass for ALL
 * lock-screen clock styles (AOSP FlexClock, ColorOS FluidDigits and all Penguin `ClockStyle` faces).
 */
internal class PrismClockGlyphGlass {
    private var attachedView: View? = null
    private var preDrawListener: ViewTreeObserver.OnPreDrawListener? = null
    private var pendingAttachView: View? = null
    private var pendingAttachListener: View.OnAttachStateChangeListener? = null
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

    fun isHostHidden(view: View): Boolean = hiddenView === view

    private val giveUp: Boolean
        get() = consecutiveFailures >= MAX_CONSECUTIVE_FAILURES

    private fun clearPendingAttach() {
        val v = pendingAttachView
        val l = pendingAttachListener
        pendingAttachView = null
        pendingAttachListener = null
        if (v != null && l != null) {
            v.removeOnAttachStateChangeListener(l)
        }
    }

    fun renderView(clockView: View, forceRebuildSdf: Boolean = false) {
        val params = PrismGlassConfig.paramsForLockClock()
        if (params == null || !PrismGlassSupport.isClockGlassSettingEnabled(clockView.context)) {
            clearPendingAttach()
            hideLayerOnly()
            return
        }
        if (!clockView.isAttachedToWindow) {
            hideLayerOnly()
            if (pendingAttachView !== clockView) {
                clearPendingAttach()
                val listener = object : View.OnAttachStateChangeListener {
                    override fun onViewAttachedToWindow(v: View) {
                        clearPendingAttach()
                        renderView(v, forceRebuildSdf = true)
                    }
                    override fun onViewDetachedFromWindow(v: View) {
                        clearPendingAttach()
                    }
                }
                pendingAttachView = clockView
                pendingAttachListener = listener
                clockView.addOnAttachStateChangeListener(listener)
            }
            return
        }
        clearPendingAttach()
        if (giveUp) {
            hideLayerOnly()
            return
        }
        if (attachedView !== clockView) {
            val prevView = attachedView
            val prevListener = preDrawListener
            if (prevView != null && prevListener != null) {
                runCatching {
                    if (prevView.viewTreeObserver.isAlive) {
                        prevView.viewTreeObserver.removeOnPreDrawListener(prevListener)
                    }
                }
            }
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
        }
        updateLayer(clockView, force = forceRebuildSdf)
    }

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
            val strength = a * (1f - 0.35f * doze) * PrismGlassSupport.lockscreenAlpha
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
            Log.e(TAG, "Custom glyph glass failed", it)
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
        clearPendingAttach()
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
        val hostAlpha = effectiveHostAlpha(view)
        if (hostAlpha <= 0.01f) {
            hideLayerOnly()
            return
        }
        val strength = if (PrismGlassSupport.isShadeCovered) {
            0f
        } else {
            val doze = if (PrismGlassSupport.isDozing) 1f else PrismGlassSupport.dozeAmount
            val interactive = (view.context.getSystemService(Context.POWER_SERVICE)
                as? android.os.PowerManager)?.isInteractive ?: true
            val lockAlpha = if (PrismGlassSupport.isDozing || !interactive) 1f else PrismGlassSupport.lockscreenAlpha
            ((1f - 0.35f * doze) * lockAlpha * hostAlpha).coerceIn(0f, 1f)
        }
        if (strength <= 0.01f) {
            hideLayerOnly()
            return
        }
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
                view.draw(canvas)
            } finally {
                surface.unlockCanvasAndPost(canvas)
            }
            true
        }.onFailure {
            Log.e(TAG, "Clock mask render failed", it)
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

    private fun effectiveHostAlpha(view: View): Float {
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
        Log.e(TAG, "clock glass failure ($what) count=$consecutiveFailures")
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
        val token = shader ?: runCatching {
            SurfaceControl.registerShader(NAME, GLYPH_SHADER)
        }.onFailure {
            Log.e(TAG, "registerShader($NAME) threw", it)
        }.getOrNull()?.also { shader = it } ?: run {
            Log.e(TAG, "registerShader($NAME) returned null")
            return false
        }
        return runCatching {
            val blurPx = (params.blurRadiusDp * density * 0.70f).roundToInt().coerceAtLeast(1)
            val refractionHeight = (params.refractionHeightDp * density * 0.55f)
                .coerceIn(4f * density, 24f * density)
            val refractionAmount = (26f * density * params.refraction).coerceIn(0f, 38f * density)
            val stepPx = (2.0f * density).coerceIn(1.5f, 6.0f)
            val angleRad = Math.toRadians(params.lightAngleDeg.toDouble())
            val lightX = cos(angleRad).toFloat()
            val lightY = sin(angleRad).toFloat()
            val isHl = params.isHyperLight
            val tint = params.tint
            val tintAlpha = if (tint == null) {
                if (isHl) 0.08f else 0.14f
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
            // 8 float4 uniforms = 128 bytes matching dual-style 3-ring bevel GLYPH_SHADER.
            val uniforms = ByteBuffer.allocate(128).order(ByteOrder.nativeOrder())
                .putFloat(w.toFloat())
                .putFloat(h.toFloat())
                .putFloat(refractionHeight)
                .putFloat(if (isHl) 1f else 0f)
                .putFloat(refractionAmount)
                .putFloat(stepPx)
                .putFloat(params.depthEffect.coerceIn(0f, 1f))
                .putFloat(params.chromatic.coerceIn(0f, 0.35f))
                .putFloat(lightX)
                .putFloat(lightY)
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
                .putFloat(borderThicknessPx)
                .putFloat(if (params.dynamicBorder) 1f else 0f)
                .putFloat(innerAlpha)
                .putFloat(innerR)
                .putFloat(innerG)
                .putFloat(innerB)
                .putFloat(innerAlpha)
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
            Log.e(TAG, "Clock glyph layer transaction failed", it)
        }.getOrDefault(false)
    }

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
            Log.e(TAG, "Clock glyph layer creation failed", it)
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
        private const val MAX_CONSECUTIVE_FAILURES = 3
        private const val BUFFER_QUANTUM = 128
        private const val MAX_BUFFER_SIZE = 4096
        private const val DEFAULT_LAYER_Z = 1

        // Dual-style (Kyant0 + QS-aligned HyperLight) 3-ring bevel 2-child real-scene glyph shader.
        // Adreno-safe: all pow() bases guarded > 0.0001 to prevent NaN on Snapdragon GPUs.
        internal val GLYPH_SHADER = """
            uniform shader inLayer;
            uniform shader inMask;
            uniform float4 geometry;  // (w, h, refractionHeight, styleMode: 0=kyant, 1=hyperlight)
            uniform float4 optics;    // (refractionPx, stepPx, depthEffect, chromatic)
            uniform float4 lightSat;  // (cos(angle), sin(angle), saturation, brightness)
            uniform float4 tintColor; // (r, g, b, a)
            uniform float4 hlCore;    // (softGlow, reflection, directionalLight, burn)
            uniform float4 hlBorder;  // (edgeHighlight, borderThicknessPx, dynamicBorder, innerAlpha)
            uniform float4 innerTint; // (r, g, b, a)
            uniform float4 misc;      // (darkMode, normalWidthPx, bloomWidthPx, blendStrength)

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
                float2 size = max(geometry.xy, float2(2.0));
                float2 maxPt = size - 1.0;
                float styleMode = geometry.w;
                float centerA = float(inMask.eval(clamp(coord, float2(0.0), maxPt)).a);
                if (centerA < 0.008) {
                    return half4(0.0);
                }

                // 3-ring multi-radius bevel reconstruction across the entire digit stroke
                float s1 = max(optics.y, 1.5);
                float s2 = s1 * 2.5;
                float s3 = s1 * 5.0;

                float aL1 = float(inMask.eval(clamp(coord - float2(s1, 0.0), float2(0.0), maxPt)).a);
                float aR1 = float(inMask.eval(clamp(coord + float2(s1, 0.0), float2(0.0), maxPt)).a);
                float aT1 = float(inMask.eval(clamp(coord - float2(0.0, s1), float2(0.0), maxPt)).a);
                float aB1 = float(inMask.eval(clamp(coord + float2(0.0, s1), float2(0.0), maxPt)).a);

                float aL2 = float(inMask.eval(clamp(coord - float2(s2, 0.0), float2(0.0), maxPt)).a);
                float aR2 = float(inMask.eval(clamp(coord + float2(s2, 0.0), float2(0.0), maxPt)).a);
                float aT2 = float(inMask.eval(clamp(coord - float2(0.0, s2), float2(0.0), maxPt)).a);
                float aB2 = float(inMask.eval(clamp(coord + float2(0.0, s2), float2(0.0), maxPt)).a);

                float aL3 = float(inMask.eval(clamp(coord - float2(s3, 0.0), float2(0.0), maxPt)).a);
                float aR3 = float(inMask.eval(clamp(coord + float2(s3, 0.0), float2(0.0), maxPt)).a);
                float aT3 = float(inMask.eval(clamp(coord - float2(0.0, s3), float2(0.0), maxPt)).a);
                float aB3 = float(inMask.eval(clamp(coord + float2(0.0, s3), float2(0.0), maxPt)).a);

                float2 g1 = float2(aL1 - aR1, aT1 - aB1);
                float2 g2 = float2(aL2 - aR2, aT2 - aB2);
                float2 g3 = float2(aL3 - aR3, aT3 - aB3);
                float2 smoothGrad = g1 * 0.50 + g2 * 0.35 + g3 * 0.15;
                float gradLen = length(smoothGrad);
                float2 normal = gradLen > 0.002 ? (smoothGrad / gradLen) : float2(0.0, -1.0);

                // Sharp 2dp specular rim + smooth broad bevel curvature across the full stroke
                float sharpRim = clamp(length(g1) * 1.45, 0.0, 1.0);
                float avgOuter = (aL2 + aR2 + aT2 + aB2 + aL3 + aR3 + aT3 + aB3) * 0.125;
                float bevelDepth = clamp((1.0 - avgOuter) * 1.35, 0.0, 1.0);

                float refractionPx = optics.x;
                float chromatic = optics.w;
                float bendFactor = 0.25 + 0.75 * bevelDepth;
                float2 refracted = clamp(
                    coord - normal * refractionPx * bendFactor,
                    float2(0.0), maxPt
                );
                float3 bg;
                if (chromatic > 0.002 && bevelDepth > 0.05) {
                    float2 disp = normal * refractionPx * chromatic * 0.65 * bevelDepth;
                    float r = float(inLayer.eval(clamp(refracted + disp, float2(0.0), maxPt)).r);
                    float g = float(inLayer.eval(refracted).g);
                    float b = float(inLayer.eval(clamp(refracted - disp, float2(0.0), maxPt)).b);
                    bg = float3(r, g, b);
                } else {
                    bg = float3(inLayer.eval(refracted).rgb);
                }

                float2 lightDir = normalize(lightSat.xy);
                float saturation = lightSat.z;
                float brightness = lightSat.w;

                float3 c = mix(float3(dot(bg, float3(0.213, 0.715, 0.072))), bg, saturation);

                if (styleMode >= 0.5) {
                    float darkMode = misc.x;
                    float blendStrength = clamp(misc.w, 0.0, 1.0);
                    float dynamicBorder = hlBorder.z;

                    c = hyperLightPalette(c, darkMode, blendStrength);
                    c = clamp(c * brightness, float3(0.0), float3(1.0));

                    float2 normPos = (coord - size * 0.5) / max(size * 0.5, float2(1.0));
                    float radialGlow = clamp(1.0 - length(normPos * float2(0.85, 1.0)) * 0.72, 0.0, 1.0);
                    c += float3(0.14 * hlCore.x * radialGlow);

                    float sheen = clamp(dot(normPos, -lightDir) * 0.5 + 0.5, 0.0, 1.0);
                    c += float3(0.14 * hlCore.y * smoothstep(0.20, 1.0, sheen));

                    c = mix(c, float3(tintColor.rgb), clamp(tintColor.a, 0.0, 1.0));
                    float centerMask = clamp(1.0 - length(normPos), 0.0, 1.0);
                    c = mix(c, float3(innerTint.rgb),
                            clamp(innerTint.a, 0.0, 1.0) * (0.35 + 0.65 * centerMask));

                    float burn = clamp(hlCore.w, 0.0, 1.0);
                    c = clamp(c + burn * 0.35 * smoothstep(0.38, 1.0, c),
                              float3(0.0), float3(1.0));

                    float2 light2 = dynamicBorder >= 0.5
                        ? float2(lightDir.x * 0.85 - lightDir.y * 0.53,
                                 lightDir.x * 0.53 + lightDir.y * 0.85)
                        : float2(0.47, 0.88);
                    float d1 = max(dot(normal, lightDir), 0.0);
                    float d2 = max(dot(normal, light2), 0.0);
                    float lobe1 = (d1 > 0.0001 ? pow(d1, 1.2) : 0.0) * 0.65;
                    float lobe2 = (d2 > 0.0001 ? pow(d2, 1.6) : 0.0) * 0.38;
                    float rimIntensity = clamp(hlCore.z, 0.0, 1.0)
                        * (sharpRim * (lobe1 + lobe2) + bevelDepth * 0.14 + 0.06);
                    c += float3(rimIntensity);
                } else {
                    c = mix(c, float3(tintColor.rgb), clamp(tintColor.a, 0.0, 1.0));
                    float lobe = abs(dot(normal, lightDir));
                    c += float3(clamp(hlBorder.x, 0.0, 1.0) * (lobe * sharpRim * 0.82 + bevelDepth * 0.12));
                }

                c = clamp(c, float3(0.0), float3(1.0));
                float outA = clamp(centerA, 0.0, 1.0);
                return half4(half3(c) * half(outA), half(outA));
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
 * Single-owner manager for universal dual-style (Kyant0 + HyperLight) glyph liquid glass across
 * ALL lock-screen clocks (AOSP FlexClock, ColorOS FluidDigits, and all 94 Penguin ClockStyle faces).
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

    fun isHiddenByGlass(view: View): Boolean = activeGlyph.isHostHidden(view)

    fun hideClockGlassForHandoff() {
        activeGlyph.hideLayerOnly()
    }

    fun setLockscreenAlpha(alpha: Float) {
        val clamped = alpha.coerceIn(0f, 1f)
        if (kotlin.math.abs(lockscreenAlpha - clamped) < 0.005f) return
        lockscreenAlpha = clamped
        val interactive = activeView?.let { view ->
            (view.context.getSystemService(Context.POWER_SERVICE)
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

    fun isClockGlassSettingEnabled(context: Context): Boolean =
        runCatching {
            Settings.Secure.getIntForUser(
                context.contentResolver,
                KEY_CLOCK_LIQUID_GLASS,
                1,
                UserHandle.USER_CURRENT,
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
        if (shadeCovered) {
            activeGlyph.hideLayerOnly()
        } else if (!fluidOwnsLockClock && PrismGlassConfig.lockEnabled()) {
            activeView?.let { v ->
                if (v.isAttachedToWindow) activeGlyph.renderView(v, forceRebuildSdf = false)
            }
        }
    }

    init {
        PrismGlassConfig.registerListener {
            if (!PrismGlassConfig.lockEnabled() || isShadeCovered) {
                activeGlyph.hideLayerOnly()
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

    fun refreshClockGlass() {
        val view = activeView ?: return
        if (!isClockGlassSettingEnabled(view.context)) {
            activeGlyph.hideLayerOnly()
        } else if (!fluidOwnsLockClock && !isShadeCovered && view.isAttachedToWindow) {
            activeGlyph.renderView(view, forceRebuildSdf = true)
        }
    }

    @Deprecated("No-op: single-owner attachToClock replaces heuristic shade scraping")
    fun attachLockToShade(@Suppress("UNUSED_PARAMETER") shade: View) = Unit

    @Deprecated("No-op: single-owner detach replaces heuristic shade scraping")
    fun detachLock() = Unit

    fun attachToClock(view: View) {
        if (fluidOwnsLockClock) {
            return
        }
        val isCustomStyle = runCatching {
            Settings.Secure.getIntForUser(
                view.context.contentResolver,
                "lock_screen_custom_clock_style",
                0,
                UserHandle.USER_CURRENT,
            ) != 0
        }.getOrDefault(false)
        val incomingPriority = hostPriority(view)
        if (isCustomStyle && incomingPriority < PRIORITY_CLOCK_STYLE) {
            if (activeView === view) detach(view)
            return
        }
        val current = activeView
        if (current != null && current !== view) {
            val currentUsable = isUsableHost(current)
            if (currentUsable && hostPriority(current) >= incomingPriority) {
                return
            }
            activeGlyph.release()
            activeView = null
        }
        // Always retain activeView even if isShadeCovered is transiently true during lock entry,
        // so the moment setLockscreenVisibility(shadeCovered = false) arrives, glass activates!
        if (activeView !== view) {
            activeGlyph.release()
            activeView = view
        }
        if (!PrismGlassConfig.lockEnabled() || isShadeCovered) {
            activeGlyph.hideLayerOnly()
            return
        }
        activeGlyph.renderView(view, forceRebuildSdf = true)
    }

    private const val PRIORITY_CLOCK_STYLE = 2
    private const val PRIORITY_OTHER = 1

    private fun hostPriority(view: View): Int {
        if (view.javaClass.simpleName == "ClockStyle") return PRIORITY_CLOCK_STYLE
        val insideClockStyle = generateSequence(view.parent) { (it as? View)?.parent }
            .any { it is View && it.javaClass.simpleName == "ClockStyle" }
        return if (insideClockStyle) PRIORITY_CLOCK_STYLE else PRIORITY_OTHER
    }

    private fun isUsableHost(view: View): Boolean =
        runCatching {
            view.isAttachedToWindow &&
                (view.visibility == View.VISIBLE || isHiddenByGlass(view)) &&
                view.width > 0 && view.height > 0
        }.getOrDefault(false)

    fun detach(view: View) {
        if (activeView === view) {
            activeGlyph.release()
            activeView = null
        }
    }
}
