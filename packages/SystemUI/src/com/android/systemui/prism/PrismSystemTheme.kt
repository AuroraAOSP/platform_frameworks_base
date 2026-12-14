// SPDX-License-Identifier: Apache-2.0
package com.android.systemui.prism

import android.content.Context
import android.os.SystemClock
import android.provider.Settings
import android.os.VibrationEffect
import android.util.Log
import java.io.File
import org.json.JSONObject

/**
 * Readers for the system channels that the Prism bridge stages under `/data/system/prism/active`.
 *
 * The bridge (AuroraPrismStudio) unpacks a `.prism` pack into a world-readable snapshot and bumps
 * `generation.txt`; SystemUI deliberately does not link the Prism runtime, so every consumer here
 * parses the small staged JSON documents directly. All values are clamped again on this side and a
 * missing or malformed document simply yields `null` (native behaviour). Nothing here runs when
 * the snapshot is absent or `safe_mode.flag` is present.
 */
object PrismSystemTheme {
    private const val TAG = "PrismSystemTheme"

    const val ROOT = "/data/system/prism"
    const val ACTIVE = "$ROOT/active"
    const val SECURE_MOTION_JSON = "aurora_prism_motion_json"

    private val safeModeFlag = File(ROOT, "safe_mode.flag")
    private val generationFile = File(ROOT, "generation.txt")

    data class QsHeader(
        val image: File? = null,
        val daylight: Map<String, File> = emptyMap(),
        val heightDp: Int = 148,
        val scrimAlpha: Float = 0.28f,
        val blurRadiusDp: Float = 0f,
    ) {
        /** Picks the image for [hour] (0-23) honouring the `daylight` buckets. */
        fun imageForHour(hour: Int): File? {
            val bucket =
                when (hour) {
                    in 6..11 -> "morning"
                    in 12..17 -> "afternoon"
                    in 18..21 -> "evening"
                    else -> "night"
                }
            return daylight[bucket] ?: image
        }
    }

    data class Udfps(
        val icon: File? = null,
        val frames: List<File> = emptyList(),
        val frameDurationMs: Int = 33,
        val sizeDp: Int = 64,
    )

    data class HapticStep(val primitive: Int, val scale: Float, val delayMs: Int)

    data class Haptics(val interactions: Map<String, List<HapticStep>> = emptyMap())

    data class AmbientAod(
        val enabled: Boolean = false,
        val timeoutMs: Int = 10_000,
        val scrimAlpha: Float = 0.8984375f,
        val brightnessFloor: Float = 0.025f,
        val pickupToAod: Boolean = true,
    )

    data class SplashLayers(
        val enabled: Boolean = true,
        val backgroundMode: String = "dominant",
        val customBackgroundColor: String? = null,
        val foregroundScale: Float = 1.0f,
        val lifetimeMs: Int = 1200,
    )

    data class Appearance(
        val enabled: Boolean = true,
        val continuousCorners: Boolean = true,
        val smoothness: Float = 0.6f,
        val cornerRadiusDp: Float = 24f,
        val applyToRecents: Boolean = true,
        val applyToIcons: Boolean = true,
        val applyToNotifications: Boolean = true,
        val applyToQs: Boolean = true,
        val applyToVolume: Boolean = true,
    )

    data class AssistCorners(
        val enabled: Boolean = true,
        val showOnHome: Boolean = true,
        val showOnLockscreen: Boolean = true,
        val strokeWidthDp: Float = 3.0f,
        val lengthDp: Float = 22f,
        val alpha: Float = 0.72f,
    )

    data class Navigation(
        val enabled: Boolean = true,
        val classicPill: Boolean = true,
        val pillWidthDp: Float = 72f,
        val pillHeightDp: Float = 2f,
        val pillBottomMarginDp: Float = 6f,
        val minInset1Px: Boolean = true,
    )

    data class PortraitVolume(
        val enabled: Boolean = false,
        val offsetDp: Float = 0f,
        val lengthDp: Float = 0f,
    )

    data class VolumePanel(
        val style: Int = 0,
        val onLeft: Boolean? = null,
        val timeoutMs: Int = 0,
        val useGlass: Boolean = true,
        val cornerRadiusDp: Int = 0,
        val cosSlimAnimation: Boolean = true,
        val cosTouchWiden: Boolean = true,
        val activeColor: Int? = null,
        val inactiveColor: Int? = null,
    )

    data class PowerMenu(
        val useComposeDialog: Boolean = true,
        val visualStyle: Int = 0,
        val columns: Int = 4,
        val slideToConfirm: Boolean = true,
        val showEditButton: Boolean = true,
        val useGlass: Boolean = true,
        val cornerRadiusDp: Int = 24,
        val dimAlpha: Float = 0.42f,
        val accentColor: Int? = null,
    )

    data class BatteryBar(
        val enabled: Boolean? = null,
        val thicknessDp: Int? = null,
        val style: Int? = null,
        val blendColor: Boolean? = null,
        val blendColorReverse: Boolean? = null,
        val useGradient: Boolean? = null,
        val animate: Boolean? = null,
        val color: Int? = null,
        val chargingColor: Int? = null,
        val lowColor: Int? = null,
        val highColor: Int? = null,
    )

    data class CutoutRing(
        val enabled: Boolean? = null,
        val colorMode: Int? = null,
        val ringColor: Int? = null,
        val bgRingColor: Int? = null,
        val opacity: Int? = null,
        val strokeWidthDp10: Int? = null,
        val glowEnabled: Boolean? = null,
        val glowRadiusDp10: Int? = null,
        val batteryRingEnabled: Boolean? = null,
        val musicRingEnabled: Boolean? = null,
    )

    data class DynamicBar(
        val enabled: Boolean? = null,
        val cardStyle: Int? = null,
        val useGlass: Boolean = true,
        val haptics: Boolean? = null,
        val chipMorph: Boolean? = null,
        val centerIsland: Boolean? = null,
        val accentColor: Int? = null,
    )


    /**
     * Theme-embedded rendering engine descriptor for QS & Notification Shade.
     * Themes can ship their own AGSL fragment shaders (e.g. real-scene liquid glass
     * refraction / directional card light / edge sweep / reveal border) inside `.prism/shaders/`.
     */
    data class QsRenderEngine(
        val mode: String = "stock", // "stock" | "metro_flat" | "hyperlight_glass" | "custom_agsl"
        val regionGlassShader: String? = null,
        val cardSurfaceShader: String? = null,
        val edgeSweepShader: String? = null,
        val blurRadiusDp: Float = 26f,
        val refractionHeightDp: Float = 22f,
        val refractionAmountDp: Float = 44f,
        val chromaticAberration: Boolean = true,
        val depthEffect: Boolean = true,
        val directionalLight: Float = 0.42f,
        val saturation: Float = 1.24f,
        val tintAlpha: Float = 0.22f,
        val tintColor: Int? = null,
        val useRealSceneGlass: Boolean = true,
    )

    data class QsTileSpec(
        val columns: Int = 4,
        val gapDp: Float = 12f,
        val cornerRadiusDp: Float = 20f,
        val activeColor: Int? = null,
        val inactiveColor: Int? = null,
        val borderColor: Int? = null,
        val borderWidthDp: Float = 0f,
        val showLabels: Boolean = true,
    )

    data class QsSurfaceSpec(
        val useRegionGlass: Boolean = false,
        val cardCornerRadiusDp: Float = 24f,
        val sliderCornerRadiusDp: Float = 24f,
        val backdropScrimColor: Int? = null,
    )

    data class QsMotionSpec(
        val pressScale: Float = 0.96f,
        val pressTiltDeg: Float = 0f,
        val cascadeMotion: Boolean = false,
    )

    data class QsFooterConfig(
        val style: String = "stock", // "stock" | "metro_links" | "coloros_inline"
        val showSettings: Boolean = true,
        val showPower: Boolean = true,
        val showEdit: Boolean = true,
        val showExpandToggle: Boolean = false,
    )

    data class LockscreenCompat(
        val disableGlassOnAod: Boolean = true,
        val disableGlassOnKeyguard: Boolean = false,
        val preserveKeyguardClock: Boolean = true,
        val preserveUdfpsLayer: Boolean = true,
        val zeroBlurOnDoze: Boolean = true,
    )

    /**
     * Declarative QS panel adaptation contract (`system/qs_panel.json`).
     */
    data class QsPanel(
        val layoutMode: String = "stock", // "stock" | "win10_metro" | "coloros_liquid_glass"
        val qqsColumns: Int = 4,
        val tiles: QsTileSpec = QsTileSpec(),
        val surface: QsSurfaceSpec = QsSurfaceSpec(),
        val motion: QsMotionSpec = QsMotionSpec(),
        val renderEngine: QsRenderEngine = QsRenderEngine(),
        val footer: QsFooterConfig = QsFooterConfig(),
        val lockscreenCompat: LockscreenCompat = LockscreenCompat(),
    )

    /**
     * Declarative Notification Shade adaptation contract (`system/notifications.json`).
     */
    data class NotificationShade(
        val style: String = "stock", // "stock" | "metro_flat" | "coloros_glass"
        val cornerRadiusDp: Float? = null,
        val borderWidthDp: Float = 0f,
        val borderColor: Int? = null,
        val accentStripeWidthDp: Float = 0f,
        val accentColor: Int? = null,
        val cardAlphaScale: Float = 0.36f,
        val useRealSceneGlass: Boolean = false,
        val regionGlassShaderPath: String? = null,
        val disableGlassOnAod: Boolean = true,
        val disableGlassOnKeyguard: Boolean = false,
    )

    data class AodGraphic(
        val image: File? = null,
        val frames: List<File> = emptyList(),
        val frameDurationMs: Int = 50,
        val loop: Boolean = false,
        val clockDigits: Map<String, File> = emptyMap(),
        val accentColor: Int? = null,
        val imageSizeDp: Int = 240,
        val positionYFraction: Float = 0.42f,
    )

    /** Upper bound on how often the hot paths re-stat `generation.txt`. */
    private const val GENERATION_POLL_MS = 500L
    private const val MAX_SHADER_BYTES = 32 * 1024L

    private var cachedGeneration = Long.MIN_VALUE
    private var lastGenerationCheck = 0L
    private var cachedQsHeader: QsHeader? = null
    private var cachedUdfps: Udfps? = null
    private var cachedHaptics: Haptics? = null
    private var cachedAmbientAod: AmbientAod? = null
    private var cachedSplashLayers: SplashLayers? = null
    private var cachedAppearance: Appearance = Appearance()
    private var cachedAssistCorners: AssistCorners = AssistCorners()
    private var cachedNavigation: Navigation = Navigation()
    private var cachedPortraitVolume: PortraitVolume = PortraitVolume()
    private var cachedOverrideRaw: String = ""
    private var lastOverrideCheck = 0L
    private var cachedVolumePanel: VolumePanel? = null
    private var cachedPowerMenu: PowerMenu? = null
    private var cachedBatteryBar: BatteryBar? = null
    private var cachedCutoutRing: CutoutRing? = null
    private var cachedDynamicBar: DynamicBar? = null
    private var cachedAodGraphic: AodGraphic? = null
    private var cachedQsPanel: QsPanel? = null
    private var cachedNotificationShade: NotificationShade? = null

    /** True when a Prism snapshot is staged and no safety fallback is armed. */
    fun isActive(): Boolean = !safeModeFlag.exists() && generationFile.isFile

    fun generation(): Long =
        runCatching { generationFile.readText().trim().toLongOrNull() ?: Long.MIN_VALUE }
            .getOrDefault(Long.MIN_VALUE)

    @Synchronized
    fun qsHeader(): QsHeader? {
        refreshIfNeeded()
        return cachedQsHeader
    }

    @Synchronized
    fun udfps(): Udfps? {
        refreshIfNeeded()
        return cachedUdfps
    }

    @Synchronized
    fun haptics(): Haptics? {
        refreshIfNeeded()
        return cachedHaptics
    }

    @Synchronized
    fun ambientAod(): AmbientAod? {
        refreshIfNeeded()
        return cachedAmbientAod
    }

    @Synchronized
    fun splashLayers(): SplashLayers? {
        refreshIfNeeded()
        return cachedSplashLayers
    }

    @JvmStatic
    @Synchronized
    fun appearance(context: Context? = null): Appearance {
        refreshMotionWithOverride(context)
        return cachedAppearance
    }

    @JvmStatic
    @Synchronized
    fun assistCorners(context: Context? = null): AssistCorners {
        refreshMotionWithOverride(context)
        return cachedAssistCorners
    }

    @JvmStatic
    @Synchronized
    fun navigation(context: Context? = null): Navigation {
        refreshMotionWithOverride(context)
        return cachedNavigation
    }

    @JvmStatic
    @Synchronized
    fun portraitVolume(context: Context? = null): PortraitVolume {
        refreshMotionWithOverride(context)
        return cachedPortraitVolume
    }

    @JvmStatic
    @Synchronized
    fun ambientAod(context: Context?): AmbientAod? {
        refreshMotionWithOverride(context)
        return cachedAmbientAod
    }

    private fun refreshMotionWithOverride(context: Context?) {
        refreshIfNeeded()
        if (safeModeFlag.exists()) {
            cachedAppearance = Appearance()
            cachedAssistCorners = AssistCorners()
            cachedNavigation = Navigation()
            cachedPortraitVolume = PortraitVolume()
            return
        }
        val now = SystemClock.uptimeMillis()
        if (context != null && (lastOverrideCheck == 0L || now - lastOverrideCheck >= GENERATION_POLL_MS)) {
            lastOverrideCheck = now
            val raw = runCatching {
                Settings.Secure.getString(
                    context.applicationContext.contentResolver,
                    SECURE_MOTION_JSON,
                )?.trim().orEmpty()
            }.getOrDefault("")
            if (raw != cachedOverrideRaw) {
                cachedOverrideRaw = raw
                readMotion(raw)
            }
        }
    }

    private fun deepMerge(base: JSONObject, overlay: JSONObject): JSONObject {
        val out = JSONObject()
        val baseKeys = base.keys()
        while (baseKeys.hasNext()) {
            val k = baseKeys.next()
            out.put(k, base.get(k))
        }
        val overKeys = overlay.keys()
        while (overKeys.hasNext()) {
            val k = overKeys.next()
            val v = overlay.get(k)
            val existing = out.opt(k)
            if (v is JSONObject && existing is JSONObject) {
                out.put(k, deepMerge(existing, v))
            } else {
                out.put(k, v)
            }
        }
        return out
    }

    @Synchronized
    fun volumePanel(): VolumePanel? {
        refreshIfNeeded()
        return cachedVolumePanel
    }

    @Synchronized
    fun powerMenu(): PowerMenu? {
        refreshIfNeeded()
        return cachedPowerMenu
    }

    @Synchronized
    fun batteryBar(): BatteryBar? {
        refreshIfNeeded()
        return cachedBatteryBar
    }

    @Synchronized
    fun cutoutRing(): CutoutRing? {
        refreshIfNeeded()
        return cachedCutoutRing
    }

    @Synchronized
    fun dynamicBar(): DynamicBar? {
        refreshIfNeeded()
        return cachedDynamicBar
    }

    @Synchronized
    fun aodGraphic(): AodGraphic? {
        refreshIfNeeded()
        return cachedAodGraphic
    }

    @Synchronized
    fun qsPanel(): QsPanel? {
        refreshIfNeeded()
        return cachedQsPanel
    }

    @Synchronized
    fun notificationShade(): NotificationShade? {
        refreshIfNeeded()
        return cachedNotificationShade
    }

    /**
     * Reads a theme-embedded AGSL shader source file from the active staged snapshot
     * (`/data/system/prism/active/shaders/<name>` or `<path>`), enforcing strict sandbox
     * rules: no path traversal, UTF-8 only, no null bytes, max 32 KiB.
     */
    fun readShaderSource(packPath: String?): String? {
        if (!isActive() || packPath.isNullOrBlank()) return null
        if (packPath.contains("..") || packPath.contains('\u0000')) return null
        val rel = packPath.trimStart('/')
        val baseName = rel.substringAfterLast('/')
        if (baseName.isBlank() || (!baseName.endsWith(".agsl") && !baseName.endsWith(".sksl"))) {
            return null
        }
        val candidates = listOf(
            File(ACTIVE, rel),
            File(File(ACTIVE, "shaders"), baseName),
            File(File(ACTIVE, "qs_panel"), baseName),
        )
        val activeCanonical = runCatching { File(ACTIVE).canonicalFile }.getOrNull() ?: return null
        for (candidate in candidates) {
            if (!candidate.isFile) continue
            val canonical = runCatching { candidate.canonicalFile }.getOrNull() ?: continue
            if (!canonical.path.startsWith(activeCanonical.path + File.separator)) continue
            if (canonical.length() <= 0L || canonical.length() > MAX_SHADER_BYTES) {
                Log.w(TAG, "Ignoring oversized/empty theme shader: $baseName")
                return null
            }
            val text = runCatching { canonical.readText(Charsets.UTF_8) }.getOrNull() ?: continue
            if (text.contains('\u0000') || !text.contains("main(")) continue
            return text
        }
        return null
    }

    private fun refreshIfNeeded() {
        val now = SystemClock.uptimeMillis()
        if (cachedGeneration != Long.MIN_VALUE && now - lastGenerationCheck < GENERATION_POLL_MS) {
            return
        }
        lastGenerationCheck = now
        val generation = generation()
        if (generation == cachedGeneration) return
        cachedGeneration = generation
        cachedQsHeader = readQsHeader()
        cachedUdfps = readUdfps()
        cachedHaptics = readHaptics()
        readMotion()
        cachedVolumePanel = readVolumePanel()
        cachedPowerMenu = readPowerMenu()
        cachedBatteryBar = readBatteryBar()
        cachedCutoutRing = readCutoutRing()
        cachedDynamicBar = readDynamicBar()
        cachedAodGraphic = readAodGraphic()
        cachedQsPanel = readQsPanel()
        cachedNotificationShade = readNotificationShade()
    }

    /** The bridge stores pack-relative paths; the staged file keeps only the basename. */
    private fun stagedFile(dir: File, packPath: String?): File? {
        if (packPath.isNullOrBlank()) return null
        val name = packPath.substringAfterLast('/')
        if (name.isBlank()) return null
        val file = File(dir, name)
        return file.takeIf { it.isFile }
    }

    private fun readJson(dir: File, name: String): JSONObject? {
        val file = File(dir, name)
        if (!file.isFile) return null
        return runCatching { JSONObject(file.readText()) }.getOrElse {
            Log.w(TAG, "Unreadable $name", it)
            null
        }
    }

    private fun readQsHeader(): QsHeader? {
        val dir = File(ACTIVE, "qs_header")
        val root = readJson(dir, "config.json") ?: return null
        val daylight = linkedMapOf<String, File>()
        root.optJSONObject("daylight")?.let { obj ->
            for (bucket in listOf("morning", "afternoon", "evening", "night")) {
                val value = obj.optString(bucket)
                stagedFile(dir, value)?.let { daylight[bucket] = it }
            }
        }
        val image = stagedFile(dir, root.optString("image"))
        if (image == null && daylight.isEmpty()) return null
        return QsHeader(
            image = image,
            daylight = daylight,
            heightDp = root.optInt("heightDp", 148).coerceIn(64, 320),
            scrimAlpha = root.optDouble("scrimAlpha", 0.28).toFloat().coerceIn(0f, 0.9f),
            blurRadiusDp = root.optDouble("blurRadiusDp", 0.0).toFloat().coerceIn(0f, 48f),
        )
    }

    private fun readUdfps(): Udfps? {
        val dir = File(ACTIVE, "udfps")
        val root = readJson(dir, "config.json") ?: return null
        val frames =
            root.optJSONArray("animationFrames")?.let { array ->
                (0 until array.length()).mapNotNull { index ->
                    stagedFile(dir, array.optString(index))
                }
            } ?: emptyList()
        val icon = stagedFile(dir, root.optString("icon"))
        if (icon == null && frames.isEmpty()) return null
        return Udfps(
            icon = icon,
            frames = frames.take(48),
            frameDurationMs = root.optInt("frameDurationMs", 33).coerceIn(16, 250),
            sizeDp = root.optInt("sizeDp", 64).coerceIn(36, 128),
        )
    }

    private fun primitiveFor(name: String): Int? =
        when (name) {
            "CLICK" -> VibrationEffect.Composition.PRIMITIVE_CLICK
            "TICK" -> VibrationEffect.Composition.PRIMITIVE_TICK
            "LOW_TICK" -> VibrationEffect.Composition.PRIMITIVE_LOW_TICK
            "THUD" -> VibrationEffect.Composition.PRIMITIVE_THUD
            "SPIN" -> VibrationEffect.Composition.PRIMITIVE_SPIN
            "QUICK_RISE" -> VibrationEffect.Composition.PRIMITIVE_QUICK_RISE
            "QUICK_FALL" -> VibrationEffect.Composition.PRIMITIVE_QUICK_FALL
            "SLOW_RISE" -> VibrationEffect.Composition.PRIMITIVE_SLOW_RISE
            else -> null
        }

    private fun readHaptics(): Haptics? {
        val root = readJson(File(ACTIVE), "haptics.json") ?: return null
        val interactions = linkedMapOf<String, List<HapticStep>>()
        root.optJSONObject("interactions")?.let { obj ->
            val keys = obj.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                val array = obj.optJSONArray(key) ?: continue
                val steps = mutableListOf<HapticStep>()
                for (index in 0 until array.length()) {
                    val step = array.optJSONObject(index) ?: continue
                    val primitive = primitiveFor(step.optString("primitive")) ?: continue
                    steps +=
                        HapticStep(
                            primitive = primitive,
                            scale = step.optDouble("scale", 1.0).toFloat().coerceIn(0f, 1f),
                            delayMs = step.optInt("delayMs", 0).coerceIn(0, 2000),
                        )
                }
                if (steps.isNotEmpty()) interactions[key] = steps
            }
        }
        return if (interactions.isEmpty()) null else Haptics(interactions)
    }

    private fun readMotion(overrideRaw: String = cachedOverrideRaw) {
        val activeDir = File(ACTIVE)
        var root = if (isActive()) {
            readJson(activeDir, "motion.json")
                ?: readJson(File(activeDir, "system"), "motion.json")
        } else null
        if (overrideRaw.isNotEmpty() && !safeModeFlag.exists()) {
            runCatching { JSONObject(overrideRaw) }.getOrNull()?.let { userObj ->
                root = if (root == null) userObj else deepMerge(root!!, userObj)
            }
        }
        if (root == null) {
            cachedAmbientAod = null
            cachedSplashLayers = null
            cachedAppearance = Appearance()
            cachedAssistCorners = AssistCorners()
            cachedNavigation = Navigation()
            cachedPortraitVolume = PortraitVolume()
            return
        }
        cachedAppearance = root!!.optJSONObject("appearance")?.let { o ->
            Appearance(
                enabled = o.optBoolean("enabled", true),
                continuousCorners = o.optBoolean("continuousCorners", true),
                smoothness = o.optDouble("smoothness", 0.6).toFloat().coerceIn(0f, 1f),
                cornerRadiusDp = o.optDouble("cornerRadiusDp", 24.0).toFloat().coerceIn(0f, 48f),
                applyToRecents = o.optBoolean("applyToRecents", true),
                applyToIcons = o.optBoolean("applyToIcons", true),
                applyToNotifications = o.optBoolean("applyToNotifications", true),
                applyToQs = o.optBoolean("applyToQs", true),
                applyToVolume = o.optBoolean("applyToVolume", true),
            )
        } ?: Appearance()
        cachedAssistCorners = root!!.optJSONObject("assistCorners")?.let { o ->
            AssistCorners(
                enabled = o.optBoolean("enabled", true),
                showOnHome = o.optBoolean("showOnHome", true),
                showOnLockscreen = o.optBoolean("showOnLockscreen", true),
                strokeWidthDp = o.optDouble("strokeWidthDp", 3.0).toFloat().coerceIn(1.5f, 6f),
                lengthDp = o.optDouble("lengthDp", 22.0).toFloat().coerceIn(12f, 44f),
                alpha = o.optDouble("alpha", 0.72).toFloat().coerceIn(0.15f, 1f),
            )
        } ?: AssistCorners()
        cachedNavigation = root!!.optJSONObject("navigation")?.let { o ->
            Navigation(
                enabled = o.optBoolean("enabled", true),
                classicPill = o.optBoolean("classicPill", true),
                pillWidthDp = o.optDouble("pillWidthDp", 72.0).toFloat().coerceIn(40f, 160f),
                pillHeightDp = o.optDouble("pillHeightDp", 2.0).toFloat().coerceIn(1.5f, 6f),
                pillBottomMarginDp = o.optDouble("pillBottomMarginDp", 6.0).toFloat().coerceIn(2f, 18f),
                minInset1Px = o.optBoolean("minInset1Px", true),
            )
        } ?: Navigation()
        cachedPortraitVolume = root!!.optJSONObject("portraitVolume")?.let { o ->
            PortraitVolume(
                enabled = o.optBoolean("enabled", false),
                offsetDp = o.optDouble("offsetDp", 0.0).toFloat().coerceIn(-160f, 160f),
                lengthDp = o.optDouble("lengthDp", 0.0).toFloat().coerceIn(0f, 360f),
            )
        } ?: PortraitVolume()
        cachedAmbientAod = root.optJSONObject("ambientAod")?.let { o ->
            val rawTimeout = o.optInt("timeoutMs", 10_000)
            val timeout = if (rawTimeout <= 0) 0 else rawTimeout.coerceIn(3000, 60_000)
            AmbientAod(
                enabled = o.optBoolean("enabled", false),
                timeoutMs = timeout,
                scrimAlpha = o.optDouble("scrimAlpha", 0.8984375).toFloat().coerceIn(0f, 1f),
                brightnessFloor = o.optDouble("brightnessFloor", 0.025).toFloat().coerceIn(0f, 0.15f),
                pickupToAod = o.optBoolean("pickupToAod", true),
            )
        }
        cachedSplashLayers = root.optJSONObject("splashLayers")?.let { o ->
            val mode = o.optString("backgroundMode", "dominant")
                .takeIf { it == "dominant" || it == "solid" || it == "custom" } ?: "dominant"
            val custom = if (o.isNull("customBackgroundColor")) null else o.optString("customBackgroundColor", null)
            SplashLayers(
                enabled = o.optBoolean("enabled", true),
                backgroundMode = mode,
                customBackgroundColor = custom,
                foregroundScale = o.optDouble("foregroundScale", 1.0).toFloat().coerceIn(0.5f, 1.5f),
                lifetimeMs = o.optInt("lifetimeMs", 1200).coerceIn(200, 5000),
            )
        }
    }

    private fun parseHexColor(raw: String?): Int? {
        if (raw.isNullOrBlank()) return null
        return runCatching { android.graphics.Color.parseColor(raw.trim()) }.getOrNull()
    }

    private fun readVolumePanel(): VolumePanel? {
        if (!isActive()) return null
        val activeDir = File(ACTIVE)
        val root = readJson(activeDir, "volume_panel.json")
            ?: readJson(File(activeDir, "system"), "volume_panel.json")
            ?: return null
        val onLeft = if (root.has("onLeft") && !root.isNull("onLeft")) {
            root.optBoolean("onLeft")
        } else {
            null
        }
        val rawTimeout = root.optInt("timeoutMs", 0)
        val timeoutMs = if (rawTimeout <= 0) 0 else rawTimeout.coerceIn(1500, 10_000)
        val rawCorner = root.optInt("cornerRadiusDp", 0)
        val cornerRadiusDp = if (rawCorner <= 0) 0 else rawCorner.coerceIn(4, 36)
        return VolumePanel(
            style = root.optInt("style", 0).coerceIn(0, 4),
            onLeft = onLeft,
            timeoutMs = timeoutMs,
            useGlass = root.optBoolean("useGlass", true),
            cornerRadiusDp = cornerRadiusDp,
            cosSlimAnimation = root.optBoolean("cosSlimAnimation", true),
            cosTouchWiden = root.optBoolean("cosTouchWiden", true),
            activeColor = parseHexColor(if (root.isNull("activeColor")) null else root.optString("activeColor", null)),
            inactiveColor = parseHexColor(if (root.isNull("inactiveColor")) null else root.optString("inactiveColor", null)),
        )
    }

    private fun readPowerMenu(): PowerMenu? {
        if (!isActive()) return null
        val activeDir = File(ACTIVE)
        val root = readJson(activeDir, "power_menu.json")
            ?: readJson(File(activeDir, "system"), "power_menu.json")
            ?: return null
        return PowerMenu(
            useComposeDialog = root.optBoolean("useComposeDialog", true),
            visualStyle = root.optInt("visualStyle", 0).coerceIn(0, 2),
            columns = root.optInt("columns", 4).coerceIn(2, 4),
            slideToConfirm = root.optBoolean("slideToConfirm", true),
            showEditButton = root.optBoolean("showEditButton", true),
            useGlass = root.optBoolean("useGlass", true),
            cornerRadiusDp = root.optInt("cornerRadiusDp", 24).coerceIn(8, 36),
            dimAlpha = root.optDouble("dimAlpha", 0.42).toFloat().coerceIn(0f, 0.85f),
            accentColor = parseHexColor(if (root.isNull("accentColor")) null else root.optString("accentColor", null)),
        )
    }

    private fun optNullableBoolean(root: JSONObject, key: String): Boolean? =
        if (root.has(key) && !root.isNull(key)) root.optBoolean(key) else null

    private fun optNullableInt(root: JSONObject, key: String, min: Int, max: Int): Int? =
        if (root.has(key) && !root.isNull(key)) root.optInt(key).coerceIn(min, max) else null

    private fun readBatteryBar(): BatteryBar? {
        if (!isActive()) return null
        val activeDir = File(ACTIVE)
        val root = readJson(activeDir, "battery_bar.json")
            ?: readJson(File(activeDir, "system"), "battery_bar.json")
            ?: return null
        return BatteryBar(
            enabled = optNullableBoolean(root, "enabled"),
            thicknessDp = optNullableInt(root, "thicknessDp", 1, 8),
            style = optNullableInt(root, "style", 0, 2),
            blendColor = optNullableBoolean(root, "blendColor"),
            blendColorReverse = optNullableBoolean(root, "blendColorReverse"),
            useGradient = optNullableBoolean(root, "useGradient"),
            animate = optNullableBoolean(root, "animate"),
            color = parseHexColor(if (root.isNull("color")) null else root.optString("color", null)),
            chargingColor = parseHexColor(if (root.isNull("chargingColor")) null else root.optString("chargingColor", null)),
            lowColor = parseHexColor(if (root.isNull("lowColor")) null else root.optString("lowColor", null)),
            highColor = parseHexColor(if (root.isNull("highColor")) null else root.optString("highColor", null)),
        )
    }

    private fun readCutoutRing(): CutoutRing? {
        if (!isActive()) return null
        val activeDir = File(ACTIVE)
        val root = readJson(activeDir, "cutout_ring.json")
            ?: readJson(File(activeDir, "system"), "cutout_ring.json")
            ?: return null
        return CutoutRing(
            enabled = optNullableBoolean(root, "enabled"),
            colorMode = optNullableInt(root, "colorMode", 0, 2),
            ringColor = parseHexColor(if (root.isNull("ringColor")) null else root.optString("ringColor", null)),
            bgRingColor = parseHexColor(if (root.isNull("bgRingColor")) null else root.optString("bgRingColor", null)),
            opacity = optNullableInt(root, "opacity", 0, 100),
            strokeWidthDp10 = optNullableInt(root, "strokeWidthDp10", 5, 80),
            glowEnabled = optNullableBoolean(root, "glowEnabled"),
            glowRadiusDp10 = optNullableInt(root, "glowRadiusDp10", 10, 150),
            batteryRingEnabled = optNullableBoolean(root, "batteryRingEnabled"),
            musicRingEnabled = optNullableBoolean(root, "musicRingEnabled"),
        )
    }

    private fun readDynamicBar(): DynamicBar? {
        if (!isActive()) return null
        val activeDir = File(ACTIVE)
        val root = readJson(activeDir, "dynamic_bar.json")
            ?: readJson(File(activeDir, "system"), "dynamic_bar.json")
            ?: return null
        return DynamicBar(
            enabled = optNullableBoolean(root, "enabled"),
            cardStyle = optNullableInt(root, "cardStyle", 0, 3),
            useGlass = root.optBoolean("useGlass", true),
            haptics = optNullableBoolean(root, "haptics"),
            chipMorph = optNullableBoolean(root, "chipMorph"),
            centerIsland = optNullableBoolean(root, "centerIsland"),
            accentColor = parseHexColor(if (root.isNull("accentColor")) null else root.optString("accentColor", null)),
        )
    }

    private fun readAodGraphic(): AodGraphic? {
        if (!isActive()) return null
        val dir = File(ACTIVE, "aod")
        val root = readJson(dir, "config.json") ?: return null
        val frames =
            root.optJSONArray("animationFrames")?.let { arr ->
                (0 until arr.length()).mapNotNull { i -> stagedFile(dir, arr.optString(i)) }
            } ?: emptyList()
        val image = stagedFile(dir, root.optString("image"))
        val digits = linkedMapOf<String, File>()
        root.optJSONObject("clockDigits")?.let { obj ->
            val keys = obj.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                stagedFile(dir, obj.optString(k))?.let { digits[k] = it }
            }
        }
        if (image == null && frames.isEmpty() && digits.isEmpty()) return null
        return AodGraphic(
            image = image,
            frames = frames.take(60),
            frameDurationMs = root.optInt("frameDurationMs", 50).coerceIn(24, 500),
            loop = root.optBoolean("loop", false),
            clockDigits = digits,
            accentColor = parseHexColor(if (root.isNull("accentColor")) null else root.optString("accentColor", null)),
            imageSizeDp = root.optInt("imageSizeDp", 240).coerceIn(96, 360),
            positionYFraction = root.optDouble("positionYFraction", 0.42).toFloat().coerceIn(0.1f, 0.85f),
        )
    }

    private fun readQsPanel(): QsPanel? {
        if (!isActive()) return null
        val root =
            readJson(File(ACTIVE, "system"), "qs_panel.json")
                ?: readJson(File(ACTIVE, "qs_panel"), "config.json")
                ?: readJson(File(ACTIVE), "qs_panel.json")
                ?: return null
        val layoutMode = root.optString("layoutMode", root.optString("preset", "stock")).trim().lowercase()
        if (layoutMode == "stock" && !root.optBoolean("enabled", false)) return null

        val tilesObj = root.optJSONObject("tiles")
        val tiles = if (tilesObj != null) {
            QsTileSpec(
                columns = tilesObj.optInt("columns", 4).coerceIn(2, 6),
                gapDp = tilesObj.optDouble("gapDp", 12.0).toFloat().coerceIn(2f, 28f),
                cornerRadiusDp = tilesObj.optDouble("cornerRadiusDp", 20.0).toFloat().coerceIn(0f, 48f),
                activeColor = parseHexColor(if (tilesObj.isNull("activeColor")) null else tilesObj.optString("activeColor", null)),
                inactiveColor = parseHexColor(if (tilesObj.isNull("inactiveColor")) null else tilesObj.optString("inactiveColor", null)),
                borderColor = parseHexColor(if (tilesObj.isNull("borderColor")) null else tilesObj.optString("borderColor", null)),
                borderWidthDp = tilesObj.optDouble("borderWidthDp", 0.0).toFloat().coerceIn(0f, 4f),
                showLabels = tilesObj.optBoolean("showLabels", true),
            )
        } else {
            QsTileSpec()
        }

        val surfaceObj = root.optJSONObject("surface")
        val surface = if (surfaceObj != null) {
            QsSurfaceSpec(
                useRegionGlass = surfaceObj.optBoolean("useRegionGlass", false),
                cardCornerRadiusDp = surfaceObj.optDouble("cardCornerRadiusDp", 24.0).toFloat().coerceIn(0f, 48f),
                sliderCornerRadiusDp = surfaceObj.optDouble("sliderCornerRadiusDp", 24.0).toFloat().coerceIn(0f, 48f),
                backdropScrimColor = parseHexColor(if (surfaceObj.isNull("backdropScrimColor")) null else surfaceObj.optString("backdropScrimColor", null)),
            )
        } else {
            QsSurfaceSpec()
        }

        val motionObj = root.optJSONObject("motion")
        val motion = if (motionObj != null) {
            QsMotionSpec(
                pressScale = motionObj.optDouble("pressScale", 0.96).toFloat().coerceIn(0.85f, 1.0f),
                pressTiltDeg = motionObj.optDouble("pressTiltDeg", 0.0).toFloat().coerceIn(0f, 12f),
                cascadeMotion = motionObj.optBoolean("cascadeMotion", false),
            )
        } else {
            QsMotionSpec()
        }

        val engineObj = root.optJSONObject("renderEngine")
        val renderEngine = if (engineObj != null) {
            QsRenderEngine(
                mode = engineObj.optString("mode", "stock").trim().lowercase(),
                regionGlassShader = engineObj.optString("regionGlassShader", "").ifBlank { null },
                cardSurfaceShader = engineObj.optString("cardSurfaceShader", "").ifBlank { null },
                edgeSweepShader = engineObj.optString("edgeSweepShader", "").ifBlank { null },
                blurRadiusDp = engineObj.optDouble("blurRadiusDp", 26.0).toFloat().coerceIn(0f, 64f),
                refractionHeightDp = engineObj.optDouble("refractionHeightDp", 22.0).toFloat().coerceIn(0f, 48f),
                refractionAmountDp = engineObj.optDouble("refractionAmountDp", 44.0).toFloat().coerceIn(0f, 80f),
                chromaticAberration = engineObj.optBoolean("chromaticAberration", true),
                depthEffect = engineObj.optBoolean("depthEffect", true),
                directionalLight = engineObj.optDouble("directionalLight", 0.42).toFloat().coerceIn(0f, 1.5f),
                saturation = engineObj.optDouble("saturation", 1.24).toFloat().coerceIn(0.5f, 2.0f),
                tintAlpha = engineObj.optDouble("tintAlpha", 0.22).toFloat().coerceIn(0f, 0.9f),
                tintColor = parseHexColor(if (engineObj.isNull("tintColor")) null else engineObj.optString("tintColor", null)),
                useRealSceneGlass = engineObj.optBoolean("useRealSceneGlass", surface.useRegionGlass),
            )
        } else {
            QsRenderEngine(useRealSceneGlass = surface.useRegionGlass)
        }

        val footerObj = root.optJSONObject("footer")
        val footer = if (footerObj != null) {
            QsFooterConfig(
                style = footerObj.optString("style", "stock").trim().lowercase(),
                showSettings = footerObj.optBoolean("showSettings", true),
                showPower = footerObj.optBoolean("showPower", true),
                showEdit = footerObj.optBoolean("showEdit", true),
                showExpandToggle = footerObj.optBoolean("showExpandToggle", false),
            )
        } else {
            QsFooterConfig()
        }

        val compatObj = root.optJSONObject("lockscreenCompat")
        val lockscreenCompat = if (compatObj != null) {
            LockscreenCompat(
                disableGlassOnAod = compatObj.optBoolean("disableGlassOnAod", true),
                disableGlassOnKeyguard = compatObj.optBoolean("disableGlassOnKeyguard", false),
                preserveKeyguardClock = compatObj.optBoolean("preserveKeyguardClock", true),
                preserveUdfpsLayer = compatObj.optBoolean("preserveUdfpsLayer", true),
                zeroBlurOnDoze = compatObj.optBoolean("zeroBlurOnDoze", true),
            )
        } else {
            LockscreenCompat()
        }

        return QsPanel(
            layoutMode = layoutMode,
            qqsColumns = root.optInt("qqsColumns", 4).coerceIn(2, 6),
            tiles = tiles,
            surface = surface,
            motion = motion,
            renderEngine = renderEngine,
            footer = footer,
            lockscreenCompat = lockscreenCompat,
        )
    }

    private fun readNotificationShade(): NotificationShade? {
        if (!isActive()) return null
        val root =
            readJson(File(ACTIVE, "system"), "notifications.json")
                ?: readJson(File(ACTIVE, "notifications"), "config.json")
                ?: readJson(File(ACTIVE), "notifications.json")
                ?: return null
        val style = root.optString("style", "stock").trim().lowercase()
        if (style == "stock" && !root.optBoolean("enabled", false)) return null
        val radius = if (root.isNull("cornerRadiusDp") || !root.has("cornerRadiusDp")) {
            null
        } else {
            root.optDouble("cornerRadiusDp", 20.0).toFloat().coerceIn(0f, 48f)
        }
        return NotificationShade(
            style = style,
            cornerRadiusDp = radius,
            borderWidthDp = root.optDouble("borderWidthDp", 0.0).toFloat().coerceIn(0f, 4f),
            borderColor = parseHexColor(if (root.isNull("borderColor")) null else root.optString("borderColor", null)),
            accentStripeWidthDp = root.optDouble("accentStripeWidthDp", 0.0).toFloat().coerceIn(0f, 8f),
            accentColor = parseHexColor(if (root.isNull("accentColor")) null else root.optString("accentColor", null)),
            cardAlphaScale = root.optDouble("cardAlphaScale", 0.36).toFloat().coerceIn(0.05f, 1f),
            useRealSceneGlass = root.optBoolean("useRealSceneGlass", style == "coloros_glass"),
            regionGlassShaderPath = root.optString("regionGlassShader", "").ifBlank { null },
            disableGlassOnAod = root.optBoolean("disableGlassOnAod", true),
            disableGlassOnKeyguard = root.optBoolean("disableGlassOnKeyguard", false),
        )
    }
}
