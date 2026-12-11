/*
 * Copyright (C) 2026 AuroraAOSP
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.android.server.display.color;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;

/**
 * Pure mathematical core for Aurora Display Optics:
 * <ul>
 *   <li>Pseudo-DC Dimming (backlight floor clamping + smooth perceptual CTM luminance scaling)</li>
 *   <li>Ultra Dim / Extra Dim (smooth exponential perceptual curve with anti-blackout floor)</li>
 *   <li>Brightness-linked Color Calibration (Fritsch-Carlson Monotone Cubic Hermite Spline)</li>
 *   <li>Refresh-rate Color Calibration (per-Hz RGB + CCT + Tint + Saturation with interpolation)</li>
 *   <li>4x4 column-major SurfaceFlinger Color Transformation Matrix composition</li>
 * </ul>
 *
 * Zero Android framework dependencies so this class can be compiled and exhaustively unit-tested
 * directly on the host JVM.
 */
public final class AuroraDisplayOpticsMath {

    public static final float[] DEFAULT_CURVE_X = new float[] {0.0f, 0.15f, 0.35f, 0.65f, 1.0f};
    public static final float[] DEFAULT_CURVE_Y = new float[] {1.0f, 1.0f, 1.0f, 1.0f, 1.0f};

    public static final float MIN_GAIN = 0.50f;
    public static final float MAX_GAIN = 1.00f;
    public static final float MIN_SATURATION = 0.50f;
    public static final float MAX_SATURATION = 1.50f;
    public static final float MIN_SHIFT = -50.0f;
    public static final float MAX_SHIFT = 50.0f;

    private static final float IDENTITY_EPSILON = 1e-4f;

    // Rec.709 luminance weights for luminance-preserving saturation matrix.
    private static final float LUMA_R = 0.2126f;
    private static final float LUMA_G = 0.7152f;
    private static final float LUMA_B = 0.0722f;

    private AuroraDisplayOpticsMath() {}

    /** Per-refresh-rate color calibration profile. */
    public static final class RefreshProfile {
        public final int hz;
        public final float r;
        public final float g;
        public final float b;
        public final float cctShift;   // [-50, +50]: negative = cooler, positive = warmer
        public final float tintShift;  // [-50, +50]: negative = anti-green (magenta), positive = green
        public final float saturation; // [0.5, 1.5]: 1.0 = neutral

        public RefreshProfile(int hz, float r, float g, float b,
                float cctShift, float tintShift, float saturation) {
            this.hz = Math.max(1, hz);
            this.r = clamp(r, MIN_GAIN, MAX_GAIN);
            this.g = clamp(g, MIN_GAIN, MAX_GAIN);
            this.b = clamp(b, MIN_GAIN, MAX_GAIN);
            this.cctShift = clamp(cctShift, MIN_SHIFT, MAX_SHIFT);
            this.tintShift = clamp(tintShift, MIN_SHIFT, MAX_SHIFT);
            this.saturation = clamp(saturation, MIN_SATURATION, MAX_SATURATION);
        }

        public static RefreshProfile neutral(int hz) {
            return new RefreshProfile(hz, 1.0f, 1.0f, 1.0f, 0.0f, 0.0f, 1.0f);
        }

        public boolean isNeutral() {
            return Math.abs(r - 1.0f) < IDENTITY_EPSILON
                    && Math.abs(g - 1.0f) < IDENTITY_EPSILON
                    && Math.abs(b - 1.0f) < IDENTITY_EPSILON
                    && Math.abs(cctShift) < 0.05f
                    && Math.abs(tintShift) < 0.05f
                    && Math.abs(saturation - 1.0f) < IDENTITY_EPSILON;
        }
    }

    /** Multi-channel brightness calibration curve (RGB gains as a function of brightness [0, 1]). */
    public static final class BrightnessCurve {
        public final float[] x;
        public final float[] r;
        public final float[] g;
        public final float[] b;

        public BrightnessCurve(float[] x, float[] r, float[] g, float[] b) {
            this.x = x;
            this.r = r;
            this.g = g;
            this.b = b;
        }

        public static BrightnessCurve neutral() {
            return new BrightnessCurve(
                    Arrays.copyOf(DEFAULT_CURVE_X, DEFAULT_CURVE_X.length),
                    Arrays.copyOf(DEFAULT_CURVE_Y, DEFAULT_CURVE_Y.length),
                    Arrays.copyOf(DEFAULT_CURVE_Y, DEFAULT_CURVE_Y.length),
                    Arrays.copyOf(DEFAULT_CURVE_Y, DEFAULT_CURVE_Y.length));
        }

        public boolean isNeutral() {
            for (int i = 0; i < x.length; i++) {
                if (Math.abs(r[i] - 1.0f) >= IDENTITY_EPSILON
                        || Math.abs(g[i] - 1.0f) >= IDENTITY_EPSILON
                        || Math.abs(b[i] - 1.0f) >= IDENTITY_EPSILON) {
                    return false;
                }
            }
            return true;
        }

        public float evaluateR(float brightness) {
            return clamp(evaluateMonotoneCubicSpline(x, r, brightness), MIN_GAIN, MAX_GAIN);
        }

        public float evaluateG(float brightness) {
            return clamp(evaluateMonotoneCubicSpline(x, g, brightness), MIN_GAIN, MAX_GAIN);
        }

        public float evaluateB(float brightness) {
            return clamp(evaluateMonotoneCubicSpline(x, b, brightness), MIN_GAIN, MAX_GAIN);
        }
    }

    public static float clamp(float value, float min, float max) {
        if (Float.isNaN(value)) return min;
        return Math.max(min, Math.min(max, value));
    }

    /**
     * Computes the hardware backlight level to send to the panel when Pseudo-DC Dimming is active.
     * Only clamps when requestedBacklight is in (0, threshold).
     */
    public static float computePseudoDcBacklight(float requestedBacklight, float threshold) {
        if (Float.isNaN(requestedBacklight) || requestedBacklight <= 0.0f) {
            return requestedBacklight;
        }
        final float clampedThreshold = clamp(threshold, 0.05f, 1.00f);
        if (requestedBacklight < clampedThreshold) {
            return clampedThreshold;
        }
        return requestedBacklight;
    }

    /**
     * Computes the SurfaceFlinger CTM luminance scale factor for Pseudo-DC Dimming.
     *
     * <p>Continuous at {@code requestedBacklight == threshold} (returns 1.0f) and monotonically
     * decreases toward {@code minScale} as {@code requestedBacklight -> 0}.
     *
     * @param requestedBacklight User/auto-brightness target in [0, 1].
     * @param threshold          DC floor threshold in [0.05, 1.00].
     * @param gamma              Perceptual transition gamma (e.g. 2.00f matching OLED b^2.2 nits).
     * @param minScale           Anti-blackout minimum scale floor in [0.02, 0.50].
     * @param linearColorSpace   True if SurfaceFlinger CTM runs in linear light space.
     * @return Scalar multiplier in [minScale, 1.0f].
     */
    public static float computePseudoDcScale(
            float requestedBacklight,
            float threshold,
            float gamma,
            float minScale,
            boolean linearColorSpace) {
        if (Float.isNaN(requestedBacklight) || requestedBacklight <= 0.0f) {
            return 1.0f;
        }
        final float clampedThreshold = clamp(threshold, 0.05f, 1.00f);
        if (requestedBacklight >= clampedThreshold) {
            return 1.0f;
        }
        final float floor = clamp(minScale, 0.02f, 0.50f);
        final float ratio = clamp(requestedBacklight / clampedThreshold, 0.0f, 1.0f);
        final float baseGamma = clamp(gamma, 0.50f, 3.00f);
        final float effectiveGamma = linearColorSpace ? baseGamma : (baseGamma * 0.72f);
        final float curved = (float) Math.pow(ratio, effectiveGamma);
        return clamp(floor + (1.0f - floor) * curved, floor, 1.0f);
    }

    /**
     * Builds the combined 4x4 Pseudo-DC matrix: luminance scale multiplied by depth-blended
     * color compensation (R/G/B gains, CCT shift, Green-Magenta tint, Rec.709 saturation).
     *
     * <p>When {@code blendWithDepth} is true, color compensation fades smoothly from neutral at
     * {@code dcScale == 1.0} to full strength as {@code dcScale -> 0}, preventing color shift
     * above the DC threshold.
     */
    public static float[] buildPseudoDcMatrix(
            float dcScale,
            float rGain, float gGain, float bGain,
            float cctShift, float tintShift, float saturation,
            boolean blendWithDepth) {
        final float s = clamp(dcScale, 0.01f, 1.0f);
        if (Math.abs(s - 1.0f) < IDENTITY_EPSILON) {
            return null;
        }
        final float blend = blendWithDepth
                ? clamp((1.0f - s) / 0.85f, 0.0f, 1.0f)
                : 1.0f;
        final float effR = lerp(1.0f, clamp(rGain, MIN_GAIN, MAX_GAIN), blend);
        final float effG = lerp(1.0f, clamp(gGain, MIN_GAIN, MAX_GAIN), blend);
        final float effB = lerp(1.0f, clamp(bGain, MIN_GAIN, MAX_GAIN), blend);
        final float effCct = cctShift * blend;
        final float effTint = tintShift * blend;
        final float effSat = lerp(1.0f, clamp(saturation, MIN_SATURATION, MAX_SATURATION), blend);

        final float[] calib = buildCalibrationMatrix(
                effR, effG, effB, effCct, effTint, effSat);
        if (calib == null) {
            return buildScaleMatrix(s);
        }
        // Scale RGB rows by s while keeping m[15] = 1.0
        for (int col = 0; col < 3; col++) {
            calib[col * 4] *= s;
            calib[col * 4 + 1] *= s;
            calib[col * 4 + 2] *= s;
        }
        return calib;
    }

    /**
     * Single user calibration measurement at a specific screen brightness level.
     */
    public static final class BrightnessSample {
        public final float brightness; // [0, 1]
        public final float r;
        public final float g;
        public final float b;

        public BrightnessSample(float brightness, float r, float g, float b) {
            this.brightness = clamp(brightness, 0.0f, 1.0f);
            this.r = clamp(r, MIN_GAIN, MAX_GAIN);
            this.g = clamp(g, MIN_GAIN, MAX_GAIN);
            this.b = clamp(b, MIN_GAIN, MAX_GAIN);
        }
    }

    private static float toLogPerceptual(float brightness) {
        final float b = clamp(brightness, 0.0f, 1.0f);
        // Weber-Fechner log-luminance mapping: gives dense resolution in low-brightness [0..0.35]
        return (float) (Math.log1p(9.0 * b) / Math.log(10.0));
    }

    /**
     * Scientifically fits a continuous 5-knot BrightnessCurve from arbitrary user calibration
     * samples collected across different brightness levels.
     *
     * <p>Performs Fritsch-Carlson Monotone Cubic Hermite (PCHIP) interpolation in Weber-Fechner
     * log-luminance space so low-brightness OLED green-tint compensation transitions smoothly
     * without distorting mid/high brightness, then normalizes per-knot highlight gains.
     */
    public static BrightnessCurve fitScientificBrightnessCurve(List<BrightnessSample> samples) {
        if (samples == null || samples.isEmpty()) {
            return BrightnessCurve.neutral();
        }
        final List<BrightnessSample> sorted = new ArrayList<>(samples);
        Collections.sort(sorted, Comparator.comparingDouble(s -> s.brightness));

        // Deduplicate samples closer than 0.02 by averaging them
        final List<BrightnessSample> merged = new ArrayList<>();
        for (BrightnessSample s : sorted) {
            if (!merged.isEmpty()) {
                final BrightnessSample prev = merged.get(merged.size() - 1);
                if (Math.abs(s.brightness - prev.brightness) < 0.02f) {
                    merged.set(merged.size() - 1, new BrightnessSample(
                            (prev.brightness + s.brightness) * 0.5f,
                            (prev.r + s.r) * 0.5f,
                            (prev.g + s.g) * 0.5f,
                            (prev.b + s.b) * 0.5f));
                    continue;
                }
            }
            merged.add(s);
        }

        // If user did not explicitly calibrate high brightness (> 0.85), anchor 1.0 to neutral
        // so high-brightness reference white point stays unshifted.
        if (merged.get(merged.size() - 1).brightness < 0.85f) {
            merged.add(new BrightnessSample(1.0f, 1.0f, 1.0f, 1.0f));
        }

        final int m = merged.size();
        final float[] ux = new float[m];
        final float[] sr = new float[m];
        final float[] sg = new float[m];
        final float[] sb = new float[m];
        for (int i = 0; i < m; i++) {
            final BrightnessSample s = merged.get(i);
            ux[i] = toLogPerceptual(s.brightness);
            sr[i] = s.r;
            sg[i] = s.g;
            sb[i] = s.b;
        }

        final float[] outX = Arrays.copyOf(DEFAULT_CURVE_X, DEFAULT_CURVE_X.length);
        final float[] outR = new float[outX.length];
        final float[] outG = new float[outX.length];
        final float[] outB = new float[outX.length];
        for (int i = 0; i < outX.length; i++) {
            final float u = toLogPerceptual(outX[i]);
            float r = clamp(evaluateMonotoneCubicSpline(ux, sr, u), MIN_GAIN, MAX_GAIN);
            float g = clamp(evaluateMonotoneCubicSpline(ux, sg, u), MIN_GAIN, MAX_GAIN);
            float b = clamp(evaluateMonotoneCubicSpline(ux, sb, u), MIN_GAIN, MAX_GAIN);
            // Normalize so max channel is at most 1.0 and preserves brightness headroom
            final float peak = Math.max(r, Math.max(g, b));
            if (peak > 0.01f && peak < 1.0f) {
                // Keep relative channel ratio while avoiding unnecessary brightness loss
                final float boost = Math.min(1.0f / peak, 1.15f);
                r = clamp(r * boost, MIN_GAIN, MAX_GAIN);
                g = clamp(g * boost, MIN_GAIN, MAX_GAIN);
                b = clamp(b * boost, MIN_GAIN, MAX_GAIN);
            }
            outR[i] = r;
            outG[i] = g;
            outB[i] = b;
        }
        return new BrightnessCurve(outX, outR, outG, outB);
    }

    /**
     * Computes the SurfaceFlinger CTM luminance scale factor for Aurora Ultra Dim (极暗模式).
     *
     * @param intensityPercent User dimming intensity in [0, 100] (higher = darker).
     * @param minFloorPercent  Hard minimum luminance floor in [2, 30] to prevent pitch-black lockout.
     * @return Scalar multiplier in [minFloor, 1.0f].
     */
    public static float computeExtraDimScale(int intensityPercent, int minFloorPercent) {
        final float intensity = clamp(intensityPercent, 0.0f, 100.0f) / 100.0f;
        final float floor = clamp(minFloorPercent, 2.0f, 30.0f) / 100.0f;
        if (intensity <= 0.0f) {
            return 1.0f;
        }
        final float curved = (float) Math.pow(1.0f - intensity, 1.85f);
        return clamp(floor + (1.0f - floor) * curved, floor, 1.0f);
    }

    /**
     * Evaluates a Fritsch-Carlson Monotone Cubic Hermite Spline (PCHIP) at {@code x}.
     *
     * <p>Guarantees C1 continuity and strict local monotonicity between adjacent knots
     * (never overshoots or oscillates like natural cubic splines).
     */
    public static float evaluateMonotoneCubicSpline(float[] xs, float[] ys, float x) {
        if (xs == null || ys == null || xs.length == 0 || xs.length != ys.length) {
            return 1.0f;
        }
        final int n = xs.length;
        if (n == 1 || x <= xs[0]) {
            return ys[0];
        }
        if (x >= xs[n - 1]) {
            return ys[n - 1];
        }
        if (n == 2) {
            final float denom = xs[1] - xs[0];
            if (denom <= 1e-6f) return ys[0];
            final float t = (x - xs[0]) / denom;
            return ys[0] + t * (ys[1] - ys[0]);
        }

        // Compute interval widths and secants.
        final float[] h = new float[n - 1];
        final float[] d = new float[n - 1];
        for (int i = 0; i < n - 1; i++) {
            h[i] = xs[i + 1] - xs[i];
            d[i] = (h[i] > 1e-6f) ? ((ys[i + 1] - ys[i]) / h[i]) : 0.0f;
        }

        // Compute monotone tangents m[i] via Fritsch-Carlson weighted harmonic mean.
        final float[] m = new float[n];
        // Endpoint tangents (one-sided 3-point shape-preserving estimate, clamped).
        m[0] = ((2.0f * h[0] + h[1]) * d[0] - h[0] * d[1]) / Math.max(1e-6f, h[0] + h[1]);
        if (Math.signum(m[0]) != Math.signum(d[0])) {
            m[0] = 0.0f;
        } else if (Math.signum(d[0]) != Math.signum(d[1]) && Math.abs(m[0]) > 3.0f * Math.abs(d[0])) {
            m[0] = 3.0f * d[0];
        }

        m[n - 1] = ((2.0f * h[n - 2] + h[n - 3]) * d[n - 2] - h[n - 2] * d[n - 3])
                / Math.max(1e-6f, h[n - 2] + h[n - 3]);
        if (Math.signum(m[n - 1]) != Math.signum(d[n - 2])) {
            m[n - 1] = 0.0f;
        } else if (Math.signum(d[n - 2]) != Math.signum(d[n - 3])
                && Math.abs(m[n - 1]) > 3.0f * Math.abs(d[n - 2])) {
            m[n - 1] = 3.0f * d[n - 2];
        }

        for (int i = 1; i < n - 1; i++) {
            if (d[i - 1] == 0.0f || d[i] == 0.0f || Math.signum(d[i - 1]) != Math.signum(d[i])) {
                m[i] = 0.0f;
            } else {
                final float w1 = 2.0f * h[i] + h[i - 1];
                final float w2 = h[i] + 2.0f * h[i - 1];
                m[i] = (w1 + w2) / (w1 / d[i - 1] + w2 / d[i]);
            }
        }

        // Locate segment k such that xs[k] <= x <= xs[k+1].
        int k = 0;
        for (int i = 0; i < n - 1; i++) {
            if (x >= xs[i] && x <= xs[i + 1]) {
                k = i;
                break;
            }
        }

        final float hk = h[k];
        if (hk <= 1e-6f) {
            return ys[k];
        }
        final float t = (x - xs[k]) / hk;
        final float t2 = t * t;
        final float t3 = t2 * t;

        final float h00 = 2.0f * t3 - 3.0f * t2 + 1.0f;
        final float h10 = t3 - 2.0f * t2 + t;
        final float h01 = -2.0f * t3 + 3.0f * t2;
        final float h11 = t3 - t2;

        return h00 * ys[k] + h10 * hk * m[k] + h01 * ys[k + 1] + h11 * hk * m[k + 1];
    }

    /**
     * Finds or smoothly interpolates the color calibration profile for {@code currentHz}.
     */
    public static RefreshProfile interpolateRefreshProfile(
            List<RefreshProfile> profiles, float currentHz) {
        if (profiles == null || profiles.isEmpty()) {
            return RefreshProfile.neutral(Math.max(1, Math.round(currentHz)));
        }
        final List<RefreshProfile> sorted = new ArrayList<>(profiles);
        Collections.sort(sorted, Comparator.comparingInt(p -> p.hz));

        if (currentHz <= sorted.get(0).hz) {
            return sorted.get(0);
        }
        final int last = sorted.size() - 1;
        if (currentHz >= sorted.get(last).hz) {
            return sorted.get(last);
        }
        for (int i = 0; i < last; i++) {
            final RefreshProfile lo = sorted.get(i);
            final RefreshProfile hi = sorted.get(i + 1);
            if (Math.abs(currentHz - lo.hz) < 0.5f) {
                return lo;
            }
            if (Math.abs(currentHz - hi.hz) < 0.5f) {
                return hi;
            }
            if (currentHz > lo.hz && currentHz < hi.hz) {
                final float t = (currentHz - lo.hz) / (float) (hi.hz - lo.hz);
                return new RefreshProfile(
                        Math.round(currentHz),
                        lerp(lo.r, hi.r, t),
                        lerp(lo.g, hi.g, t),
                        lerp(lo.b, hi.b, t),
                        lerp(lo.cctShift, hi.cctShift, t),
                        lerp(lo.tintShift, hi.tintShift, t),
                        lerp(lo.saturation, hi.saturation, t));
            }
        }
        return sorted.get(last);
    }

    private static float lerp(float a, float b, float t) {
        return a + (b - a) * t;
    }

    /**
     * Builds a pure scalar dimming 4x4 column-major matrix, or {@code null} if effectively 1.0.
     */
    public static float[] buildScaleMatrix(float scale) {
        final float s = clamp(scale, 0.01f, 1.0f);
        if (Math.abs(s - 1.0f) < IDENTITY_EPSILON) {
            return null;
        }
        final float[] m = new float[16];
        m[0] = s;
        m[5] = s;
        m[10] = s;
        m[15] = 1.0f;
        return m;
    }

    /**
     * Builds a 4x4 column-major SurfaceFlinger color calibration matrix combining:
     * RGB channel gains, CCT warm/cool shift, Green-Magenta tint shift, and Rec.709 saturation.
     *
     * <p>Returns {@code null} when the effective transform is within epsilon of identity so
     * SurfaceFlinger/HWC incurs zero overhead when neutral.
     */
    public static float[] buildCalibrationMatrix(
            float rGain, float gGain, float bGain,
            float cctShift, float tintShift, float saturation) {
        float r = clamp(rGain, MIN_GAIN, MAX_GAIN);
        float g = clamp(gGain, MIN_GAIN, MAX_GAIN);
        float b = clamp(bGain, MIN_GAIN, MAX_GAIN);

        // CCT shift [-50, +50]: positive = warmer (trim B, slightly warm G), negative = cooler (trim R, G).
        final float cct = clamp(cctShift, MIN_SHIFT, MAX_SHIFT) / 50.0f;
        if (cct > 0.0f) {
            b *= (1.0f - 0.28f * cct);
            g *= (1.0f - 0.06f * cct);
        } else if (cct < 0.0f) {
            final float cool = -cct;
            r *= (1.0f - 0.22f * cool);
            g *= (1.0f - 0.05f * cool);
        }

        // Green-Magenta tint [-50, +50]: negative = anti-green (trim G), positive = greenish (trim R & B).
        final float tint = clamp(tintShift, MIN_SHIFT, MAX_SHIFT) / 50.0f;
        if (tint < 0.0f) {
            g *= (1.0f - 0.22f * (-tint));
        } else if (tint > 0.0f) {
            r *= (1.0f - 0.14f * tint);
            b *= (1.0f - 0.14f * tint);
        }

        // Normalize so no channel ever exceeds 1.0 (prevents highlight clipping).
        final float maxChannel = Math.max(1.0f, Math.max(r, Math.max(g, b)));
        r = clamp(r / maxChannel, 0.20f, 1.0f);
        g = clamp(g / maxChannel, 0.20f, 1.0f);
        b = clamp(b / maxChannel, 0.20f, 1.0f);

        final float sat = clamp(saturation, MIN_SATURATION, MAX_SATURATION);
        if (Math.abs(r - 1.0f) < IDENTITY_EPSILON
                && Math.abs(g - 1.0f) < IDENTITY_EPSILON
                && Math.abs(b - 1.0f) < IDENTITY_EPSILON
                && Math.abs(sat - 1.0f) < IDENTITY_EPSILON) {
            return null;
        }

        // Saturation matrix S (column-major):
        // M_out = diag(r, g, b, 1) * S
        // For column j in {0,1,2} and row i in {0,1,2}:
        //   S[col=j, row=i] = (1 - sat) * luma[j] + (i == j ? sat : 0)
        // Scaling row i by gain[i]:
        //   M[col=j, row=i] = gain[i] * S[col=j, row=i]
        final float invSat = 1.0f - sat;
        final float lr = invSat * LUMA_R;
        final float lg = invSat * LUMA_G;
        final float lb = invSat * LUMA_B;

        final float[] m = new float[16];
        // Column 0 (R input -> R, G, B outputs)
        m[0] = r * (lr + sat);
        m[1] = g * lr;
        m[2] = b * lr;
        m[3] = 0.0f;
        // Column 1 (G input -> R, G, B outputs)
        m[4] = r * lg;
        m[5] = g * (lg + sat);
        m[6] = b * lg;
        m[7] = 0.0f;
        // Column 2 (B input -> R, G, B outputs)
        m[8] = r * lb;
        m[9] = g * lb;
        m[10] = b * (lb + sat);
        m[11] = 0.0f;
        // Column 3 (alpha / translation)
        m[12] = 0.0f;
        m[13] = 0.0f;
        m[14] = 0.0f;
        m[15] = 1.0f;
        return m;
    }

    /** Serializes a BrightnessCurve to a compact Settings.Secure string. */
    public static String serializeBrightnessCurve(BrightnessCurve curve) {
        if (curve == null || curve.x == null || curve.x.length == 0) {
            return "";
        }
        return joinFloats(curve.x) + "|" + joinFloats(curve.r)
                + "|" + joinFloats(curve.g) + "|" + joinFloats(curve.b);
    }

    /** Parses a BrightnessCurve string; falls back to neutral on null or malformed data. */
    public static BrightnessCurve parseBrightnessCurve(String raw) {
        if (raw == null || raw.trim().isEmpty()) {
            return BrightnessCurve.neutral();
        }
        final String[] parts = raw.trim().split("\\|");
        if (parts.length != 4) {
            return BrightnessCurve.neutral();
        }
        final float[] x = parseFloatList(parts[0], 0.0f, 1.0f);
        final float[] r = parseFloatList(parts[1], MIN_GAIN, MAX_GAIN);
        final float[] g = parseFloatList(parts[2], MIN_GAIN, MAX_GAIN);
        final float[] b = parseFloatList(parts[3], MIN_GAIN, MAX_GAIN);
        if (x == null || r == null || g == null || b == null
                || x.length < 2 || x.length > 9
                || r.length != x.length || g.length != x.length || b.length != x.length) {
            return BrightnessCurve.neutral();
        }
        for (int i = 1; i < x.length; i++) {
            if (x[i] <= x[i - 1]) {
                return BrightnessCurve.neutral();
            }
        }
        return new BrightnessCurve(x, r, g, b);
    }

    /** Serializes refresh-rate calibration profiles to a compact Settings.Secure string. */
    public static String serializeRefreshProfiles(List<RefreshProfile> profiles) {
        if (profiles == null || profiles.isEmpty()) {
            return "";
        }
        final List<RefreshProfile> sorted = new ArrayList<>(profiles);
        Collections.sort(sorted, Comparator.comparingInt(p -> p.hz));
        final StringBuilder sb = new StringBuilder();
        for (int i = 0; i < sorted.size(); i++) {
            final RefreshProfile p = sorted.get(i);
            if (i > 0) sb.append(';');
            sb.append(String.format(Locale.US, "%d:%.3f,%.3f,%.3f,%.1f,%.1f,%.3f",
                    p.hz, p.r, p.g, p.b, p.cctShift, p.tintShift, p.saturation));
        }
        return sb.toString();
    }

    /** Parses refresh-rate calibration profiles; skips malformed entries gracefully. */
    public static List<RefreshProfile> parseRefreshProfiles(String raw) {
        final List<RefreshProfile> out = new ArrayList<>();
        if (raw == null || raw.trim().isEmpty()) {
            return out;
        }
        final String[] entries = raw.trim().split(";");
        for (String entry : entries) {
            final String trimmed = entry.trim();
            if (trimmed.isEmpty()) continue;
            final int colon = trimmed.indexOf(':');
            if (colon <= 0 || colon >= trimmed.length() - 1) continue;
            try {
                final int hz = Integer.parseInt(trimmed.substring(0, colon).trim());
                final String[] vals = trimmed.substring(colon + 1).split(",");
                if (vals.length != 6 || hz < 1 || hz > 480) continue;
                out.add(new RefreshProfile(
                        hz,
                        Float.parseFloat(vals[0].trim()),
                        Float.parseFloat(vals[1].trim()),
                        Float.parseFloat(vals[2].trim()),
                        Float.parseFloat(vals[3].trim()),
                        Float.parseFloat(vals[4].trim()),
                        Float.parseFloat(vals[5].trim())));
            } catch (NumberFormatException ignored) {
                // Skip invalid entry.
            }
        }
        Collections.sort(out, Comparator.comparingInt(p -> p.hz));
        return out;
    }

    private static String joinFloats(float[] arr) {
        final StringBuilder sb = new StringBuilder();
        for (int i = 0; i < arr.length; i++) {
            if (i > 0) sb.append(',');
            sb.append(String.format(Locale.US, "%.3f", arr[i]));
        }
        return sb.toString();
    }

    private static float[] parseFloatList(String csv, float min, float max) {
        final String[] tokens = csv.split(",");
        final float[] out = new float[tokens.length];
        for (int i = 0; i < tokens.length; i++) {
            try {
                final float v = Float.parseFloat(tokens[i].trim());
                if (Float.isNaN(v) || Float.isInfinite(v)) return null;
                out[i] = clamp(v, min, max);
            } catch (NumberFormatException e) {
                return null;
            }
        }
        return out;
    }
}
