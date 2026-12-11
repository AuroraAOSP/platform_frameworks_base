/*
 * SPDX-License-Identifier: Apache-2.0
 */
package com.android.systemui.doze;

import java.util.concurrent.CopyOnWriteArraySet;

/**
 * Pure, NaN/Infinity-safe brightness math and lightweight lift-to-show event dispatch
 * for Aurora's ambient-adaptive AOD brightness and smooth screen-off transitions.
 */
public final class AuroraAodBrightnessMath {
    public static final String KEY_AUTO_BRIGHTNESS = "aurora_aod_auto_brightness";
    public static final String KEY_DIM_PERCENT = "aurora_aod_dim_percent";
    public static final String KEY_ACTIVE_TIMEOUT_SEC = "aurora_aod_active_timeout_sec";
    public static final String KEY_LIFT_TO_SHOW = "aurora_aod_lift_to_show";

    public static final int DEFAULT_DIM_PERCENT = 33;
    public static final int MIN_DIM_PERCENT = 10;
    public static final int MAX_DIM_PERCENT = 80;

    public static final int DEFAULT_TIMEOUT_SEC = 10;
    public static final int MIN_TIMEOUT_SEC = 3;
    public static final int MAX_TIMEOUT_SEC = 60;

    /**
     * Screen-off dimming runs at a constant perceptual rate instead of a fixed duration, so the
     * drop from the desktop brightness to the AOD brightness always reads as one continuous ramp:
     * a large drop (bright room) spreads over the doze entrance animation, a small drop (already
     * dim) collapses to the minimum so it cannot look like a late step.
     */
    public static final float DIM_RAMP_RATE_PER_SEC = 0.6f;
    public static final long MIN_DIM_RAMP_MS = 450L;
    public static final long MAX_DIM_RAMP_MS = 2200L;

    public static final float BRIGHTNESS_MIN = 0.0f;
    public static final float BRIGHTNESS_MAX = 1.0f;
    public static final float MIN_AOD_BRIGHTNESS = 0.015f;
    public static final float MAX_AOD_BRIGHTNESS = 0.85f;
    public static final float RESTING_FACTOR = 0.45f;

    private static final float FALLBACK_SAFE_BRIGHTNESS = 0.25f;

    private static final class LiftRegistry {
        private static final CopyOnWriteArraySet<Runnable> sListeners = new CopyOnWriteArraySet<>();
        private static final android.os.Handler sMainHandler =
                new android.os.Handler(android.os.Looper.getMainLooper());

        static void register(Runnable listener) {
            if (listener != null) {
                sListeners.add(listener);
            }
        }

        static void unregister(Runnable listener) {
            if (listener != null) {
                sListeners.remove(listener);
            }
        }

        static void notifyAllListeners() {
            Runnable dispatch = () -> {
                for (Runnable listener : sListeners) {
                    listener.run();
                }
            };
            if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) {
                dispatch.run();
            } else {
                sMainHandler.post(dispatch);
            }
        }
    }

    private AuroraAodBrightnessMath() {}

    public static int clampDimPercent(int raw) {
        return Math.max(MIN_DIM_PERCENT, Math.min(MAX_DIM_PERCENT, raw));
    }

    public static int clampTimeoutSec(int raw) {
        return Math.max(MIN_TIMEOUT_SEC, Math.min(MAX_TIMEOUT_SEC, raw));
    }

    public static float sanitizeBrightness(float value, float fallback) {
        float safeFallback = Float.isFinite(fallback)
                ? Math.max(BRIGHTNESS_MIN, Math.min(BRIGHTNESS_MAX, fallback))
                : FALLBACK_SAFE_BRIGHTNESS;
        if (!Float.isFinite(value)) {
            return safeFallback;
        }
        return Math.max(BRIGHTNESS_MIN, Math.min(BRIGHTNESS_MAX, value));
    }

    /**
     * Piecewise linear interpolation of display nits from an auto-brightness curve.
     * Returns Float.NaN if inputs are invalid or non-finite so callers fall back safely.
     */
    public static float interpolateCurveNits(float lux, float[] luxPoints, float[] nitsPoints) {
        if (!Float.isFinite(lux) || luxPoints == null || nitsPoints == null
                || luxPoints.length == 0 || luxPoints.length != nitsPoints.length) {
            return Float.NaN;
        }
        for (int i = 0; i < luxPoints.length; i++) {
            if (!Float.isFinite(luxPoints[i]) || !Float.isFinite(nitsPoints[i])) {
                return Float.NaN;
            }
        }
        float clampedLux = Math.max(0f, lux);
        if (luxPoints.length == 1 || clampedLux <= luxPoints[0]) {
            return nitsPoints[0];
        }
        int last = luxPoints.length - 1;
        if (clampedLux >= luxPoints[last]) {
            return nitsPoints[last];
        }
        for (int i = 0; i < last; i++) {
            float x0 = luxPoints[i];
            float x1 = luxPoints[i + 1];
            if (clampedLux <= x1) {
                float denom = x1 - x0;
                if (denom <= 0f || !Float.isFinite(denom)) {
                    return nitsPoints[i];
                }
                float t = Math.max(0f, Math.min(1f, (clampedLux - x0) / denom));
                float y = nitsPoints[i] + (nitsPoints[i + 1] - nitsPoints[i]) * t;
                return Float.isFinite(y) ? y : Float.NaN;
            }
        }
        return nitsPoints[last];
    }

    /**
     * Maps display nits into normalized [0.02, 1.0] perceptual brightness.
     * Returns Float.NaN on invalid bounds.
     */
    public static float nitsToNormalizedBrightness(float nits, float minNits, float maxNits) {
        if (!Float.isFinite(nits) || !Float.isFinite(minNits) || !Float.isFinite(maxNits)
                || minNits <= 0f || maxNits <= minNits || nits <= 0f) {
            return Float.NaN;
        }
        float clamped = Math.max(minNits, Math.min(maxNits, nits));
        double denom = Math.log(maxNits / minNits);
        if (!Double.isFinite(denom) || denom <= 1e-6) {
            return Float.NaN;
        }
        double ratio = Math.log(clamped / minNits) / denom;
        if (!Double.isFinite(ratio)) {
            return Float.NaN;
        }
        float norm = (float) Math.max(0.02, Math.min(1.0, 0.02 + 0.98 * ratio));
        return Float.isFinite(norm) ? norm : Float.NaN;
    }

    /**
     * Estimates normal desktop brightness [0..1] for the given ambient lux and brightness curve,
     * falling back safely to fallbackBrightness if lux or curve data is unavailable/invalid.
     */
    public static float computeNormalDesktopBrightness(
            float lux, float[] luxPoints, float[] nitsPoints, float fallbackBrightness) {
        float safeFallback = sanitizeBrightness(fallbackBrightness, 0.35f);
        float nits = interpolateCurveNits(lux, luxPoints, nitsPoints);
        if (!Float.isFinite(nits) || luxPoints == null || nitsPoints == null || nitsPoints.length < 2) {
            return safeFallback;
        }
        float minNits = nitsPoints[0];
        float maxNits = nitsPoints[nitsPoints.length - 1];
        float normalized = nitsToNormalizedBrightness(nits, minNits, maxNits);
        return Float.isFinite(normalized)
                ? sanitizeBrightness(normalized, safeFallback)
                : safeFallback;
    }

    /**
     * Computes active-stage AOD brightness from normal desktop brightness and dim percent (10..80).
     */
    public static float computeActiveAodBrightness(float normalBrightness, int dimPercent) {
        float safeNormal = sanitizeBrightness(normalBrightness, 0.35f);
        float ratio = clampDimPercent(dimPercent) / 100f;
        float scaled = safeNormal * ratio;
        if (!Float.isFinite(scaled)) {
            return MIN_AOD_BRIGHTNESS;
        }
        return sanitizeBrightness(
                Math.max(MIN_AOD_BRIGHTNESS, Math.min(MAX_AOD_BRIGHTNESS, scaled)),
                MIN_AOD_BRIGHTNESS);
    }

    /**
     * Computes resting-stage AOD brightness after the active timeout expires.
     */
    public static float computeRestingAodBrightness(
            float activeAodBrightness, float defaultDozeBrightness) {
        float safeActive = sanitizeBrightness(
                Math.max(MIN_AOD_BRIGHTNESS, Math.min(MAX_AOD_BRIGHTNESS, activeAodBrightness)),
                0.2f);
        float safeDefault = sanitizeBrightness(defaultDozeBrightness, 0.2f);
        float resting = Math.min(safeDefault, safeActive * RESTING_FACTOR);
        if (!Float.isFinite(resting)) {
            return MIN_AOD_BRIGHTNESS;
        }
        float clamped = Math.max(MIN_AOD_BRIGHTNESS, Math.min(safeActive, resting));
        return sanitizeBrightness(clamped, MIN_AOD_BRIGHTNESS);
    }

    /**
     * NaN-safe linear interpolation clamped cleanly to [BRIGHTNESS_MIN, BRIGHTNESS_MAX].
     */
    /**
     * Duration of a brightness ramp, derived from the size of the change at
     * {@link #DIM_RAMP_RATE_PER_SEC}, clamped to [MIN_DIM_RAMP_MS, MAX_DIM_RAMP_MS].
     *
     * <p>Non-finite inputs are sanitized first, so a NaN sensor or brightness value can only ever
     * produce a bounded duration, never a NaN/negative animator duration.
     */
    public static long rampDurationMs(float from, float to) {
        float safeFrom = sanitizeBrightness(from, FALLBACK_SAFE_BRIGHTNESS);
        float safeTo = sanitizeBrightness(to, FALLBACK_SAFE_BRIGHTNESS);
        float delta = Math.abs(safeTo - safeFrom);
        if (!Float.isFinite(delta) || delta <= 1e-4f) {
            return MIN_DIM_RAMP_MS;
        }
        float rawMs = delta / DIM_RAMP_RATE_PER_SEC * 1000f;
        if (!Float.isFinite(rawMs) || rawMs <= 0f) {
            return MIN_DIM_RAMP_MS;
        }
        long ms = Math.round(rawMs);
        return Math.max(MIN_DIM_RAMP_MS, Math.min(MAX_DIM_RAMP_MS, ms));
    }

    public static float lerpBrightness(float from, float to, float fraction) {
        float safeFrom = sanitizeBrightness(from, FALLBACK_SAFE_BRIGHTNESS);
        float safeTo = sanitizeBrightness(to, FALLBACK_SAFE_BRIGHTNESS);
        float t = Float.isFinite(fraction) ? Math.max(0f, Math.min(1f, fraction)) : 1f;
        float result = safeFrom + (safeTo - safeFrom) * t;
        return sanitizeBrightness(result, safeTo);
    }

    public static void registerLiftListener(Runnable listener) {
        LiftRegistry.register(listener);
    }

    public static void unregisterLiftListener(Runnable listener) {
        LiftRegistry.unregister(listener);
    }

    public static void notifyLiftToShow() {
        LiftRegistry.notifyAllListeners();
    }
}
