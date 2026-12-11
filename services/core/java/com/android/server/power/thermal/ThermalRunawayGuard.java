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

package com.android.server.power.thermal;

import android.annotation.NonNull;
import android.annotation.Nullable;
import android.app.ActivityThread;
import android.app.AlarmManager;
import android.app.KeyguardManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.res.Resources;
import android.database.ContentObserver;
import android.net.Uri;
import android.os.BatteryManager;
import android.os.Handler;
import android.os.PowerManager;
import android.os.PowerManagerInternal;
import android.os.ShellCommand;
import android.os.SystemClock;
import android.os.Temperature;
import android.os.UserHandle;
import android.provider.Settings;
import android.util.Slog;

import com.android.internal.R;
import com.android.internal.annotations.GuardedBy;
import com.android.server.LocalServices;
import com.android.server.UiThread;
import com.android.server.power.ShutdownThread;

import java.io.PrintWriter;
import java.util.ArrayDeque;
import java.util.List;
import java.util.Locale;

/**
 * Proactive thermal runaway protection engine.
 *
 * <p>Monitors fused multi-sensor temperature and heating slopes (with distinct logic for
 * charging vs. non-charging states), suppresses alerts while the user is actively interacting
 * with the device, and escalates unattended overheating through:
 * IDLE -> NOTIFIED (60s) -> COUNTDOWN (60s, non-auto-canceling) -> SHUTTING_DOWN.
 */
final class ThermalRunawayGuard {
    private static final String TAG = "ThermalRunawayGuard";

    static final String ACTION_THERMAL_GUARD_STATE =
            "com.android.systemui.action.AURORA_THERMAL_GUARD_STATE";
    static final String ACTION_THERMAL_GUARD_USER_ACTION =
            "com.android.server.action.AURORA_THERMAL_GUARD_USER_ACTION";
    private static final String ACTION_INTERNAL_STAGE_ALARM =
            "com.android.server.power.thermal.ACTION_THERMAL_GUARD_STAGE_ALARM";
    private static final String ACTION_INTERNAL_SAMPLE_ALARM =
            "com.android.server.power.thermal.ACTION_THERMAL_GUARD_SAMPLE_ALARM";

    static final String EXTRA_STAGE = "stage";
    static final String STAGE_NOTIFY = "notify";
    static final String STAGE_COUNTDOWN = "countdown";
    static final String STAGE_DISMISS = "dismiss";

    static final String EXTRA_COMP_TEMP_DECI_C = "comp_temp_deci_c";
    static final String EXTRA_BAT_TEMP_DECI_C = "bat_temp_deci_c";
    static final String EXTRA_CHARGING = "charging";
    static final String EXTRA_DEADLINE_ELAPSED_MS = "deadline_elapsed_ms";
    static final String EXTRA_SNOOZE_MINUTES = "snooze_minutes";
    static final String EXTRA_DRY_RUN = "dry_run";
    static final String EXTRA_REASON = "reason";

    static final String EXTRA_USER_ACTION = "user_action";
    static final String USER_ACTION_IGNORE = "ignore";
    static final String USER_ACTION_SHUTDOWN_NOW = "shutdown_now";

    private static final String SYSTEMUI_PACKAGE = "com.android.systemui";
    private static final String SHUTDOWN_REASON = "thermal_runaway_guard";

    private static final float MIN_VALID_TEMP_C = -20.0f;
    private static final float MAX_VALID_TEMP_C = 120.0f;
    private static final float SOC_EMA_ALPHA = 0.25f;
    private static final long MIN_BATTERY_TRIGGER_INTERVAL_MS = 5_000L;
    private static final long MIN_NOTIFY_INTERACTION_GAP_MS = 5_000L;
    private static final int DEFAULT_SNOOZE_MINUTES = 30;
    private static final int MIN_SNOOZE_MINUTES = 5;
    private static final int MAX_SNOOZE_MINUTES = 240;

    enum State {
        IDLE,
        NOTIFIED,
        COUNTDOWN,
        SNOOZED,
        SHUTTING_DOWN
    }

    private static final class Sample {
        final long elapsedMs;
        final float compTempC;
        final float batTempC;
        final float skinTempC;
        final float usbTempC;
        final boolean charging;

        Sample(long elapsedMs, float compTempC, float batTempC,
                float skinTempC, float usbTempC, boolean charging) {
            this.elapsedMs = elapsedMs;
            this.compTempC = compTempC;
            this.batTempC = batTempC;
            this.skinTempC = skinTempC;
            this.usbTempC = usbTempC;
            this.charging = charging;
        }
    }

    private final Context mContext;
    private final ThermalManagerService mThermalService;
    private final Handler mHandler;
    private final Object mLock = new Object();

    private final PowerManager mPowerManager;
    private final AlarmManager mAlarmManager;
    private final KeyguardManager mKeyguardManager;
    @Nullable
    private final PowerManagerInternal mPowerManagerInternal;
    private final PowerManager.WakeLock mStageWakeLock;

    private final PendingIntent mStageAlarmIntent;
    private final PendingIntent mSampleAlarmIntent;

    // Overlay-configurable thresholds.
    private final long mSampleIntervalMs;
    private final long mNotifyEscalationMs;
    private final long mCountdownMs;
    private final long mActiveUserWindowMs;
    private final float mMinFloorC;
    private final float mRise60sC;
    private final float mRise180sC;
    private final float mBatHighFloorC;
    private final float mBatHighRise180sC;
    private final long mChargeGraceMs;
    private final float mChargeGraceCeilingC;
    private final float mChargeFloorC;
    private final float mChargeRise180sC;
    private final float mChargeAbsHighC;
    private final float mChargeAbsRise120sC;
    private final float mUsbHighC;
    private final float mUsbRise120sC;

    @GuardedBy("mLock")
    private State mState = State.IDLE;
    @GuardedBy("mLock")
    private boolean mEnabled = true;
    @GuardedBy("mLock")
    private boolean mChargingProtectionEnabled = true;
    @GuardedBy("mLock")
    private int mSnoozeMinutes = DEFAULT_SNOOZE_MINUTES;
    @GuardedBy("mLock")
    private long mSnoozeUntilElapsedMs = 0L;
    @GuardedBy("mLock")
    private boolean mDryRun = false;

    @GuardedBy("mLock")
    private boolean mReceiversRegistered = false;
    @GuardedBy("mLock")
    private float mCachedBatTempC = Float.NaN;
    @GuardedBy("mLock")
    private boolean mCharging = false;
    @GuardedBy("mLock")
    private long mChargingSinceElapsedMs = -1L;
    @GuardedBy("mLock")
    private float mSocEmaC = Float.NaN;
    @GuardedBy("mLock")
    private long mLastSampleElapsedMs = 0L;
    @GuardedBy("mLock")
    private long mLastRealInteractionElapsedMs = -1L;
    @GuardedBy("mLock")
    private long mLastNotifyInteractionElapsedMs = -1L;
    @GuardedBy("mLock")
    private int mNotifyInteractionCount = 0;
    @GuardedBy("mLock")
    private long mStageDeadlineElapsedMs = 0L;
    @GuardedBy("mLock")
    private int mConsecutiveHits = 0;
    @GuardedBy("mLock")
    private String mLastTriggerReason = "";
    @GuardedBy("mLock")
    private final ArrayDeque<Sample> mSamples = new ArrayDeque<>();

    private final Runnable mSampleRunnable = this::onSampleTimer;

    private final PowerManagerInternal.UserActivityListener mUserActivityListener =
            (when, event, flags) -> {
                if (event != PowerManager.USER_ACTIVITY_EVENT_TOUCH
                        && event != PowerManager.USER_ACTIVITY_EVENT_BUTTON
                        && event != PowerManager.USER_ACTIVITY_EVENT_ACCESSIBILITY) {
                    return;
                }
                final long now = SystemClock.elapsedRealtime();
                synchronized (mLock) {
                    mLastRealInteractionElapsedMs = now;
                    if (mState == State.NOTIFIED && !isDeviceLocked()) {
                        if (mLastNotifyInteractionElapsedMs < 0
                                || (now - mLastNotifyInteractionElapsedMs)
                                >= MIN_NOTIFY_INTERACTION_GAP_MS) {
                            mLastNotifyInteractionElapsedMs = now;
                            mNotifyInteractionCount++;
                            if (mNotifyInteractionCount >= 2) {
                                Slog.i(TAG, "Sustained unlocked user interaction during notify;"
                                        + " cancelling escalation");
                                cancelStageAlarmLocked();
                                mState = State.IDLE;
                                mConsecutiveHits = 0;
                                mStageDeadlineElapsedMs = 0L;
                                sendUiStageBroadcastLocked(STAGE_DISMISS, mSamples.peekLast(),
                                        "user_active");
                            }
                        }
                    }
                }
            };

    private final BroadcastReceiver mBatteryReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (!Intent.ACTION_BATTERY_CHANGED.equals(intent.getAction())) {
                return;
            }
            final int tempDeci = intent.getIntExtra(BatteryManager.EXTRA_TEMPERATURE,
                    Integer.MIN_VALUE);
            final int plugged = intent.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0);
            final boolean isCharging = plugged != 0;
            final float batC = tempDeci != Integer.MIN_VALUE ? (tempDeci / 10.0f) : Float.NaN;
            final long now = SystemClock.elapsedRealtime();

            boolean shouldSampleNow = false;
            synchronized (mLock) {
                if (!mEnabled) {
                    return;
                }
                final boolean wasCharging = mCharging;
                mCharging = isCharging;
                if (isCharging && !wasCharging) {
                    mChargingSinceElapsedMs = now;
                    mConsecutiveHits = 0;
                } else if (!isCharging && wasCharging) {
                    mChargingSinceElapsedMs = -1L;
                    mConsecutiveHits = 0;
                }
                if (isValidTemp(batC)) {
                    final boolean tempDelta = Float.isNaN(mCachedBatTempC)
                            || Math.abs(batC - mCachedBatTempC) >= 0.2f;
                    mCachedBatTempC = batC;
                    if (tempDelta && (now - mLastSampleElapsedMs) >= MIN_BATTERY_TRIGGER_INTERVAL_MS) {
                        shouldSampleNow = true;
                    }
                }
            }
            if (shouldSampleNow) {
                mHandler.post(() -> collectAndEvaluate(null));
            }
        }
    };

    private final BroadcastReceiver mControlReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            final String action = intent.getAction();
            if (ACTION_INTERNAL_STAGE_ALARM.equals(action)) {
                onStageAlarmFired();
            } else if (ACTION_INTERNAL_SAMPLE_ALARM.equals(action)) {
                onSampleTimer();
            } else if (ACTION_THERMAL_GUARD_USER_ACTION.equals(action)) {
                final String userAction = intent.getStringExtra(EXTRA_USER_ACTION);
                handleUserAction(userAction);
            }
        }
    };

    ThermalRunawayGuard(@NonNull Context context, @NonNull ThermalManagerService thermalService,
            @NonNull Handler handler) {
        mContext = context;
        mThermalService = thermalService;
        mHandler = handler;
        mPowerManager = context.getSystemService(PowerManager.class);
        mAlarmManager = context.getSystemService(AlarmManager.class);
        mKeyguardManager = context.getSystemService(KeyguardManager.class);
        mPowerManagerInternal = LocalServices.getService(PowerManagerInternal.class);
        mStageWakeLock = mPowerManager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, TAG);
        mStageWakeLock.setReferenceCounted(false);

        final Resources res = context.getResources();
        mSampleIntervalMs = Math.max(5,
                res.getInteger(R.integer.config_auroraThermalGuardSampleIntervalSec)) * 1000L;
        mNotifyEscalationMs = Math.max(10,
                res.getInteger(R.integer.config_auroraThermalGuardNotifyEscalationSec)) * 1000L;
        mCountdownMs = Math.max(10,
                res.getInteger(R.integer.config_auroraThermalGuardCountdownSec)) * 1000L;
        mActiveUserWindowMs = Math.max(5,
                res.getInteger(R.integer.config_auroraThermalGuardActiveUserWindowSec)) * 1000L;
        mMinFloorC = res.getInteger(R.integer.config_auroraThermalGuardMinFloorDeciC) / 10.0f;
        mRise60sC = res.getInteger(R.integer.config_auroraThermalGuardRise60sDeciC) / 10.0f;
        mRise180sC = res.getInteger(R.integer.config_auroraThermalGuardRise180sDeciC) / 10.0f;
        mBatHighFloorC =
                res.getInteger(R.integer.config_auroraThermalGuardBatHighFloorDeciC) / 10.0f;
        mBatHighRise180sC =
                res.getInteger(R.integer.config_auroraThermalGuardBatHighRise180sDeciC) / 10.0f;
        mChargeGraceMs = Math.max(0,
                res.getInteger(R.integer.config_auroraThermalGuardChargeGraceSec)) * 1000L;
        mChargeGraceCeilingC =
                res.getInteger(R.integer.config_auroraThermalGuardChargeGraceCeilingDeciC) / 10.0f;
        mChargeFloorC =
                res.getInteger(R.integer.config_auroraThermalGuardChargeFloorDeciC) / 10.0f;
        mChargeRise180sC =
                res.getInteger(R.integer.config_auroraThermalGuardChargeRise180sDeciC) / 10.0f;
        mChargeAbsHighC =
                res.getInteger(R.integer.config_auroraThermalGuardChargeAbsHighDeciC) / 10.0f;
        mChargeAbsRise120sC =
                res.getInteger(R.integer.config_auroraThermalGuardChargeAbsRise120sDeciC) / 10.0f;
        mUsbHighC = res.getInteger(R.integer.config_auroraThermalGuardUsbHighDeciC) / 10.0f;
        mUsbRise120sC =
                res.getInteger(R.integer.config_auroraThermalGuardUsbRise120sDeciC) / 10.0f;

        mStageAlarmIntent = PendingIntent.getBroadcast(
                mContext, 1,
                new Intent(ACTION_INTERNAL_STAGE_ALARM).setPackage("android"),
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        mSampleAlarmIntent = PendingIntent.getBroadcast(
                mContext, 2,
                new Intent(ACTION_INTERNAL_SAMPLE_ALARM).setPackage("android"),
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
    }

    void start() {
        final ContentResolver cr = mContext.getContentResolver();
        final ContentObserver observer = new ContentObserver(mHandler) {
            @Override
            public void onChange(boolean selfChange, @Nullable Uri uri) {
                reloadSettingsAndApply(uri);
            }
        };
        cr.registerContentObserver(
                Settings.Secure.getUriFor(Settings.Secure.AURORA_THERMAL_GUARD_ENABLED),
                false, observer, UserHandle.USER_ALL);
        cr.registerContentObserver(
                Settings.Secure.getUriFor(Settings.Secure.AURORA_THERMAL_GUARD_SNOOZE_MINUTES),
                false, observer, UserHandle.USER_ALL);
        cr.registerContentObserver(
                Settings.Secure.getUriFor(Settings.Secure.AURORA_THERMAL_GUARD_CHARGING_ENABLED),
                false, observer, UserHandle.USER_ALL);
        cr.registerContentObserver(
                Settings.Secure.getUriFor(Settings.Secure.AURORA_THERMAL_GUARD_SNOOZE_UNTIL),
                false, observer, UserHandle.USER_ALL);

        final IntentFilter ctrlFilter = new IntentFilter();
        ctrlFilter.addAction(ACTION_INTERNAL_STAGE_ALARM);
        ctrlFilter.addAction(ACTION_INTERNAL_SAMPLE_ALARM);
        ctrlFilter.addAction(ACTION_THERMAL_GUARD_USER_ACTION);
        mContext.registerReceiverForAllUsers(
                mControlReceiver,
                ctrlFilter,
                android.Manifest.permission.DEVICE_POWER,
                mHandler,
                Context.RECEIVER_EXPORTED);

        reloadSettingsAndApply(null);
    }

    private void reloadSettingsAndApply(@Nullable Uri changedUri) {
        final ContentResolver cr = mContext.getContentResolver();
        final boolean enabled = Settings.Secure.getIntForUser(
                cr, Settings.Secure.AURORA_THERMAL_GUARD_ENABLED, 1, UserHandle.USER_CURRENT) != 0;
        final boolean chargingEnabled = Settings.Secure.getIntForUser(
                cr, Settings.Secure.AURORA_THERMAL_GUARD_CHARGING_ENABLED,
                1, UserHandle.USER_CURRENT) != 0;
        int snoozeMins = Settings.Secure.getIntForUser(
                cr, Settings.Secure.AURORA_THERMAL_GUARD_SNOOZE_MINUTES,
                DEFAULT_SNOOZE_MINUTES, UserHandle.USER_CURRENT);
        snoozeMins = Math.max(MIN_SNOOZE_MINUTES, Math.min(MAX_SNOOZE_MINUTES, snoozeMins));
        final long snoozeUntilWall = Settings.Secure.getLongForUser(
                cr, Settings.Secure.AURORA_THERMAL_GUARD_SNOOZE_UNTIL, 0L, UserHandle.USER_CURRENT);

        final Uri snoozeUntilUri = Settings.Secure.getUriFor(
                Settings.Secure.AURORA_THERMAL_GUARD_SNOOZE_UNTIL);

        synchronized (mLock) {
            final boolean wasEnabled = mEnabled;
            mEnabled = enabled;
            mChargingProtectionEnabled = chargingEnabled;
            mSnoozeMinutes = snoozeMins;

            if (snoozeUntilUri.equals(changedUri) && snoozeUntilWall == 0L
                    && mState == State.SNOOZED) {
                Slog.i(TAG, "Snooze cleared from Settings; resuming monitoring");
                mSnoozeUntilElapsedMs = 0L;
                mState = State.IDLE;
                mSamples.clear();
                mConsecutiveHits = 0;
            }

            if (enabled && !wasEnabled) {
                startMonitoringLocked();
            } else if (!enabled && wasEnabled) {
                stopMonitoringLocked();
            } else if (enabled && !mReceiversRegistered) {
                startMonitoringLocked();
            }
        }
    }

    @GuardedBy("mLock")
    private void startMonitoringLocked() {
        if (!mReceiversRegistered) {
            final IntentFilter batFilter = new IntentFilter(Intent.ACTION_BATTERY_CHANGED);
            final Intent sticky = mContext.registerReceiverForAllUsers(
                    mBatteryReceiver, batFilter, null, mHandler, Context.RECEIVER_NOT_EXPORTED);
            if (sticky != null) {
                final int tempDeci = sticky.getIntExtra(
                        BatteryManager.EXTRA_TEMPERATURE, Integer.MIN_VALUE);
                if (tempDeci != Integer.MIN_VALUE && isValidTemp(tempDeci / 10.0f)) {
                    mCachedBatTempC = tempDeci / 10.0f;
                }
                mCharging = sticky.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0;
                if (mCharging) {
                    mChargingSinceElapsedMs = SystemClock.elapsedRealtime();
                }
            }
            if (mPowerManagerInternal != null) {
                mPowerManagerInternal.registerUserActivityListener(mUserActivityListener);
            }
            mReceiversRegistered = true;
        }
        mState = State.IDLE;
        mConsecutiveHits = 0;
        scheduleNextSampleLocked(SystemClock.elapsedRealtime(), Float.NaN);
        Slog.i(TAG, "ThermalRunawayGuard started");
    }

    @GuardedBy("mLock")
    private void stopMonitoringLocked() {
        mHandler.removeCallbacks(mSampleRunnable);
        mAlarmManager.cancel(mSampleAlarmIntent);
        cancelStageAlarmLocked();
        if (mReceiversRegistered) {
            try {
                mContext.unregisterReceiver(mBatteryReceiver);
            } catch (IllegalArgumentException ignored) {
            }
            if (mPowerManagerInternal != null) {
                mPowerManagerInternal.unregisterUserActivityListener(mUserActivityListener);
            }
            mReceiversRegistered = false;
        }
        mSamples.clear();
        mConsecutiveHits = 0;
        mStageDeadlineElapsedMs = 0L;
        mSnoozeUntilElapsedMs = 0L;
        mState = State.IDLE;
        sendUiStageBroadcastLocked(STAGE_DISMISS, null, "disabled");
        releaseWakeLock();
        Slog.i(TAG, "ThermalRunawayGuard stopped");
    }

    private void onSampleTimer() {
        collectAndEvaluate(null);
    }

    private void collectAndEvaluate(@Nullable Sample syntheticSample) {
        final long now = SystemClock.elapsedRealtime();
        synchronized (mLock) {
            if (!mEnabled || mState == State.SHUTTING_DOWN) {
                return;
            }
            if (mState == State.SNOOZED) {
                if (now >= mSnoozeUntilElapsedMs) {
                    Slog.i(TAG, "Snooze cooldown expired; returning to IDLE");
                    mState = State.IDLE;
                    mSnoozeUntilElapsedMs = 0L;
                    mSamples.clear();
                    mConsecutiveHits = 0;
                    clearSnoozeUntilSetting();
                } else {
                    scheduleNextSampleLocked(now, Float.NaN);
                    return;
                }
            }

            final Sample sample = syntheticSample != null ? syntheticSample : buildSampleLocked(now);
            if (sample == null) {
                scheduleNextSampleLocked(now, Float.NaN);
                return;
            }
            mLastSampleElapsedMs = now;
            mSamples.addLast(sample);
            while (mSamples.size() > 2 && (now - mSamples.peekFirst().elapsedMs) > 210_000L) {
                mSamples.removeFirst();
            }

            if (mState == State.IDLE) {
                final String triggerReason = evaluateTriggerLocked(sample);
                if (triggerReason != null) {
                    mConsecutiveHits++;
                    if (mConsecutiveHits >= 2) {
                        if (isUserActivelyInteractingLocked(now)) {
                            Slog.d(TAG, "Suppressed alert (" + triggerReason
                                    + ") due to active user interaction");
                        } else {
                            enterNotifiedLocked(now, sample, triggerReason);
                        }
                    }
                } else {
                    mConsecutiveHits = 0;
                }
            }

            scheduleNextSampleLocked(now, sample.compTempC);
        }
    }

    @GuardedBy("mLock")
    @Nullable
    private Sample buildSampleLocked(long now) {
        float skinMax = Float.NaN;
        float halBatMax = Float.NaN;
        float socMax = Float.NaN;
        float usbMax = Float.NaN;

        final List<Temperature> temps = mThermalService.getCurrentTemperaturesInternal();
        if (temps != null) {
            for (int i = 0; i < temps.size(); i++) {
                final Temperature t = temps.get(i);
                final float v = t.getValue();
                if (!isValidTemp(v)) {
                    continue;
                }
                switch (t.getType()) {
                    case Temperature.TYPE_SKIN:
                        skinMax = Float.isNaN(skinMax) ? v : Math.max(skinMax, v);
                        break;
                    case Temperature.TYPE_BATTERY:
                        halBatMax = Float.isNaN(halBatMax) ? v : Math.max(halBatMax, v);
                        break;
                    case Temperature.TYPE_CPU:
                    case Temperature.TYPE_GPU:
                        socMax = Float.isNaN(socMax) ? v : Math.max(socMax, v);
                        break;
                    case Temperature.TYPE_USB_PORT:
                        usbMax = Float.isNaN(usbMax) ? v : Math.max(usbMax, v);
                        break;
                    default:
                        break;
                }
            }
        }

        final float batC = isValidTemp(mCachedBatTempC) ? mCachedBatTempC : halBatMax;
        float socEquiv = Float.NaN;
        if (!Float.isNaN(socMax)) {
            mSocEmaC = Float.isNaN(mSocEmaC)
                    ? socMax
                    : (SOC_EMA_ALPHA * socMax + (1.0f - SOC_EMA_ALPHA) * mSocEmaC);
            // Scale SoC temperature to skin-equivalent envelope so transient CPU spikes
            // do not push a cool phone over the skin/battery floor.
            socEquiv = Math.min(mSocEmaC * 0.62f,
                    !Float.isNaN(batC) ? (batC + 15.0f) : 65.0f);
        }

        float weightedSum = 0.0f;
        float weightTotal = 0.0f;
        if (!Float.isNaN(skinMax)) {
            weightedSum += skinMax * 0.45f;
            weightTotal += 0.45f;
        }
        if (!Float.isNaN(batC)) {
            weightedSum += batC * 0.40f;
            weightTotal += 0.40f;
        }
        if (!Float.isNaN(socEquiv)) {
            weightedSum += socEquiv * 0.15f;
            weightTotal += 0.15f;
        }
        if (weightTotal <= 0.0f) {
            return null;
        }
        final float compTemp = weightedSum / weightTotal;
        return new Sample(now, compTemp, batC, skinMax, usbMax, mCharging);
    }

    @GuardedBy("mLock")
    @Nullable
    private String evaluateTriggerLocked(Sample cur) {
        final float rise60 = computeRiseLocked(cur, 60_000L, true);
        final float rise120 = computeRiseLocked(cur, 120_000L, true);
        final float rise180 = computeRiseLocked(cur, 180_000L, true);
        final float batRise180 = computeBatRiseLocked(cur, 180_000L);
        final float batRise120 = computeBatRiseLocked(cur, 120_000L);
        final float usbRise120 = computeUsbRiseLocked(cur, 120_000L);

        if (cur.charging) {
            if (!mChargingProtectionEnabled) {
                return null;
            }
            final long chargeDurationMs = mChargingSinceElapsedMs >= 0
                    ? (cur.elapsedMs - mChargingSinceElapsedMs)
                    : 0L;

            if (!Float.isNaN(cur.usbTempC) && cur.usbTempC >= mUsbHighC
                    && !Float.isNaN(usbRise120) && usbRise120 >= mUsbRise120sC) {
                return String.format(Locale.US, "charging_usb_spike(usb=%.1fC,+%.1fC/2m)",
                        cur.usbTempC, usbRise120);
            }

            if (chargeDurationMs < mChargeGraceMs) {
                // Grace period: allow normal fast-charge warm-up unless crossing ceiling.
                final boolean overCeiling = (!Float.isNaN(cur.batTempC)
                        && cur.batTempC >= mChargeGraceCeilingC)
                        || cur.compTempC >= (mChargeGraceCeilingC + 1.0f);
                if (overCeiling && !Float.isNaN(rise60) && rise60 >= 1.8f) {
                    return String.format(Locale.US, "charging_grace_ceiling(comp=%.1fC,+%.1fC/1m)",
                            cur.compTempC, rise60);
                }
                if (cur.compTempC >= mMinFloorC && !Float.isNaN(rise60) && rise60 >= 4.5f) {
                    return String.format(Locale.US, "charging_extreme_slope(comp=%.1fC,+%.1fC/1m)",
                            cur.compTempC, rise60);
                }
                return null;
            }

            // Post-grace charging detection (blanket/insulated charging).
            final boolean highFloor = (!Float.isNaN(cur.batTempC) && cur.batTempC >= mChargeFloorC)
                    || cur.compTempC >= (mChargeFloorC + 1.0f);
            if (highFloor && !Float.isNaN(rise180) && rise180 >= mChargeRise180sC) {
                return String.format(Locale.US, "charging_insulated_rise(comp=%.1fC,+%.1fC/3m)",
                        cur.compTempC, rise180);
            }
            if (!Float.isNaN(cur.batTempC) && cur.batTempC >= mChargeAbsHighC
                    && !Float.isNaN(batRise120) && batRise120 >= mChargeAbsRise120sC) {
                return String.format(Locale.US, "charging_abs_high_climb(bat=%.1fC,+%.1fC/2m)",
                        cur.batTempC, batRise120);
            }
            if (cur.compTempC >= (mMinFloorC + 2.0f)
                    && !Float.isNaN(rise180) && rise180 >= (mRise180sC + 0.5f)) {
                return String.format(Locale.US, "charging_rapid_rise(comp=%.1fC,+%.1fC/3m)",
                        cur.compTempC, rise180);
            }
            return null;
        }

        // Non-charging track.
        if (cur.compTempC >= mMinFloorC) {
            if (!Float.isNaN(rise60) && rise60 >= mRise60sC) {
                return String.format(Locale.US, "rapid_rise_60s(comp=%.1fC,+%.1fC/1m)",
                        cur.compTempC, rise60);
            }
            if (!Float.isNaN(rise180) && rise180 >= mRise180sC) {
                return String.format(Locale.US, "rapid_rise_180s(comp=%.1fC,+%.1fC/3m)",
                        cur.compTempC, rise180);
            }
        }
        if (!Float.isNaN(cur.batTempC) && cur.batTempC >= mBatHighFloorC
                && !Float.isNaN(batRise180) && batRise180 >= mBatHighRise180sC) {
            return String.format(Locale.US, "high_bat_climb(bat=%.1fC,+%.1fC/3m)",
                    cur.batTempC, batRise180);
        }
        return null;
    }

    @GuardedBy("mLock")
    private float computeRiseLocked(Sample cur, long windowMs, boolean comp) {
        final Sample base = findBaselineSampleLocked(cur.elapsedMs, windowMs);
        if (base == null) {
            return Float.NaN;
        }
        return comp ? (cur.compTempC - base.compTempC) : (cur.batTempC - base.batTempC);
    }

    @GuardedBy("mLock")
    private float computeBatRiseLocked(Sample cur, long windowMs) {
        if (Float.isNaN(cur.batTempC)) {
            return Float.NaN;
        }
        final Sample base = findBaselineSampleLocked(cur.elapsedMs, windowMs);
        if (base == null || Float.isNaN(base.batTempC)) {
            return Float.NaN;
        }
        return cur.batTempC - base.batTempC;
    }

    @GuardedBy("mLock")
    private float computeUsbRiseLocked(Sample cur, long windowMs) {
        if (Float.isNaN(cur.usbTempC)) {
            return Float.NaN;
        }
        final Sample base = findBaselineSampleLocked(cur.elapsedMs, windowMs);
        if (base == null || Float.isNaN(base.usbTempC)) {
            return Float.NaN;
        }
        return cur.usbTempC - base.usbTempC;
    }

    @GuardedBy("mLock")
    @Nullable
    private Sample findBaselineSampleLocked(long now, long windowMs) {
        final long target = now - windowMs;
        Sample best = null;
        long bestDiff = Long.MAX_VALUE;
        for (Sample s : mSamples) {
            if (s.elapsedMs >= now - 10_000L) {
                continue;
            }
            final long diff = Math.abs(s.elapsedMs - target);
            if (diff < bestDiff) {
                bestDiff = diff;
                best = s;
            }
        }
        // Accept baseline only if it covers at least half the requested window.
        if (best != null && (now - best.elapsedMs) >= (windowMs / 2L)) {
            return best;
        }
        return null;
    }

    @GuardedBy("mLock")
    private boolean isUserActivelyInteractingLocked(long now) {
        if (!mPowerManager.isInteractive()) {
            return false;
        }
        return mLastRealInteractionElapsedMs >= 0
                && (now - mLastRealInteractionElapsedMs) <= mActiveUserWindowMs;
    }

    private boolean isDeviceLocked() {
        return mKeyguardManager != null && mKeyguardManager.isKeyguardLocked();
    }

    @GuardedBy("mLock")
    private void enterNotifiedLocked(long now, Sample sample, String reason) {
        mState = State.NOTIFIED;
        mLastTriggerReason = reason;
        mNotifyInteractionCount = 0;
        mLastNotifyInteractionElapsedMs = -1L;
        mStageDeadlineElapsedMs = now + mNotifyEscalationMs;

        scheduleStageAlarmLocked(mStageDeadlineElapsedMs);
        sendUiStageBroadcastLocked(STAGE_NOTIFY, sample, reason);
        Slog.w(TAG, "Entered NOTIFIED: " + reason + " deadlineIn=" + (mNotifyEscalationMs / 1000)
                + "s");
    }

    private void onStageAlarmFired() {
        final long now = SystemClock.elapsedRealtime();
        synchronized (mLock) {
            if (!mEnabled) {
                return;
            }
            if (mState == State.NOTIFIED) {
                mState = State.COUNTDOWN;
                mStageDeadlineElapsedMs = now + mCountdownMs;
                acquireWakeLock(mCountdownMs + 15_000L);
                scheduleStageAlarmLocked(mStageDeadlineElapsedMs);
                sendUiStageBroadcastLocked(STAGE_COUNTDOWN, mSamples.peekLast(),
                        mLastTriggerReason);
                Slog.w(TAG, "Escalated to COUNTDOWN (60s, non-auto-canceling)");
            } else if (mState == State.COUNTDOWN) {
                executeShutdownLocked("countdown_expired");
            }
        }
    }

    private void handleUserAction(@Nullable String userAction) {
        if (userAction == null) {
            return;
        }
        final long now = SystemClock.elapsedRealtime();
        synchronized (mLock) {
            if (!mEnabled) {
                return;
            }
            if (USER_ACTION_IGNORE.equals(userAction)) {
                if (mState == State.NOTIFIED || mState == State.COUNTDOWN) {
                    cancelStageAlarmLocked();
                    releaseWakeLock();
                    mState = State.SNOOZED;
                    mConsecutiveHits = 0;
                    mStageDeadlineElapsedMs = 0L;
                    final long snoozeMs = mSnoozeMinutes * 60_000L;
                    mSnoozeUntilElapsedMs = now + snoozeMs;
                    writeSnoozeUntilSetting(System.currentTimeMillis() + snoozeMs);
                    sendUiStageBroadcastLocked(STAGE_DISMISS, mSamples.peekLast(), "user_ignored");
                    Slog.i(TAG, "Alert ignored by user; snoozed for " + mSnoozeMinutes + "m");
                }
            } else if (USER_ACTION_SHUTDOWN_NOW.equals(userAction)) {
                if (mState == State.NOTIFIED || mState == State.COUNTDOWN) {
                    executeShutdownLocked("user_shutdown_now");
                }
            }
        }
    }

    @GuardedBy("mLock")
    private void executeShutdownLocked(String why) {
        cancelStageAlarmLocked();
        sendUiStageBroadcastLocked(STAGE_DISMISS, mSamples.peekLast(), why);
        if (mDryRun) {
            Slog.w(TAG, "[DRY-RUN] Shutdown skipped (" + why + "); resetting to IDLE");
            mState = State.IDLE;
            mConsecutiveHits = 0;
            mStageDeadlineElapsedMs = 0L;
            releaseWakeLock();
            return;
        }
        mState = State.SHUTTING_DOWN;
        Slog.e(TAG, "Executing thermal runaway guard shutdown: " + why
                + " trigger=" + mLastTriggerReason);
        UiThread.getHandler().post(() -> {
            final Context uiCtx = ActivityThread.currentActivityThread().getSystemUiContext();
            ShutdownThread.shutdown(uiCtx != null ? uiCtx : mContext, SHUTDOWN_REASON, false);
        });
    }

    @GuardedBy("mLock")
    private void scheduleStageAlarmLocked(long triggerAtElapsedMs) {
        mAlarmManager.cancel(mStageAlarmIntent);
        mAlarmManager.setExactAndAllowWhileIdle(
                AlarmManager.ELAPSED_REALTIME_WAKEUP,
                triggerAtElapsedMs,
                mStageAlarmIntent);
    }

    @GuardedBy("mLock")
    private void cancelStageAlarmLocked() {
        mAlarmManager.cancel(mStageAlarmIntent);
    }

    @GuardedBy("mLock")
    private void scheduleNextSampleLocked(long now, float lastCompC) {
        mHandler.removeCallbacks(mSampleRunnable);
        mAlarmManager.cancel(mSampleAlarmIntent);
        if (!mEnabled || mState == State.SHUTTING_DOWN) {
            return;
        }
        final boolean interactive = mPowerManager.isInteractive();
        if (interactive || mCharging || mState == State.NOTIFIED || mState == State.COUNTDOWN) {
            mHandler.postDelayed(mSampleRunnable, mSampleIntervalMs);
        } else {
            // Save battery while pocketed and cool; tighten when warm.
            final long intervalMs = (!Float.isNaN(lastCompC) && lastCompC >= 35.0f)
                    ? Math.max(mSampleIntervalMs, 30_000L)
                    : 60_000L;
            mAlarmManager.setWindow(
                    AlarmManager.ELAPSED_REALTIME_WAKEUP,
                    now + intervalMs,
                    15_000L,
                    mSampleAlarmIntent);
        }
    }

    @GuardedBy("mLock")
    private void sendUiStageBroadcastLocked(String stage, @Nullable Sample sample, String reason) {
        final Intent intent = new Intent(ACTION_THERMAL_GUARD_STATE);
        intent.setPackage(SYSTEMUI_PACKAGE);
        intent.addFlags(Intent.FLAG_RECEIVER_FOREGROUND);
        intent.putExtra(EXTRA_STAGE, stage);
        intent.putExtra(EXTRA_DEADLINE_ELAPSED_MS, mStageDeadlineElapsedMs);
        intent.putExtra(EXTRA_SNOOZE_MINUTES, mSnoozeMinutes);
        intent.putExtra(EXTRA_DRY_RUN, mDryRun);
        intent.putExtra(EXTRA_REASON, reason);
        if (sample != null) {
            intent.putExtra(EXTRA_COMP_TEMP_DECI_C, Math.round(sample.compTempC * 10.0f));
            intent.putExtra(EXTRA_BAT_TEMP_DECI_C,
                    Float.isNaN(sample.batTempC) ? -1 : Math.round(sample.batTempC * 10.0f));
            intent.putExtra(EXTRA_CHARGING, sample.charging);
        } else {
            intent.putExtra(EXTRA_COMP_TEMP_DECI_C, -1);
            intent.putExtra(EXTRA_BAT_TEMP_DECI_C, -1);
            intent.putExtra(EXTRA_CHARGING, mCharging);
        }
        mContext.sendBroadcastAsUser(
                intent, UserHandle.ALL, android.Manifest.permission.DEVICE_POWER);
    }

    private void acquireWakeLock(long timeoutMs) {
        if (!mStageWakeLock.isHeld()) {
            mStageWakeLock.acquire(timeoutMs);
        }
    }

    private void releaseWakeLock() {
        if (mStageWakeLock.isHeld()) {
            mStageWakeLock.release();
        }
    }

    private void writeSnoozeUntilSetting(long wallMs) {
        mHandler.post(() -> Settings.Secure.putLongForUser(
                mContext.getContentResolver(),
                Settings.Secure.AURORA_THERMAL_GUARD_SNOOZE_UNTIL,
                wallMs,
                UserHandle.USER_CURRENT));
    }

    private void clearSnoozeUntilSetting() {
        writeSnoozeUntilSetting(0L);
    }

    private static boolean isValidTemp(float tempC) {
        return !Float.isNaN(tempC) && !Float.isInfinite(tempC)
                && tempC >= MIN_VALID_TEMP_C && tempC <= MAX_VALID_TEMP_C;
    }

    void dump(PrintWriter pw) {
        final long now = SystemClock.elapsedRealtime();
        synchronized (mLock) {
            pw.println("ThermalRunawayGuard:");
            pw.println("  enabled=" + mEnabled
                    + " chargingProtection=" + mChargingProtectionEnabled
                    + " state=" + mState
                    + " dryRun=" + mDryRun);
            pw.println("  snoozeMinutes=" + mSnoozeMinutes
                    + " snoozeRemainingSec="
                    + (mState == State.SNOOZED
                            ? Math.max(0L, (mSnoozeUntilElapsedMs - now) / 1000L) : 0L));
            pw.println("  charging=" + mCharging
                    + " consecutiveHits=" + mConsecutiveHits
                    + " samples=" + mSamples.size()
                    + " lastReason=" + mLastTriggerReason);
            pw.println("  lastRealInteractionAgeSec="
                    + (mLastRealInteractionElapsedMs >= 0
                            ? ((now - mLastRealInteractionElapsedMs) / 1000L) : -1L));
            final Sample last = mSamples.peekLast();
            if (last != null) {
                pw.println(String.format(Locale.US,
                        "  lastSample: comp=%.1fC bat=%.1fC skin=%.1fC usb=%.1fC"
                                + " rise60=%.2fC rise180=%.2fC",
                        last.compTempC, last.batTempC, last.skinTempC, last.usbTempC,
                        computeRiseLocked(last, 60_000L, true),
                        computeRiseLocked(last, 180_000L, true)));
            }
        }
    }

    int handleShellCommand(ShellCommand cmd, PrintWriter pw) {
        final String sub = cmd.getNextArg();
        if (sub == null || "status".equals(sub)) {
            dump(pw);
            return 0;
        }
        switch (sub) {
            case "dry-run": {
                final String arg = cmd.getNextArgRequired();
                final boolean on = "1".equals(arg) || "true".equalsIgnoreCase(arg);
                synchronized (mLock) {
                    mDryRun = on;
                }
                pw.println("dryRun=" + on);
                return 0;
            }
            case "clear-snooze": {
                synchronized (mLock) {
                    mSnoozeUntilElapsedMs = 0L;
                    if (mState == State.SNOOZED) {
                        mState = State.IDLE;
                    }
                    mConsecutiveHits = 0;
                    clearSnoozeUntilSetting();
                }
                pw.println("snooze cleared");
                return 0;
            }
            case "reset": {
                synchronized (mLock) {
                    cancelStageAlarmLocked();
                    releaseWakeLock();
                    mSamples.clear();
                    mConsecutiveHits = 0;
                    mSnoozeUntilElapsedMs = 0L;
                    mStageDeadlineElapsedMs = 0L;
                    mState = State.IDLE;
                    clearSnoozeUntilSetting();
                    sendUiStageBroadcastLocked(STAGE_DISMISS, null, "shell_reset");
                }
                pw.println("guard reset to IDLE");
                return 0;
            }
            case "simulate": {
                return runSimulate(cmd, pw);
            }
            default:
                pw.println("Unknown guard subcommand: " + sub);
                return -1;
        }
    }

    private int runSimulate(ShellCommand cmd, PrintWriter pw) {
        float batC = 41.5f;
        float skinC = 42.0f;
        float usbC = Float.NaN;
        float slopeC = 3.0f;
        boolean charging = false;
        boolean directTrigger = false;

        String opt;
        while ((opt = cmd.getNextOption()) != null) {
            switch (opt) {
                case "--bat":
                    batC = Float.parseFloat(cmd.getNextArgRequired());
                    break;
                case "--skin":
                    skinC = Float.parseFloat(cmd.getNextArgRequired());
                    break;
                case "--usb":
                    usbC = Float.parseFloat(cmd.getNextArgRequired());
                    break;
                case "--slope":
                    slopeC = Float.parseFloat(cmd.getNextArgRequired());
                    break;
                case "--charging":
                    charging = "1".equals(cmd.getNextArgRequired());
                    break;
                case "--trigger":
                    directTrigger = true;
                    break;
                default:
                    pw.println("Unknown option: " + opt);
                    return -1;
            }
        }

        final long now = SystemClock.elapsedRealtime();
        final float compHigh = skinC * 0.53f + batC * 0.47f;
        final float compLow = compHigh - slopeC;
        final float batLow = batC - slopeC;
        final Sample finalSample = new Sample(now, compHigh, batC, skinC, usbC, charging);

        synchronized (mLock) {
            if (!mEnabled) {
                pw.println("Guard is disabled in Settings");
                return -1;
            }
            if (directTrigger) {
                mSamples.clear();
                mSamples.addLast(new Sample(now - 60_000L, compLow, batLow,
                        skinC - slopeC, usbC, charging));
                mSamples.addLast(finalSample);
                enterNotifiedLocked(now, finalSample, "shell_simulate_trigger");
                pw.println("Triggered NOTIFIED stage directly");
                return 0;
            }
            mSamples.clear();
            mSamples.addLast(new Sample(now - 60_000L, compLow, batLow,
                    skinC - slopeC, usbC, charging));
            mSamples.addLast(new Sample(now - 15_000L, compHigh - 0.3f, batC - 0.3f,
                    skinC - 0.3f, usbC, charging));
            mCharging = charging;
            if (charging && mChargingSinceElapsedMs < 0) {
                mChargingSinceElapsedMs = now - mChargeGraceMs - 10_000L;
            }
            mConsecutiveHits = 1;
        }
        collectAndEvaluate(finalSample);
        dump(pw);
        return 0;
    }
}
