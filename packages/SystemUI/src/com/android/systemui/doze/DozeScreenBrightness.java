/*
 * Copyright (C) 2017 The Android Open Source Project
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

package com.android.systemui.doze;

import static android.os.PowerManager.GO_TO_SLEEP_REASON_TIMEOUT;

import static com.android.systemui.keyguard.WakefulnessLifecycle.WAKEFULNESS_GOING_TO_SLEEP;

import static java.lang.Integer.max;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.ValueAnimator;
import android.annotation.SuppressLint;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.res.Resources;
import android.content.res.TypedArray;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.hardware.display.DisplayManager;
import android.os.Handler;
import android.os.PowerManager;
import android.os.SystemClock;
import android.os.SystemProperties;
import android.os.UserHandle;
import android.provider.Settings;
import android.util.IndentingPrintWriter;
import android.view.Display;
import android.view.animation.PathInterpolator;

import com.android.app.tracing.TraceUtils;
import com.android.internal.R;
import com.android.internal.display.BrightnessSynchronizer;
import com.android.systemui.dagger.qualifiers.Application;
import com.android.systemui.dagger.qualifiers.Main;
import com.android.systemui.doze.dagger.BrightnessSensor;
import com.android.systemui.doze.dagger.DozeScope;
import com.android.systemui.doze.dagger.WrappedService;
import com.android.systemui.keyguard.WakefulnessLifecycle;
import com.android.systemui.scene.shared.flag.SceneContainerFlag;
import com.android.systemui.statusbar.phone.DozeParameters;
import com.android.systemui.statusbar.policy.DevicePostureController;
import com.android.systemui.util.kotlin.JavaAdapterKt;
import com.android.systemui.util.sensors.AsyncSensorManager;
import com.android.systemui.util.settings.SystemSettings;
import com.android.systemui.wallpapers.domain.interactor.WallpaperInteractor;

import kotlin.Unit;

import kotlinx.coroutines.CoroutineScope;
import kotlinx.coroutines.Job;

import java.io.PrintWriter;
import java.util.Arrays;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CancellationException;

import javax.inject.Inject;

/**
 * Controls the screen brightness when dozing.
 */
@DozeScope
public class DozeScreenBrightness extends BroadcastReceiver implements DozeMachine.Part,
        SensorEventListener {
    private static final boolean DEBUG_AOD_BRIGHTNESS = SystemProperties
            .getBoolean("debug.aod_brightness", false);
    protected static final String ACTION_AOD_BRIGHTNESS =
            "com.android.systemui.doze.AOD_BRIGHTNESS";
    protected static final String BRIGHTNESS_BUCKET = "brightness_bucket";

    /**
     * Just before the screen times out from user inactivity, DisplayPowerController dims the screen
     * brightness to the lower of {@link #mScreenBrightnessDim}, or the current brightness minus
     * this amount.
     */
    private final float mScreenBrightnessMinimumDimAmount;
    private final Context mContext;
    private final DozeMachine.Service mDozeService;
    private final DozeHost mDozeHost;
    private final Handler mHandler;
    private final SensorManager mSensorManager;
    private final DisplayManager mDisplayManager;
    private final Optional<Sensor>[] mLightSensorOptional; // light sensors to use per posture
    private final WakefulnessLifecycle mWakefulnessLifecycle;
    private final DozeParameters mDozeParameters;
    private final DevicePostureController mDevicePostureController;
    private final DozeLog mDozeLog;
    private final SystemSettings mSystemSettings;
    private final WallpaperInteractor mWallpaperInteractor;
    private final CoroutineScope mScope;
    private Job mWallpaperSupportsAmbientModeJob = null;
    private boolean mWallpaperSupportsAmbientMode;
    private final float[] mSensorToBrightness;
    private final int[] mSensorToWallpaperScrimOpacity;
    private final int[] mSensorToScrimOpacity;
    private final float mScreenBrightnessDim;
    private final float[] mAutoBrightnessLux;
    private final float[] mAutoBrightnessNits;

    @DevicePostureController.DevicePostureInt
    private int mDevicePosture;
    private boolean mRegistered;
    private final float mDefaultDozeBrightness;
    private boolean mPaused = false;
    private boolean mScreenOff = false;
    private int mLastSensorValue = -1;
    private DozeMachine.State mState = DozeMachine.State.UNINITIALIZED;

    private static final long LIFT_RAMP_MS = 450L;
    private static final long RESTING_DIM_MS = 600L;
    private static final long PULSE_OFF_FADE_MS = 400L;
    private static final long LUX_RAMP_MS = 500L;
    private static final long LUX_DEBOUNCE_MS = 1500L;
    private static final PathInterpolator BRIGHTNESS_EASE =
            new PathInterpolator(0.4f, 0f, 0.2f, 1f);

    private ValueAnimator mBrightnessAnimator;
    private float mCurrentAppliedBrightness = -1f;
    private float mTargetAnimatedBrightness = -1f;
    private boolean mAuroraActiveStage = false;
    private float mAmbientLux = Float.NaN;
    private long mLastLuxApplyMs = 0L;
    private Sensor mAmbientLightSensor;
    private boolean mAmbientLightRegistered = false;
    private final Runnable mActiveTimeoutRunnable = this::onActiveStageTimeout;
    private final Runnable mLiftListener = this::onLiftToShowAod;
    private final SensorEventListener mAmbientLightListener = new SensorEventListener() {
        @Override
        public void onSensorChanged(SensorEvent event) {
            if (!mAmbientLightRegistered || event == null || event.values == null
                    || event.values.length == 0) {
                return;
            }
            final float lux = event.values[0];
            if (!Float.isFinite(lux) || lux < 0f) {
                return;
            }
            final boolean firstSample = !Float.isFinite(mAmbientLux);
            final long now = SystemClock.uptimeMillis();
            if (!firstSample && (now - mLastLuxApplyMs) < LUX_DEBOUNCE_MS) {
                return;
            }
            mAmbientLux = lux;
            mLastLuxApplyMs = now;
            if (!isAuroraAutoAodEnabled()) {
                return;
            }
            if (mState != DozeMachine.State.DOZE_AOD && mState != DozeMachine.State.DOZE_PULSING
                    && mState != DozeMachine.State.DOZE_REQUEST_PULSE
                    && mState != DozeMachine.State.INITIALIZED) {
                return;
            }
            final float desired = mAuroraActiveStage
                    ? computeAuroraActiveBrightness()
                    : computeAuroraRestingBrightness();
            final float reference = mTargetAnimatedBrightness >= 0f
                    ? mTargetAnimatedBrightness
                    : mCurrentAppliedBrightness;
            if (reference < 0f || Math.abs(desired - reference) >= 0.015f) {
                final long duration = firstSample
                        ? AuroraAodBrightnessMath.rampDurationMs(reference, desired)
                        : LUX_RAMP_MS;
                animateBrightnessTo(desired, duration, null);
            }
        }

        @Override
        public void onAccuracyChanged(Sensor sensor, int accuracy) {
        }
    };

    /**
     * Debug value used for emulating various display brightness buckets:
     *
     * {@code am broadcast -p com.android.systemui -a com.android.systemui.doze.AOD_BRIGHTNESS
     * --ei brightness_bucket 1}
     */
    private int mDebugBrightnessBucket = -1;

    @Inject
    @SuppressLint("AndroidFrameworkRequiresPermission")
    public DozeScreenBrightness(
            Context context,
            @WrappedService DozeMachine.Service service,
            AsyncSensorManager sensorManager,
            @BrightnessSensor Optional<Sensor>[] lightSensorOptional,
            DozeHost host, @Main Handler handler,
            AlwaysOnDisplayPolicy alwaysOnDisplayPolicy,
            WakefulnessLifecycle wakefulnessLifecycle,
            DozeParameters dozeParameters,
            DevicePostureController devicePostureController,
            DozeLog dozeLog,
            SystemSettings systemSettings,
            DisplayManager displayManager,
            WallpaperInteractor wallpaperInteractor,
            @Application CoroutineScope scope
    ) {
        mContext = context;
        mDozeService = service;
        mSensorManager = sensorManager;
        mDisplayManager = displayManager;
        mLightSensorOptional = lightSensorOptional;
        mDevicePostureController = devicePostureController;
        mDevicePosture = mDevicePostureController.getDevicePosture();
        mWakefulnessLifecycle = wakefulnessLifecycle;
        mDozeParameters = dozeParameters;
        mDozeHost = host;
        mHandler = handler;
        mDozeLog = dozeLog;
        mSystemSettings = systemSettings;
        mWallpaperInteractor = wallpaperInteractor;
        mScope = scope;

        mScreenBrightnessMinimumDimAmount = context.getResources().getFloat(
                R.dimen.config_screenBrightnessMinimumDimAmountFloat);

        mDefaultDozeBrightness = mDisplayManager.getDefaultDozeBrightness(mContext.getDisplayId());
        mScreenBrightnessDim = alwaysOnDisplayPolicy.dimBrightness;
        float[] sensorToBrightness =
                mDisplayManager.getDozeBrightnessSensorValueToBrightness(mContext.getDisplayId());
        if (sensorToBrightness == null) {
            int[] screenBrightnessArray = alwaysOnDisplayPolicy.screenBrightnessArray;
            sensorToBrightness = new float[screenBrightnessArray.length];
            for (int i = 0; i < screenBrightnessArray.length; i++) {
                sensorToBrightness[i] = BrightnessSynchronizer.brightnessIntToFloat(
                        screenBrightnessArray[i]);
            }
        }
        mSensorToBrightness = sensorToBrightness;
        mSensorToScrimOpacity = alwaysOnDisplayPolicy.dimmingScrimArray;
        mSensorToWallpaperScrimOpacity = alwaysOnDisplayPolicy.wallpaperDimmingScrimArray;
        mAmbientLightSensor = mSensorManager != null
                ? mSensorManager.getDefaultSensor(Sensor.TYPE_LIGHT) : null;
        float[][] curve = loadAutoBrightnessCurve(context);
        mAutoBrightnessLux = curve != null ? curve[0] : null;
        mAutoBrightnessNits = curve != null ? curve[1] : null;

        mDevicePostureController.addCallback(mDevicePostureCallback);
    }

    @Override
    public void transitionTo(DozeMachine.State oldState, DozeMachine.State newState) {
        mState = newState;
        switch (newState) {
            case INITIALIZED:
                startListeningForWallpaperSupportsAmbientMode();
                AuroraAodBrightnessMath.registerLiftListener(mLiftListener);
                startScreenOffBrightnessTransition();
                break;
            case DOZE_AOD:
            case DOZE_REQUEST_PULSE:
            case DOZE_AOD_DOCKED:
            case DOZE_AOD_MINMODE:
                setLightSensorEnabled(true);
                setAmbientLightSensorEnabled(isAuroraAutoAodEnabled());
                if (oldState == DozeMachine.State.DOZE
                        || oldState == DozeMachine.State.DOZE_AOD_PAUSED) {
                    enterActiveStage(AuroraAodBrightnessMath.MIN_AOD_BRIGHTNESS, LIFT_RAMP_MS);
                }
                break;
            case DOZE_PULSING:
                setAmbientLightSensorEnabled(isAuroraAutoAodEnabled());
                if (!mAuroraActiveStage) {
                    enterActiveStage(mCurrentAppliedBrightness >= 0f
                            ? mCurrentAppliedBrightness
                            : AuroraAodBrightnessMath.MIN_AOD_BRIGHTNESS, LIFT_RAMP_MS);
                }
                break;
            case DOZE:
            case DOZE_SUSPEND_TRIGGERS:
                setLightSensorEnabled(false);
                stopAuroraTransitions();
                resetBrightnessToDefault();
                break;
            case DOZE_AOD_PAUSED:
                setLightSensorEnabled(false);
                stopAuroraTransitions();
                break;
            case FINISH:
                onDestroy();
                break;
        }
        if (newState != DozeMachine.State.FINISH) {
            setScreenOff(newState == DozeMachine.State.DOZE);
            setPaused(newState == DozeMachine.State.DOZE_AOD_PAUSED);
        }
    }

    private void onDestroy() {
        stopAuroraTransitions();
        AuroraAodBrightnessMath.unregisterLiftListener(mLiftListener);
        stopListeningForWallpaperSupportsAmbientMode();
        setLightSensorEnabled(false);
        mDevicePostureController.removeCallback(mDevicePostureCallback);
        if (SceneContainerFlag.isEnabled()) {
            mDozeHost.setAodDimmingScrim(0f);
            mDozeHost.setAodWallpaperDimmingScrim(0f);
        }
    }

    @Override
    public void onSensorChanged(SensorEvent event) {
        TraceUtils.trace(() -> "DozeScreenBrightness.onSensorChanged" + event.values[0], () -> {
            if (mRegistered) {
                mLastSensorValue = (int) event.values[0];
                updateBrightnessAndReady(false /* force */);
            }
            return Unit.INSTANCE;
        });
    }

    public void updateBrightnessAndReady(boolean force) {
        if (isAuroraAutoAodEnabled() || mAuroraActiveStage
                || (mBrightnessAnimator != null && mBrightnessAnimator.isRunning())) {
            mDozeHost.setAodDimmingScrim(0f);
            mDozeHost.setAodWallpaperDimmingScrim(0f);
            return;
        }
        if (force || mRegistered || mDebugBrightnessBucket != -1) {
            int sensorValue = mDebugBrightnessBucket == -1
                    ? mLastSensorValue : mDebugBrightnessBucket;
            boolean brightnessReady;
            float brightness = computeBrightness(sensorValue);
            brightnessReady = brightness >= 0;
            if (brightnessReady) {
                mDozeService.setDozeScreenBrightness(
                        clampToDimBrightnessForScreenOff(clampToUserSetting(brightness)));
            }

            int scrimOpacity = -1;
            int wallpaperScrimOpacity = -1;
            if (!isLightSensorPresent()) {
                // No light sensor, scrims are always transparent.
                scrimOpacity = 0;
                wallpaperScrimOpacity = 0;
            } else if (brightnessReady) {
                // Only unblank scrim once brightness is ready.
                scrimOpacity = computeScrimOpacity(sensorValue);
                wallpaperScrimOpacity = computeWallpaperScrimOpacity(sensorValue);
            }
            if (scrimOpacity >= 0) {
                mDozeHost.setAodDimmingScrim(scrimOpacity / 255f);
            }
            if (wallpaperScrimOpacity >= 0) {
                mDozeHost.setAodWallpaperDimmingScrim(wallpaperScrimOpacity / 255f);
            }
        }
    }

    private boolean lightSensorSupportsCurrentPosture() {
        return mLightSensorOptional != null
                && mDevicePosture < mLightSensorOptional.length;
    }

    private boolean isLightSensorPresent() {
        if (!lightSensorSupportsCurrentPosture()) {
            return mLightSensorOptional != null && mLightSensorOptional[0].isPresent();
        }

        return mLightSensorOptional[mDevicePosture].isPresent();
    }

    private Sensor getLightSensor() {
        if (!lightSensorSupportsCurrentPosture()) {
            return null;
        }

        return mLightSensorOptional[mDevicePosture].get();
    }

    private int computeScrimOpacity(int sensorValue) {
        if (sensorValue < 0 || sensorValue >= mSensorToScrimOpacity.length) {
            return -1;
        }
        int wallpaperScrimOpacity = -1;
        if (!SceneContainerFlag.isEnabled()) {
            if (mWallpaperSupportsAmbientMode && sensorValue
                    < mSensorToWallpaperScrimOpacity.length) {
                wallpaperScrimOpacity = mSensorToWallpaperScrimOpacity[sensorValue];
            }
        }
        return max(wallpaperScrimOpacity, mSensorToScrimOpacity[sensorValue]);
    }

    private int computeWallpaperScrimOpacity(int sensorValue) {
        if (!SceneContainerFlag.isEnabled()
                || !mWallpaperSupportsAmbientMode
                || sensorValue < 0
                || sensorValue >= mSensorToWallpaperScrimOpacity.length) {
            return -1;
        }
        return mSensorToWallpaperScrimOpacity[sensorValue];
    }

    private float computeBrightness(int sensorValue) {
        if (sensorValue < 0 || sensorValue >= mSensorToBrightness.length) {
            return -1;
        }
        return mSensorToBrightness[sensorValue];
    }

    @Override
    public void onAccuracyChanged(Sensor sensor, int accuracy) {
    }

    private void resetBrightnessToDefault() {
        applyBrightness(clampToDimBrightnessForScreenOff(
                clampToUserSettingOrAutoBrightness(mDefaultDozeBrightness)));
        mDozeHost.setAodDimmingScrim(0f);
        mDozeHost.setAodWallpaperDimmingScrim(0f);
    }

    private boolean isAuroraAutoAodEnabled() {
        return Settings.Secure.getIntForUser(mContext.getContentResolver(),
                AuroraAodBrightnessMath.KEY_AUTO_BRIGHTNESS, 1, UserHandle.USER_CURRENT) == 1;
    }

    private int getAuroraDimPercent() {
        return AuroraAodBrightnessMath.clampDimPercent(Settings.Secure.getIntForUser(
                mContext.getContentResolver(), AuroraAodBrightnessMath.KEY_DIM_PERCENT,
                AuroraAodBrightnessMath.DEFAULT_DIM_PERCENT, UserHandle.USER_CURRENT));
    }

    private long getAuroraActiveTimeoutMs() {
        return AuroraAodBrightnessMath.clampTimeoutSec(Settings.Secure.getIntForUser(
                mContext.getContentResolver(), AuroraAodBrightnessMath.KEY_ACTIVE_TIMEOUT_SEC,
                AuroraAodBrightnessMath.DEFAULT_TIMEOUT_SEC, UserHandle.USER_CURRENT)) * 1000L;
    }

    private boolean isAlwaysOnEnabled() {
        return Settings.Secure.getIntForUser(mContext.getContentResolver(),
                Settings.Secure.DOZE_ALWAYS_ON, 0, UserHandle.USER_CURRENT) == 1;
    }

    private void applyBrightness(float brightness) {
        final float safe = AuroraAodBrightnessMath.sanitizeBrightness(
                brightness, mDefaultDozeBrightness);
        mCurrentAppliedBrightness = safe;
        mDozeService.setDozeScreenBrightness(safe);
    }

    private static float[][] loadAutoBrightnessCurve(Context context) {
        if (context == null) {
            return null;
        }
        TypedArray nitsArray = null;
        try {
            final Resources res = context.getResources();
            final int[] levels = res.getIntArray(R.array.config_autoBrightnessLevels);
            nitsArray = res.obtainTypedArray(R.array.config_autoBrightnessDisplayValuesNits);
            if (levels == null || nitsArray == null
                    || nitsArray.length() != levels.length + 1
                    || nitsArray.length() < 2) {
                return null;
            }
            final float[] lux = new float[nitsArray.length()];
            final float[] nits = new float[nitsArray.length()];
            lux[0] = 0f;
            for (int i = 0; i < levels.length; i++) {
                lux[i + 1] = levels[i];
            }
            for (int i = 0; i < nitsArray.length(); i++) {
                nits[i] = nitsArray.getFloat(i, Float.NaN);
            }
            return new float[][] {lux, nits};
        } catch (RuntimeException ignored) {
            return null;
        } finally {
            if (nitsArray != null) {
                nitsArray.recycle();
            }
        }
    }

    private float computeAuroraActiveBrightness() {
        if (!isAuroraAutoAodEnabled()) {
            return AuroraAodBrightnessMath.sanitizeBrightness(
                    clampToUserSettingOrAutoBrightness(mDefaultDozeBrightness), 0.2f);
        }
        final float fallbackDesktop = AuroraAodBrightnessMath.sanitizeBrightness(
                getScreenBrightness(), 0.35f);
        final float normal = AuroraAodBrightnessMath.computeNormalDesktopBrightness(
                mAmbientLux, mAutoBrightnessLux, mAutoBrightnessNits, fallbackDesktop);
        return AuroraAodBrightnessMath.computeActiveAodBrightness(normal, getAuroraDimPercent());
    }

    private float computeAuroraRestingBrightness() {
        return AuroraAodBrightnessMath.computeRestingAodBrightness(
                computeAuroraActiveBrightness(), mDefaultDozeBrightness);
    }

    private void startScreenOffBrightnessTransition() {
        final float start = AuroraAodBrightnessMath.sanitizeBrightness(
                getScreenBrightness(), mDefaultDozeBrightness);
        final float target = computeAuroraActiveBrightness();
        // Dim at a constant rate so the whole desktop -> AOD drop reads as one ramp that spans the
        // doze entrance animation, instead of a fixed short fade that looks like an instant step.
        final long durationMs = AuroraAodBrightnessMath.rampDurationMs(start, target);
        applyBrightness(start);
        mDozeHost.setAodDimmingScrim(0f);
        mDozeHost.setAodWallpaperDimmingScrim(0f);
        mAmbientLux = Float.NaN;
        mLastLuxApplyMs = 0L;
        setAmbientLightSensorEnabled(isAuroraAutoAodEnabled());
        enterActiveStage(start, durationMs);
    }

    private void enterActiveStage(float fromBrightness, long durationMs) {
        mAuroraActiveStage = true;
        final float start = AuroraAodBrightnessMath.sanitizeBrightness(
                fromBrightness, mDefaultDozeBrightness);
        mCurrentAppliedBrightness = start;
        final float target = computeAuroraActiveBrightness();
        animateBrightnessTo(target, durationMs, null);
        scheduleActiveTimeout();
    }

    private void scheduleActiveTimeout() {
        mHandler.removeCallbacks(mActiveTimeoutRunnable);
        mHandler.postDelayed(mActiveTimeoutRunnable, getAuroraActiveTimeoutMs());
    }

    private DozeMachine mMachine;

    @Override
    public void setDozeMachine(DozeMachine dozeMachine) {
        mMachine = dozeMachine;
    }

    private void onActiveStageTimeout() {
        mAuroraActiveStage = false;
        if (mState == DozeMachine.State.DOZE || mState == DozeMachine.State.DOZE_AOD_PAUSED
                || mState == DozeMachine.State.DOZE_SUSPEND_TRIGGERS
                || mState == DozeMachine.State.FINISH) {
            return;
        }
        if (isAlwaysOnEnabled()) {
            animateBrightnessTo(computeAuroraRestingBrightness(), RESTING_DIM_MS, null);
        } else {
            animateBrightnessTo(AuroraAodBrightnessMath.MIN_AOD_BRIGHTNESS, PULSE_OFF_FADE_MS,
                    () -> {
                        if (mState == DozeMachine.State.DOZE_AOD && mMachine != null) {
                            mMachine.requestState(DozeMachine.State.DOZE);
                        } else if (mState == DozeMachine.State.DOZE_PULSING
                                || mState == DozeMachine.State.DOZE_REQUEST_PULSE) {
                            mDozeHost.stopPulsing();
                        }
                    });
        }
    }

    private void onLiftToShowAod() {
        if (mState != DozeMachine.State.DOZE_AOD && mState != DozeMachine.State.DOZE_PULSING
                && mState != DozeMachine.State.DOZE_REQUEST_PULSE) {
            return;
        }
        setAmbientLightSensorEnabled(isAuroraAutoAodEnabled());
        final float from = mCurrentAppliedBrightness >= 0f
                ? mCurrentAppliedBrightness
                : AuroraAodBrightnessMath.MIN_AOD_BRIGHTNESS;
        enterActiveStage(from, LIFT_RAMP_MS);
    }

    private void animateBrightnessTo(float target, long durationMs, Runnable onEnd) {
        if (mBrightnessAnimator != null) {
            mBrightnessAnimator.cancel();
            mBrightnessAnimator = null;
        }
        final float start = mCurrentAppliedBrightness >= 0f
                ? mCurrentAppliedBrightness
                : AuroraAodBrightnessMath.sanitizeBrightness(
                        getScreenBrightness(), mDefaultDozeBrightness);
        final float end = AuroraAodBrightnessMath.sanitizeBrightness(
                target, mDefaultDozeBrightness);
        mTargetAnimatedBrightness = end;
        if (durationMs <= 0L || Math.abs(end - start) < 0.002f) {
            applyBrightness(end);
            if (onEnd != null) {
                onEnd.run();
            }
            return;
        }
        final ValueAnimator animator = ValueAnimator.ofFloat(0f, 1f);
        animator.setDuration(durationMs);
        animator.setInterpolator(BRIGHTNESS_EASE);
        animator.addUpdateListener(anim -> {
            final float frac = anim.getAnimatedFraction();
            final float next = AuroraAodBrightnessMath.lerpBrightness(start, end, frac);
            if (frac >= 1f || Math.abs(next - mCurrentAppliedBrightness) >= 0.005f) {
                applyBrightness(next);
            }
        });
        animator.addListener(new AnimatorListenerAdapter() {
            private boolean mCancelled = false;

            @Override
            public void onAnimationCancel(Animator animation) {
                mCancelled = true;
            }

            @Override
            public void onAnimationEnd(Animator animation) {
                if (mBrightnessAnimator == animator) {
                    mBrightnessAnimator = null;
                }
                if (!mCancelled) {
                    applyBrightness(end);
                    if (onEnd != null) {
                        onEnd.run();
                    }
                }
            }
        });
        mBrightnessAnimator = animator;
        animator.start();
    }

    private void stopAuroraTransitions() {
        mAuroraActiveStage = false;
        mHandler.removeCallbacks(mActiveTimeoutRunnable);
        if (mBrightnessAnimator != null) {
            mBrightnessAnimator.cancel();
            mBrightnessAnimator = null;
        }
        setAmbientLightSensorEnabled(false);
    }

    private void setAmbientLightSensorEnabled(boolean enabled) {
        if (mSensorManager == null) {
            return;
        }
        final Sensor lightSensor = mAmbientLightSensor != null
                ? mAmbientLightSensor
                : (isLightSensorPresent() ? getLightSensor() : null);
        if (enabled && !mAmbientLightRegistered && lightSensor != null) {
            mAmbientLightRegistered = mSensorManager.registerListener(
                    mAmbientLightListener, lightSensor,
                    SensorManager.SENSOR_DELAY_NORMAL, mHandler);
        } else if (!enabled && mAmbientLightRegistered) {
            mSensorManager.unregisterListener(mAmbientLightListener);
            mAmbientLightRegistered = false;
        }
    }

    private float clampToUserSetting(float brightness) {
        int screenBrightnessModeSetting = mSystemSettings.getIntForUser(
                Settings.System.SCREEN_BRIGHTNESS_MODE,
                Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL, UserHandle.USER_CURRENT);
        if (screenBrightnessModeSetting == Settings.System.SCREEN_BRIGHTNESS_MODE_AUTOMATIC) {
            return brightness;
        }

        return Math.min(brightness, getScreenBrightness());
    }

    private float clampToUserSettingOrAutoBrightness(float brightness) {
        return Math.min(brightness, getScreenBrightness());
    }

    /**
     * Gets the current screen brightness that may have been set by manually by the user
     * or by autobrightness.
     */
    @SuppressLint("AndroidFrameworkRequiresPermission")
    private float getScreenBrightness() {
        return mDisplayManager.getBrightness(Display.DEFAULT_DISPLAY);
    }

    /**
     * Clamp the brightness to the dim brightness value used by PowerManagerService just before the
     * device times out and goes to sleep, if we are sleeping from a timeout. This ensures that we
     * don't raise the brightness back to the user setting before or during the screen off
     * animation.
     */
    private float clampToDimBrightnessForScreenOff(float brightness) {
        final boolean screenTurningOff =
                (mDozeParameters.shouldClampToDimBrightness()
                        || mWakefulnessLifecycle.getWakefulness() == WAKEFULNESS_GOING_TO_SLEEP)
                && mState == DozeMachine.State.INITIALIZED;
        if (screenTurningOff
                && mWakefulnessLifecycle.getLastSleepReason() == GO_TO_SLEEP_REASON_TIMEOUT) {
            return Math.max(
                    PowerManager.BRIGHTNESS_MIN,
                    // Use the lower of either the dim brightness, or the current brightness reduced
                    // by the minimum dim amount. This is the same logic used in
                    // DisplayPowerController#updatePowerState to apply a minimum dim amount.
                    Math.min(brightness - mScreenBrightnessMinimumDimAmount, mScreenBrightnessDim));
        } else {
            return brightness;
        }
    }

    private void setLightSensorEnabled(boolean enabled) {
        if (enabled && !mRegistered && isLightSensorPresent()) {
            // Wait until we get an event from the sensor until indicating ready.
            mRegistered = mSensorManager.registerListener(this, getLightSensor(),
                    SensorManager.SENSOR_DELAY_NORMAL, mHandler);
            mLastSensorValue = -1;
        } else if (!enabled && mRegistered) {
            mSensorManager.unregisterListener(this);
            mRegistered = false;
            mLastSensorValue = -1;
            // Sensor is not enabled, hence we use the default brightness and are always ready.
        }
    }

    private void setPaused(boolean paused) {
        if (mPaused != paused) {
            mPaused = paused;
            updateBrightnessAndReady(false /* force */);
        }
    }

    private void setScreenOff(boolean screenOff) {
        if (mScreenOff != screenOff) {
            mScreenOff = screenOff;
            updateBrightnessAndReady(true /* force */);
        }
    }

    @Override
    public void onReceive(Context context, Intent intent) {
        mDebugBrightnessBucket = intent.getIntExtra(BRIGHTNESS_BUCKET, -1);
        updateBrightnessAndReady(false /* force */);
    }

    private void startListeningForWallpaperSupportsAmbientMode() {
        if (mWallpaperSupportsAmbientModeJob != null) return;
        mWallpaperSupportsAmbientModeJob = JavaAdapterKt.collectFlow(
                mScope,
                mScope.getCoroutineContext(),
                mWallpaperInteractor.getWallpaperSupportsAmbientMode(),
                supportsAmbientMode -> mWallpaperSupportsAmbientMode = supportsAmbientMode
        );
    }

    private void stopListeningForWallpaperSupportsAmbientMode() {
        if (mWallpaperSupportsAmbientModeJob == null) return;
        mWallpaperSupportsAmbientModeJob.cancel(new CancellationException("Stop monitoring"));
        mWallpaperSupportsAmbientModeJob = null;
    }

    /** Dump current state */
    public void dump(PrintWriter pw) {
        pw.println("DozeScreenBrightness:");
        IndentingPrintWriter idpw = new IndentingPrintWriter(pw);
        idpw.increaseIndent();
        idpw.println("registered=" + mRegistered);
        idpw.println("posture=" + DevicePostureController.devicePostureToString(mDevicePosture));
        idpw.println("sensorToBrightness=" + Arrays.toString(mSensorToBrightness));
        idpw.println("sensorToScrimOpacity=" + Arrays.toString(mSensorToScrimOpacity));
        idpw.println("sensorToWallpaperScrimOpacity="
                + Arrays.toString(mSensorToWallpaperScrimOpacity));
        idpw.println("screenBrightnessDim=" + mScreenBrightnessDim);
        idpw.println("mDefaultDozeBrightness=" + mDefaultDozeBrightness);
        idpw.println("mLastSensorValue=" + mLastSensorValue);
    }

    private final DevicePostureController.Callback mDevicePostureCallback =
            new DevicePostureController.Callback() {
        @Override
        public void onPostureChanged(int posture) {
            if (mDevicePosture == posture
                    || mLightSensorOptional.length < 2
                    || posture >= mLightSensorOptional.length) {
                return;
            }
            Sensor oldSensor = mLightSensorOptional[mDevicePosture].orElse(null);
            Sensor newSensor = mLightSensorOptional[posture].orElse(null);
            if (Objects.equals(oldSensor, newSensor)) {
                mDevicePosture = posture;
                // uses the same sensor for the new posture
                return;
            }

            // cancel the previous sensor:
            if (mRegistered) {
                setLightSensorEnabled(false);
                mDevicePosture = posture;
                setLightSensorEnabled(true);
            } else {
                mDevicePosture = posture;
            }
            mDozeLog.tracePostureChanged(mDevicePosture, "DozeScreenBrightness swap "
                    + "{" + oldSensor + "} => {" + newSensor + "}, mRegistered=" + mRegistered);
        }
    };
}
