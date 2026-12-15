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

import static com.android.server.display.color.DisplayTransformManager.LEVEL_COLOR_MATRIX_AURORA_COLOR_CALIBRATION;
import static com.android.server.display.color.DisplayTransformManager.LEVEL_COLOR_MATRIX_AURORA_DC_DIMMING;
import static com.android.server.display.color.DisplayTransformManager.LEVEL_COLOR_MATRIX_AURORA_EXTRA_DIM;

import android.annotation.NonNull;
import android.annotation.Nullable;
import android.content.ContentResolver;
import android.content.Context;
import android.database.ContentObserver;
import android.hardware.display.DisplayManager;
import android.net.Uri;
import android.os.Handler;
import android.os.PowerManager;
import android.os.UserHandle;
import android.provider.Settings;
import android.util.Slog;
import android.view.Display;

import com.android.internal.annotations.GuardedBy;
import com.android.server.LocalServices;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/**
 * Unified system_server controller for Aurora Display Optics:
 * <ol>
 *   <li>Pseudo-DC Dimming (System CTM universal backend + optional kernel sysfs HW DC backend)</li>
 *   <li>Aurora Ultra Dim (extended smooth-curve dimming with anti-blackout floor & reboot reset)</li>
 *   <li>Screen Color Calibration (per-refresh-rate profiles + PCHIP brightness curve calibration)</li>
 * </ol>
 */
public final class AuroraDisplayOpticsController implements AuroraDisplayOpticsInternal {

    private static final String TAG = "AuroraDisplayOptics";

    // Pseudo-DC Dimming Secure Settings keys
    public static final String KEY_DC_ENABLED = "aurora_display_dc_enabled";
    public static final String KEY_DC_MODE = "aurora_display_dc_mode"; // 0=Auto, 1=CTM, 2=Hardware
    public static final String KEY_DC_THRESHOLD = "aurora_display_dc_threshold"; // 20..100 (%)
    public static final String KEY_DC_MIN_SCALE = "aurora_display_dc_min_scale"; // 2..25 (%)
    public static final String KEY_DC_GAMMA = "aurora_display_dc_gamma"; // 100..280 (x0.01)
    public static final String KEY_DC_HW_NODE = "aurora_display_dc_hw_node";
    // Pseudo-DC color compensation keys
    public static final String KEY_DC_R = "aurora_display_dc_r"; // 50..100 (%)
    public static final String KEY_DC_G = "aurora_display_dc_g"; // 50..100 (%)
    public static final String KEY_DC_B = "aurora_display_dc_b"; // 50..100 (%)
    public static final String KEY_DC_CCT = "aurora_display_dc_cct"; // -50..+50
    public static final String KEY_DC_TINT = "aurora_display_dc_tint"; // -50..+50
    public static final String KEY_DC_SAT = "aurora_display_dc_sat"; // 50..150 (%)
    public static final String KEY_DC_COLOR_BLEND = "aurora_display_dc_color_blend"; // 1=depth blend, 0=full

    // Live compare temporary bypass bitmask (not persisted across reboot)
    // bit 0 (1): bypass DC color compensation
    // bit 1 (2): bypass Screen Color Calibration
    // bit 2 (4): bypass entire Pseudo-DC (for full before/after compare)
    public static final String KEY_COMPARE_BYPASS = "aurora_display_compare_bypass";
    public static final int BYPASS_DC_COLOR = 1;
    public static final int BYPASS_CALIB = 2;
    public static final int BYPASS_DC_ALL = 4;

    // Ultra Dim (极暗模式) Secure Settings keys
    public static final String KEY_EXTRA_DIM_ENABLED = "aurora_display_extra_dim_enabled";
    public static final String KEY_EXTRA_DIM_INTENSITY = "aurora_display_extra_dim_intensity"; // 0..95 (%)
    public static final String KEY_EXTRA_DIM_MIN_FLOOR = "aurora_display_extra_dim_min_floor"; // 2..20 (%)
    public static final String KEY_EXTRA_DIM_RESET_ON_BOOT = "aurora_display_extra_dim_reset_on_boot";

    // Color Calibration Secure Settings keys
    public static final String KEY_CALIB_ENABLED = "aurora_display_calib_enabled";
    public static final String KEY_CALIB_HZ_ENABLED = "aurora_display_calib_hz_enabled";
    public static final String KEY_CALIB_BRIGHTNESS_ENABLED = "aurora_display_calib_brightness_enabled";
    public static final String KEY_CALIB_HZ_PROFILES = "aurora_display_calib_hz_profiles";
    public static final String KEY_CALIB_BRIGHTNESS_CURVE = "aurora_display_calib_brightness_curve";

    // Read-only telemetry published to Settings UI
    public static final String KEY_OPTICS_STATUS = "aurora_display_optics_status";

    public static final int DC_MODE_AUTO = 0;
    public static final int DC_MODE_CTM = 1;
    public static final int DC_MODE_HARDWARE = 2;

    private static final int DEFAULT_DC_THRESHOLD = 75;
    private static final int DEFAULT_DC_MIN_SCALE = 4;
    private static final int DEFAULT_DC_GAMMA = 200;
    private static final int DEFAULT_EXTRA_DIM_INTENSITY = 50;
    private static final int DEFAULT_EXTRA_DIM_MIN_FLOOR = 3;

    private static final long STATUS_PUBLISH_THROTTLE_MS = 250L;

    /** Known open-source kernel hardware DC dimming sysfs candidates. */
    private static final String[] KNOWN_HW_DC_NODES = new String[] {
            "/sys/class/drm/card0-DSI-1/dimlayer_bl_en",
            "/sys/kernel/oplus_display/dimlayer_bl_en",
            "/sys/devices/platform/soc/soc:qcom,dsi-display-primary/dimlayer_bl_en",
            "/sys/class/backlight/panel0-backlight/dc_dimming",
            "/sys/devices/platform/soc/soc:qcom,dsi-display-primary/msm_fb_ea_enable",
            "/sys/devices/platform/soc/ae00000.qcom,mdss_mdp/drm/card0/card0-DSI-1/dimlayer_bl_en",
    };

    private final Context mContext;
    private final Handler mHandler;
    private final Object mLock = new Object();

    private ContentObserver mObserver;
    private DisplayManager mDisplayManager;
    private boolean mDisplayListenerRegistered;
    private boolean mBootCompleted;
    private boolean mHandledBootReset;
    private int mCurrentUser = UserHandle.USER_NULL;

    @GuardedBy("mLock")
    private Runnable mDefaultDisplayRefreshCallback;

    // Parsed user settings
    @GuardedBy("mLock")
    private boolean mDcEnabled;
    @GuardedBy("mLock")
    private int mDcMode = DC_MODE_AUTO;
    @GuardedBy("mLock")
    private float mDcThreshold = DEFAULT_DC_THRESHOLD / 100.0f;
    @GuardedBy("mLock")
    private float mDcMinScale = DEFAULT_DC_MIN_SCALE / 100.0f;
    @GuardedBy("mLock")
    private float mDcGamma = DEFAULT_DC_GAMMA / 100.0f;
    @GuardedBy("mLock")
    private String mCustomHwNode = "";
    @GuardedBy("mLock")
    private float mDcR = 1.0f;
    @GuardedBy("mLock")
    private float mDcG = 1.0f;
    @GuardedBy("mLock")
    private float mDcB = 1.0f;
    @GuardedBy("mLock")
    private float mDcCct = 0.0f;
    @GuardedBy("mLock")
    private float mDcTint = 0.0f;
    @GuardedBy("mLock")
    private float mDcSat = 1.0f;
    @GuardedBy("mLock")
    private boolean mDcColorBlend = true;
    @GuardedBy("mLock")
    private int mCompareBypass = 0;

    @GuardedBy("mLock")
    private boolean mExtraDimEnabled;
    @GuardedBy("mLock")
    private int mExtraDimIntensity = DEFAULT_EXTRA_DIM_INTENSITY;
    @GuardedBy("mLock")
    private int mExtraDimMinFloor = DEFAULT_EXTRA_DIM_MIN_FLOOR;

    @GuardedBy("mLock")
    private boolean mCalibEnabled;
    @GuardedBy("mLock")
    private boolean mCalibHzEnabled = true;
    @GuardedBy("mLock")
    private boolean mCalibBrightnessEnabled = true;
    @GuardedBy("mLock")
    private List<AuroraDisplayOpticsMath.RefreshProfile> mRefreshProfiles = Collections.emptyList();
    @GuardedBy("mLock")
    private AuroraDisplayOpticsMath.BrightnessCurve mBrightnessCurve =
            AuroraDisplayOpticsMath.BrightnessCurve.neutral();

    // Runtime display & backend state
    @GuardedBy("mLock")
    private String mDetectedHwNode;
    @GuardedBy("mLock")
    private boolean mHwDcWrittenEnabled;
    @GuardedBy("mLock")
    private String mActiveDcBackend = "off";
    @GuardedBy("mLock")
    private int mLastScreenState = Display.STATE_UNKNOWN;
    @GuardedBy("mLock")
    private float mLastRequestedBacklight = PowerManager.BRIGHTNESS_MAX;
    @GuardedBy("mLock")
    private float mLastCalibBacklight = PowerManager.BRIGHTNESS_MAX;
    @GuardedBy("mLock")
    private float mLastHwBacklight = PowerManager.BRIGHTNESS_MAX;
    @GuardedBy("mLock")
    private float mLastDcScale = 1.0f;
    @GuardedBy("mLock")
    private float mLastExtraDimScale = 1.0f;
    @GuardedBy("mLock")
    private float mCurrentRefreshRate = 60.0f;

    private boolean mStatusPublishScheduled;

    private final DisplayManager.DisplayListener mDisplayListener =
            new DisplayManager.DisplayListener() {
                @Override
                public void onDisplayAdded(int displayId) {}

                @Override
                public void onDisplayRemoved(int displayId) {}

                @Override
                public void onDisplayChanged(int displayId) {
                    if (displayId != Display.DEFAULT_DISPLAY) return;
                    updateCurrentRefreshRate();
                }
            };

    private final Runnable mPublishStatusRunnable = this::publishStatusNow;

    public AuroraDisplayOpticsController(@NonNull Context context, @NonNull Handler handler) {
        mContext = context;
        mHandler = handler;
    }

    public void onBootPhase(int phase) {
        if (phase >= com.android.server.SystemService.PHASE_SYSTEM_SERVICES_READY
                && mDisplayManager == null) {
            mDisplayManager = mContext.getSystemService(DisplayManager.class);
            if (mDisplayManager != null && !mDisplayListenerRegistered) {
                mDisplayManager.registerDisplayListener(
                        mDisplayListener, mHandler, DisplayManager.EVENT_TYPE_DISPLAY_REFRESH_RATE);
                mDisplayListenerRegistered = true;
                updateCurrentRefreshRate();
            }
        }
        if (phase >= com.android.server.SystemService.PHASE_BOOT_COMPLETED) {
            mBootCompleted = true;
            probeHardwareDcNode();
            if (mCurrentUser != UserHandle.USER_NULL) {
                setUpForUser(mCurrentUser);
            }
        }
    }

    public void onUserChanged(int userId) {
        tearDown();
        mCurrentUser = userId;
        if (mBootCompleted && mCurrentUser != UserHandle.USER_NULL) {
            setUpForUser(mCurrentUser);
        }
    }

    public void tearDown() {
        if (mObserver != null) {
            mContext.getContentResolver().unregisterContentObserver(mObserver);
            mObserver = null;
        }
        mHandler.removeCallbacks(mPublishStatusRunnable);
        mStatusPublishScheduled = false;
        clearAllMatrices();
        writeHardwareDcNodeLockedSafe(false);
    }

    private void setUpForUser(int userId) {
        if (mObserver != null) {
            mContext.getContentResolver().unregisterContentObserver(mObserver);
            mObserver = null;
        }
        final ContentResolver cr = mContext.getContentResolver();

        // Safety guardrail: auto-disable Ultra Dim on reboot if configured (default ON),
        // and clear any temporary compare bypass bitmask.
        if (!mHandledBootReset) {
            mHandledBootReset = true;
            Settings.Secure.putIntForUser(cr, KEY_COMPARE_BYPASS, 0, userId);
            final boolean resetOnBoot = Settings.Secure.getIntForUser(
                    cr, KEY_EXTRA_DIM_RESET_ON_BOOT, 1, userId) != 0;
            if (resetOnBoot && Settings.Secure.getIntForUser(
                    cr, KEY_EXTRA_DIM_ENABLED, 0, userId) != 0) {
                Slog.i(TAG, "Auto-disabling Aurora Ultra Dim on boot for visibility safety");
                Settings.Secure.putIntForUser(cr, KEY_EXTRA_DIM_ENABLED, 0, userId);
            }
        }

        mObserver = new ContentObserver(mHandler) {
            @Override
            public void onChange(boolean selfChange, @Nullable Uri uri) {
                if (uri != null && Settings.Secure.REDUCE_BRIGHT_COLORS_ACTIVATED
                        .equals(uri.getLastPathSegment())) {
                    final boolean rbcActive = Settings.Secure.getIntForUser(
                            cr, Settings.Secure.REDUCE_BRIGHT_COLORS_ACTIVATED, 0, userId) != 0;
                    if (rbcActive && Settings.Secure.getIntForUser(
                            cr, KEY_EXTRA_DIM_ENABLED, 0, userId) != 0) {
                        Settings.Secure.putIntForUser(cr, KEY_EXTRA_DIM_ENABLED, 0, userId);
                    }
                    return;
                }
                reloadSettingsAndApply(userId);
            }
        };

        final String[] keys = new String[] {
                KEY_DC_ENABLED, KEY_DC_MODE, KEY_DC_THRESHOLD, KEY_DC_MIN_SCALE,
                KEY_DC_GAMMA, KEY_DC_HW_NODE,
                KEY_DC_R, KEY_DC_G, KEY_DC_B, KEY_DC_CCT, KEY_DC_TINT, KEY_DC_SAT,
                KEY_DC_COLOR_BLEND, KEY_COMPARE_BYPASS,
                KEY_EXTRA_DIM_ENABLED, KEY_EXTRA_DIM_INTENSITY, KEY_EXTRA_DIM_MIN_FLOOR,
                Settings.Secure.REDUCE_BRIGHT_COLORS_ACTIVATED,
                KEY_CALIB_ENABLED, KEY_CALIB_HZ_ENABLED, KEY_CALIB_BRIGHTNESS_ENABLED,
                KEY_CALIB_HZ_PROFILES, KEY_CALIB_BRIGHTNESS_CURVE
        };
        for (String key : keys) {
            cr.registerContentObserver(Settings.Secure.getUriFor(key), false, mObserver, userId);
        }

        updateCurrentRefreshRate();
        reloadSettingsAndApply(userId);
    }

    private void probeHardwareDcNode() {
        writeHardwareDcNodeLockedSafe(false);
        String custom;
        synchronized (mLock) {
            custom = mCustomHwNode;
        }
        String found = null;
        if (custom != null && !custom.isEmpty() && isWritableSysfs(custom)) {
            found = custom;
        } else {
            for (String candidate : KNOWN_HW_DC_NODES) {
                if (isWritableSysfs(candidate)) {
                    found = candidate;
                    break;
                }
            }
        }
        synchronized (mLock) {
            mDetectedHwNode = found;
        }
        if (found != null) {
            Slog.i(TAG, "Detected writable hardware DC dimming node: " + found);
        } else {
            Slog.i(TAG, "No writable hardware DC sysfs node detected; System CTM Pseudo-DC ready");
        }
    }

    private static boolean isWritableSysfs(String path) {
        try {
            final File f = new File(path);
            return f.exists() && f.isFile() && f.canWrite();
        } catch (SecurityException e) {
            return false;
        }
    }

    private void reloadSettingsAndApply(int userId) {
        final ContentResolver cr = mContext.getContentResolver();
        final boolean dcEnabled = Settings.Secure.getIntForUser(cr, KEY_DC_ENABLED, 0, userId) != 0;
        final int dcMode = Settings.Secure.getIntForUser(cr, KEY_DC_MODE, DC_MODE_AUTO, userId);
        final int dcThresholdPct = Settings.Secure.getIntForUser(
                cr, KEY_DC_THRESHOLD, DEFAULT_DC_THRESHOLD, userId);
        final int dcMinScalePct = Settings.Secure.getIntForUser(
                cr, KEY_DC_MIN_SCALE, DEFAULT_DC_MIN_SCALE, userId);
        final int dcGammaX100 = Settings.Secure.getIntForUser(
                cr, KEY_DC_GAMMA, DEFAULT_DC_GAMMA, userId);
        final String customNode = Settings.Secure.getStringForUser(cr, KEY_DC_HW_NODE, userId);
        final int dcR = Settings.Secure.getIntForUser(cr, KEY_DC_R, 100, userId);
        final int dcG = Settings.Secure.getIntForUser(cr, KEY_DC_G, 100, userId);
        final int dcB = Settings.Secure.getIntForUser(cr, KEY_DC_B, 100, userId);
        final int dcCct = Settings.Secure.getIntForUser(cr, KEY_DC_CCT, 0, userId);
        final int dcTint = Settings.Secure.getIntForUser(cr, KEY_DC_TINT, 0, userId);
        final int dcSat = Settings.Secure.getIntForUser(cr, KEY_DC_SAT, 100, userId);
        final boolean dcColorBlend = Settings.Secure.getIntForUser(
                cr, KEY_DC_COLOR_BLEND, 1, userId) != 0;
        final int compareBypass = Settings.Secure.getIntForUser(
                cr, KEY_COMPARE_BYPASS, 0, userId);

        final boolean extraDimEnabled = Settings.Secure.getIntForUser(
                cr, KEY_EXTRA_DIM_ENABLED, 0, userId) != 0;
        final int extraDimIntensity = Settings.Secure.getIntForUser(
                cr, KEY_EXTRA_DIM_INTENSITY, DEFAULT_EXTRA_DIM_INTENSITY, userId);
        final int extraDimMinFloor = Settings.Secure.getIntForUser(
                cr, KEY_EXTRA_DIM_MIN_FLOOR, DEFAULT_EXTRA_DIM_MIN_FLOOR, userId);

        final boolean calibEnabled = Settings.Secure.getIntForUser(
                cr, KEY_CALIB_ENABLED, 0, userId) != 0;
        final boolean calibHzEnabled = Settings.Secure.getIntForUser(
                cr, KEY_CALIB_HZ_ENABLED, 1, userId) != 0;
        final boolean calibBrightnessEnabled = Settings.Secure.getIntForUser(
                cr, KEY_CALIB_BRIGHTNESS_ENABLED, 1, userId) != 0;
        final String hzProfilesRaw = Settings.Secure.getStringForUser(
                cr, KEY_CALIB_HZ_PROFILES, userId);
        final String curveRaw = Settings.Secure.getStringForUser(
                cr, KEY_CALIB_BRIGHTNESS_CURVE, userId);

        final boolean customNodeChanged;
        final Runnable refreshCallback;
        synchronized (mLock) {
            final String newCustom = customNode == null ? "" : customNode.trim();
            customNodeChanged = !newCustom.equals(mCustomHwNode);
            mCustomHwNode = newCustom;

            mDcEnabled = dcEnabled;
            mDcMode = dcMode;
            mDcThreshold = AuroraDisplayOpticsMath.clamp(dcThresholdPct / 100.0f, 0.20f, 1.00f);
            mDcMinScale = AuroraDisplayOpticsMath.clamp(dcMinScalePct / 100.0f, 0.02f, 0.25f);
            mDcGamma = AuroraDisplayOpticsMath.clamp(dcGammaX100 / 100.0f, 1.00f, 2.80f);
            mDcR = AuroraDisplayOpticsMath.clamp(dcR / 100.0f, 0.50f, 1.00f);
            mDcG = AuroraDisplayOpticsMath.clamp(dcG / 100.0f, 0.50f, 1.00f);
            mDcB = AuroraDisplayOpticsMath.clamp(dcB / 100.0f, 0.50f, 1.00f);
            mDcCct = AuroraDisplayOpticsMath.clamp(dcCct, -50.0f, 50.0f);
            mDcTint = AuroraDisplayOpticsMath.clamp(dcTint, -50.0f, 50.0f);
            mDcSat = AuroraDisplayOpticsMath.clamp(dcSat / 100.0f, 0.50f, 1.50f);
            mDcColorBlend = dcColorBlend;
            mCompareBypass = compareBypass;

            mExtraDimEnabled = extraDimEnabled;
            mExtraDimIntensity = Math.max(0, Math.min(95, extraDimIntensity));
            mExtraDimMinFloor = Math.max(2, Math.min(20, extraDimMinFloor));

            mCalibEnabled = calibEnabled;
            mCalibHzEnabled = calibHzEnabled;
            mCalibBrightnessEnabled = calibBrightnessEnabled;
            mRefreshProfiles = AuroraDisplayOpticsMath.parseRefreshProfiles(hzProfilesRaw);
            mBrightnessCurve = AuroraDisplayOpticsMath.parseBrightnessCurve(curveRaw);

            refreshCallback = mDefaultDisplayRefreshCallback;
        }

        if (extraDimEnabled && Settings.Secure.getIntForUser(
                cr, Settings.Secure.REDUCE_BRIGHT_COLORS_ACTIVATED, 0, userId) != 0) {
            Settings.Secure.putIntForUser(
                    cr, Settings.Secure.REDUCE_BRIGHT_COLORS_ACTIVATED, 0, userId);
        }

        if (customNodeChanged) {
            probeHardwareDcNode();
        }

        applyExtraDimMatrix();
        applyCalibrationMatrix();
        applyDcHardwareOrScheduleBacklight(refreshCallback);
        scheduleStatusPublish();
    }

    private void applyDcHardwareOrScheduleBacklight(@Nullable Runnable refreshCallback) {
        final boolean useHw;
        final boolean dcEnabled;
        synchronized (mLock) {
            dcEnabled = mDcEnabled;
            useHw = shouldUseHardwareDcLocked();
        }

        if (!dcEnabled) {
            writeHardwareDcNodeLockedSafe(false);
            setColorMatrix(LEVEL_COLOR_MATRIX_AURORA_DC_DIMMING, null);
            synchronized (mLock) {
                mActiveDcBackend = "off";
                mLastDcScale = 1.0f;
            }
        } else if (useHw) {
            final boolean ok = writeHardwareDcNodeLockedSafe(true);
            if (ok) {
                setColorMatrix(LEVEL_COLOR_MATRIX_AURORA_DC_DIMMING, null);
                synchronized (mLock) {
                    mActiveDcBackend = "hardware";
                    mLastDcScale = 1.0f;
                }
            } else {
                // Graceful fallback to universal System CTM Pseudo-DC
                synchronized (mLock) {
                    mDetectedHwNode = null;
                    mActiveDcBackend = "ctm_fallback";
                }
            }
        } else {
            writeHardwareDcNodeLockedSafe(false);
            synchronized (mLock) {
                mActiveDcBackend = "ctm";
            }
        }

        // Trigger DisplayPowerState to re-evaluate backlight & CTM scale immediately.
        if (refreshCallback != null) {
            refreshCallback.run();
        }
    }

    @GuardedBy("mLock")
    private boolean shouldUseHardwareDcLocked() {
        if (!mDcEnabled || mDetectedHwNode == null) {
            return false;
        }
        return mDcMode == DC_MODE_AUTO || mDcMode == DC_MODE_HARDWARE;
    }

    @GuardedBy("mLock")
    private boolean shouldUseCtmPseudoDcLocked() {
        if (!mDcEnabled) {
            return false;
        }
        return !shouldUseHardwareDcLocked();
    }

    private boolean writeHardwareDcNodeLockedSafe(boolean enable) {
        final String node;
        synchronized (mLock) {
            node = mDetectedHwNode;
            if (node == null) {
                mHwDcWrittenEnabled = false;
                return false;
            }
            if (mHwDcWrittenEnabled == enable) {
                return true;
            }
        }
        try (FileOutputStream fos = new FileOutputStream(node)) {
            fos.write((enable ? "1\n" : "0\n").getBytes(StandardCharsets.US_ASCII));
            fos.flush();
            synchronized (mLock) {
                mHwDcWrittenEnabled = enable;
            }
            return true;
        } catch (IOException | SecurityException e) {
            Slog.w(TAG, "Failed writing hardware DC node " + node + ": " + e.getMessage());
            synchronized (mLock) {
                mHwDcWrittenEnabled = false;
            }
            return false;
        }
    }

    @Override
    public boolean transformBacklight(
            int displayId,
            int screenState,
            float requestedBacklight,
            float requestedSdrBacklight,
            float[] outBacklight) {
        outBacklight[0] = requestedBacklight;
        outBacklight[1] = requestedSdrBacklight;

        if (displayId != Display.DEFAULT_DISPLAY) {
            return false;
        }

        final boolean isDisplayStateOn = (screenState == Display.STATE_ON);
        final boolean isScreenOn = isDisplayStateOn
                && !Float.isNaN(requestedBacklight)
                && requestedBacklight >= PowerManager.BRIGHTNESS_MIN;

        final boolean useCtmDc;
        final boolean useHwDc;
        final float threshold;
        final float minScale;
        final float gamma;
        final float dcR, dcG, dcB, dcCct, dcTint, dcSat;
        final boolean dcColorBlend;
        final boolean bypassDcColor;
        final boolean brightnessChangedSignificantly;
        final boolean stateChangedToOrFromOn;
        final boolean calibActive;
        final boolean extraDimEnabled;

        synchronized (mLock) {
            final boolean wasDisplayStateOn = (mLastScreenState == Display.STATE_ON);
            stateChangedToOrFromOn = (wasDisplayStateOn != isDisplayStateOn);
            mLastScreenState = screenState;
            brightnessChangedSignificantly = isScreenOn
                    && Math.abs(requestedBacklight - mLastCalibBacklight) >= 0.002f;
            if (isScreenOn) {
                mLastRequestedBacklight = requestedBacklight;
                if (brightnessChangedSignificantly) {
                    mLastCalibBacklight = requestedBacklight;
                }
            }
            final boolean bypassDcAll = (mCompareBypass & BYPASS_DC_ALL) != 0;
            useCtmDc = isScreenOn && !bypassDcAll && shouldUseCtmPseudoDcLocked();
            useHwDc = isScreenOn && !bypassDcAll && shouldUseHardwareDcLocked();
            threshold = mDcThreshold;
            minScale = mDcMinScale;
            gamma = mDcGamma;
            dcR = mDcR;
            dcG = mDcG;
            dcB = mDcB;
            dcCct = mDcCct;
            dcTint = mDcTint;
            dcSat = mDcSat;
            dcColorBlend = mDcColorBlend;
            bypassDcColor = (mCompareBypass & BYPASS_DC_COLOR) != 0;
            calibActive = mCalibEnabled && mCalibBrightnessEnabled;
            extraDimEnabled = mExtraDimEnabled;
        }

        if (stateChangedToOrFromOn) {
            if (!isDisplayStateOn) {
                setColorMatrix(LEVEL_COLOR_MATRIX_AURORA_EXTRA_DIM, null);
                setColorMatrix(LEVEL_COLOR_MATRIX_AURORA_COLOR_CALIBRATION, null);
                writeHardwareDcNodeLockedSafe(false);
            } else {
                applyExtraDimMatrix();
                applyCalibrationMatrix();
                if (useHwDc) {
                    writeHardwareDcNodeLockedSafe(true);
                }
            }
        } else if (extraDimEnabled && !isDisplayStateOn) {
            setColorMatrix(LEVEL_COLOR_MATRIX_AURORA_EXTRA_DIM, null);
        }

        boolean modified = false;
        float dcScale = 1.0f;
        float hwBacklight = requestedBacklight;
        float hwSdrBacklight = requestedSdrBacklight;

        if (useCtmDc) {
            // Only engage Pseudo-DC when physical backlight would drop below the flicker-free floor.
            if (requestedBacklight < threshold) {
                hwBacklight = AuroraDisplayOpticsMath.computePseudoDcBacklight(
                        requestedBacklight, threshold);
                if (!Float.isNaN(requestedSdrBacklight)
                        && requestedSdrBacklight >= PowerManager.BRIGHTNESS_MIN
                        && requestedSdrBacklight < threshold) {
                    hwSdrBacklight = threshold;
                }
                final boolean linear = isLinearColorMatrix();
                dcScale = AuroraDisplayOpticsMath.computePseudoDcScale(
                        requestedBacklight, threshold, gamma, minScale, linear);
                outBacklight[0] = hwBacklight;
                outBacklight[1] = hwSdrBacklight;
                modified = true;
            }
            final float[] dcMatrix = bypassDcColor
                    ? AuroraDisplayOpticsMath.buildScaleMatrix(dcScale)
                    : AuroraDisplayOpticsMath.buildPseudoDcMatrix(
                            dcScale, dcR, dcG, dcB, dcCct, dcTint, dcSat, dcColorBlend);
            setColorMatrix(LEVEL_COLOR_MATRIX_AURORA_DC_DIMMING, dcMatrix);
        } else if (!isDisplayStateOn || !shouldUseCtmPseudoDcLocked() || (mCompareBypass & BYPASS_DC_ALL) != 0) {
            // Only clear DC matrix when leaving STATE_ON or when DC is disabled/bypassed;
            // avoid clearing it mid-ColorFade while panel backlight is still on.
            setColorMatrix(LEVEL_COLOR_MATRIX_AURORA_DC_DIMMING, null);
        }

        synchronized (mLock) {
            if (isScreenOn) {
                mLastHwBacklight = hwBacklight;
            }
            mLastDcScale = dcScale;
        }

        if (isDisplayStateOn && calibActive && brightnessChangedSignificantly) {
            applyCalibrationMatrix();
        }
        if (brightnessChangedSignificantly || modified) {
            scheduleStatusPublish();
        }
        return modified;
    }

    @Override
    public void registerBacklightRefreshCallback(int displayId, Runnable callback) {
        if (displayId != Display.DEFAULT_DISPLAY) return;
        synchronized (mLock) {
            mDefaultDisplayRefreshCallback = callback;
        }
    }

    @Override
    public void unregisterBacklightRefreshCallback(int displayId, Runnable callback) {
        if (displayId != Display.DEFAULT_DISPLAY) return;
        synchronized (mLock) {
            if (mDefaultDisplayRefreshCallback == callback) {
                mDefaultDisplayRefreshCallback = null;
            }
        }
    }

    private void updateCurrentRefreshRate() {
        if (mDisplayManager == null) return;
        final Display display = mDisplayManager.getDisplay(Display.DEFAULT_DISPLAY);
        if (display == null) return;
        final float hz = display.getRefreshRate();
        if (hz <= 0.0f) return;

        final boolean changed;
        synchronized (mLock) {
            changed = Math.abs(hz - mCurrentRefreshRate) >= 0.5f;
            mCurrentRefreshRate = hz;
        }
        if (changed) {
            applyCalibrationMatrix();
            scheduleStatusPublish();
        }
    }

    private void applyExtraDimMatrix() {
        final boolean enabled;
        final int intensity;
        final int minFloor;
        final boolean isStateOn;
        synchronized (mLock) {
            enabled = mExtraDimEnabled;
            intensity = mExtraDimIntensity;
            minFloor = mExtraDimMinFloor;
            isStateOn = mLastScreenState == Display.STATE_UNKNOWN || mLastScreenState == Display.STATE_ON;
        }
        if (!enabled || !isStateOn) {
            setColorMatrix(LEVEL_COLOR_MATRIX_AURORA_EXTRA_DIM, null);
            synchronized (mLock) {
                mLastExtraDimScale = 1.0f;
            }
            return;
        }
        final float scale = AuroraDisplayOpticsMath.computeExtraDimScale(intensity, minFloor);
        setColorMatrix(LEVEL_COLOR_MATRIX_AURORA_EXTRA_DIM,
                AuroraDisplayOpticsMath.buildScaleMatrix(scale));
        synchronized (mLock) {
            mLastExtraDimScale = scale;
        }
    }

    private void applyCalibrationMatrix() {
        final boolean enabled;
        final boolean hzEnabled;
        final boolean brightnessEnabled;
        final List<AuroraDisplayOpticsMath.RefreshProfile> profiles;
        final AuroraDisplayOpticsMath.BrightnessCurve curve;
        final float currentHz;
        final float brightness;

        final boolean bypassCalib;
        synchronized (mLock) {
            enabled = mCalibEnabled;
            hzEnabled = mCalibHzEnabled;
            brightnessEnabled = mCalibBrightnessEnabled;
            profiles = mRefreshProfiles;
            curve = mBrightnessCurve;
            currentHz = mCurrentRefreshRate;
            brightness = AuroraDisplayOpticsMath.clamp(mLastRequestedBacklight, 0.0f, 1.0f);
            bypassCalib = (mCompareBypass & BYPASS_CALIB) != 0;
        }

        if (!enabled || bypassCalib || (!hzEnabled && !brightnessEnabled)) {
            setColorMatrix(LEVEL_COLOR_MATRIX_AURORA_COLOR_CALIBRATION, null);
            return;
        }

        float r = 1.0f;
        float g = 1.0f;
        float b = 1.0f;
        float cctShift = 0.0f;
        float tintShift = 0.0f;
        float saturation = 1.0f;

        if (hzEnabled && !profiles.isEmpty()) {
            final AuroraDisplayOpticsMath.RefreshProfile p =
                    AuroraDisplayOpticsMath.interpolateRefreshProfile(profiles, currentHz);
            r *= p.r;
            g *= p.g;
            b *= p.b;
            cctShift = p.cctShift;
            tintShift = p.tintShift;
            saturation = p.saturation;
        }

        if (brightnessEnabled && curve != null && !curve.isNeutral()) {
            r *= curve.evaluateR(brightness);
            g *= curve.evaluateG(brightness);
            b *= curve.evaluateB(brightness);
        }

        final float[] matrix = AuroraDisplayOpticsMath.buildCalibrationMatrix(
                r, g, b, cctShift, tintShift, saturation);
        setColorMatrix(LEVEL_COLOR_MATRIX_AURORA_COLOR_CALIBRATION, matrix);
    }

    private void clearAllMatrices() {
        setColorMatrix(LEVEL_COLOR_MATRIX_AURORA_DC_DIMMING, null);
        setColorMatrix(LEVEL_COLOR_MATRIX_AURORA_EXTRA_DIM, null);
        setColorMatrix(LEVEL_COLOR_MATRIX_AURORA_COLOR_CALIBRATION, null);
    }

    private final android.util.SparseArray<float[]> mAppliedColorMatrices =
            new android.util.SparseArray<>();

    private void setColorMatrix(int level, @Nullable float[] matrix) {
        final DisplayTransformManager dtm = LocalServices.getService(DisplayTransformManager.class);
        if (dtm == null) {
            return;
        }
        synchronized (mAppliedColorMatrices) {
            final int idx = mAppliedColorMatrices.indexOfKey(level);
            if (matrix == null) {
                if (idx < 0 || mAppliedColorMatrices.valueAt(idx) == null) {
                    return;
                }
                dtm.setColorMatrix(level, null);
                mAppliedColorMatrices.put(level, null);
            } else {
                final float[] prev = idx >= 0 ? mAppliedColorMatrices.valueAt(idx) : null;
                if (prev != null && java.util.Arrays.equals(prev, matrix)) {
                    return;
                }
                dtm.setColorMatrix(level, matrix);
                mAppliedColorMatrices.put(level, java.util.Arrays.copyOf(matrix, matrix.length));
            }
        }
    }

    private boolean isLinearColorMatrix() {
        final DisplayTransformManager dtm = LocalServices.getService(DisplayTransformManager.class);
        return dtm != null && dtm.needsLinearColorMatrix();
    }

    private void scheduleStatusPublish() {
        if (!mBootCompleted || mCurrentUser == UserHandle.USER_NULL) return;
        synchronized (mLock) {
            if (mStatusPublishScheduled) return;
            mStatusPublishScheduled = true;
        }
        mHandler.postDelayed(mPublishStatusRunnable, STATUS_PUBLISH_THROTTLE_MS);
    }

    private void publishStatusNow() {
        final String status;
        final int userId;
        synchronized (mLock) {
            mStatusPublishScheduled = false;
            userId = mCurrentUser;
            if (userId == UserHandle.USER_NULL) return;
            status = String.format(Locale.US,
                    "backend=%s;hw=%d;req=%.3f;panel=%.3f;dcScale=%.3f;edScale=%.3f;hz=%.1f",
                    mActiveDcBackend,
                    mDetectedHwNode != null ? 1 : 0,
                    AuroraDisplayOpticsMath.clamp(mLastRequestedBacklight, 0.0f, 1.0f),
                    AuroraDisplayOpticsMath.clamp(mLastHwBacklight, 0.0f, 1.0f),
                    mLastDcScale,
                    mLastExtraDimScale,
                    mCurrentRefreshRate);
        }
        try {
            Settings.Secure.putStringForUser(
                    mContext.getContentResolver(), KEY_OPTICS_STATUS, status, userId);
        } catch (RuntimeException e) {
            Slog.w(TAG, "Failed publishing optics status: " + e.getMessage());
        }
    }

    public void dump(PrintWriter pw) {
        synchronized (mLock) {
            pw.println("Aurora Display Optics:");
            pw.println("    Pseudo-DC enabled: " + mDcEnabled
                    + ", mode=" + mDcMode
                    + ", backend=" + mActiveDcBackend
                    + ", hwNode=" + (mDetectedHwNode != null ? mDetectedHwNode : "none"));
            pw.println("    Pseudo-DC params: threshold=" + mDcThreshold
                    + ", minScale=" + mDcMinScale
                    + ", gamma=" + mDcGamma);
            pw.println("    Backlight: state=" + Display.stateToString(mLastScreenState)
                    + ", requested=" + mLastRequestedBacklight
                    + ", hardware=" + mLastHwBacklight
                    + ", dcScale=" + mLastDcScale);
            pw.println("    Ultra Dim: enabled=" + mExtraDimEnabled
                    + ", intensity=" + mExtraDimIntensity
                    + ", minFloor=" + mExtraDimMinFloor
                    + ", scale=" + mLastExtraDimScale);
            pw.println("    Calibration: enabled=" + mCalibEnabled
                    + ", hzEnabled=" + mCalibHzEnabled
                    + ", brightnessEnabled=" + mCalibBrightnessEnabled
                    + ", currentHz=" + mCurrentRefreshRate
                    + ", hzProfiles=" + mRefreshProfiles.size()
                    + ", curveNeutral=" + mBrightnessCurve.isNeutral());
        }
    }
}
