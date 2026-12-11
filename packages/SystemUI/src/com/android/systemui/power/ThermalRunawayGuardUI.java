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

package com.android.systemui.power;

import android.app.Notification;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.Handler;
import android.os.PowerManager;
import android.os.SystemClock;
import android.os.UserHandle;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.util.Slog;
import android.view.WindowManager;

import com.android.settingslib.Utils;
import com.android.systemui.res.R;
import com.android.systemui.statusbar.notification.NotificationUtils;
import com.android.systemui.statusbar.phone.SystemUIDialog;
import com.android.systemui.util.NotificationChannels;

import java.util.Locale;

/**
 * SystemUI presentation layer for Aurora Thermal Runaway Guard.
 *
 * <p>Receives protected state broadcasts from {@code ThermalRunawayGuard} in system_server,
 * renders the stage-1 actionable notification and the stage-2 wake-on-lockscreen 60-second
 * shutdown countdown dialog, and forwards user actions back to system_server.
 */
final class ThermalRunawayGuardUI {
    private static final String TAG = "ThermalRunawayGuardUI";
    private static final String TAG_NOTIFICATION = "aurora_thermal_guard";
    private static final int NOTIFICATION_ID = 0x41555447; // "AUTG"

    private static final String ACTION_THERMAL_GUARD_STATE =
            "com.android.systemui.action.AURORA_THERMAL_GUARD_STATE";
    private static final String ACTION_THERMAL_GUARD_USER_ACTION =
            "com.android.server.action.AURORA_THERMAL_GUARD_USER_ACTION";

    private static final String ACTION_CLICK_IGNORE =
            "com.android.systemui.power.AURORA_THERMAL_GUARD_CLICK_IGNORE";
    private static final String ACTION_CLICK_SHUTDOWN =
            "com.android.systemui.power.AURORA_THERMAL_GUARD_CLICK_SHUTDOWN";

    private static final String EXTRA_STAGE = "stage";
    private static final String STAGE_NOTIFY = "notify";
    private static final String STAGE_COUNTDOWN = "countdown";
    private static final String STAGE_DISMISS = "dismiss";

    private static final String EXTRA_COMP_TEMP_DECI_C = "comp_temp_deci_c";
    private static final String EXTRA_BAT_TEMP_DECI_C = "bat_temp_deci_c";
    private static final String EXTRA_CHARGING = "charging";
    private static final String EXTRA_DEADLINE_ELAPSED_MS = "deadline_elapsed_ms";
    private static final String EXTRA_DRY_RUN = "dry_run";

    private static final String EXTRA_USER_ACTION = "user_action";
    private static final String USER_ACTION_IGNORE = "ignore";
    private static final String USER_ACTION_SHUTDOWN_NOW = "shutdown_now";

    private static final long[] ALERT_VIBRATION_PATTERN = {0, 280, 180, 280};

    private final Context mContext;
    private final Handler mHandler;
    private final NotificationManager mNoMan;
    private final PowerManager mPowerManager;
    private final SystemUIDialog.Factory mDialogFactory;

    private SystemUIDialog mCountdownDialog;
    private long mCountdownDeadlineElapsedMs;
    private String mCountdownTempLabel = "";
    private boolean mCountdownCharging;
    private boolean mCountdownDryRun;

    private final Runnable mCountdownTickRunnable = new Runnable() {
        @Override
        public void run() {
            if (mCountdownDialog == null || !mCountdownDialog.isShowing()) {
                return;
            }
            final long remainingMs =
                    Math.max(0L, mCountdownDeadlineElapsedMs - SystemClock.elapsedRealtime());
            final int remainingSec = (int) ((remainingMs + 999L) / 1000L);
            mCountdownDialog.setMessage(buildCountdownMessage(
                    mCountdownTempLabel, mCountdownCharging, remainingSec, mCountdownDryRun));
            if (remainingMs > 0L) {
                mHandler.postDelayed(this, 500L);
            }
        }
    };

    private final BroadcastReceiver mReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            final String action = intent.getAction();
            if (ACTION_THERMAL_GUARD_STATE.equals(action)) {
                handleStateIntent(intent);
            } else if (ACTION_CLICK_IGNORE.equals(action)) {
                dismissAll();
                sendUserAction(USER_ACTION_IGNORE);
            } else if (ACTION_CLICK_SHUTDOWN.equals(action)) {
                dismissAll();
                sendUserAction(USER_ACTION_SHUTDOWN_NOW);
            }
        }
    };

    ThermalRunawayGuardUI(
            Context context,
            Handler handler,
            NotificationManager noMan,
            PowerManager powerManager,
            SystemUIDialog.Factory dialogFactory) {
        mContext = context;
        mHandler = handler;
        mNoMan = noMan;
        mPowerManager = powerManager;
        mDialogFactory = dialogFactory;
    }

    void start() {
        final IntentFilter stateFilter = new IntentFilter(ACTION_THERMAL_GUARD_STATE);
        mContext.registerReceiverAsUser(
                mReceiver,
                UserHandle.ALL,
                stateFilter,
                android.Manifest.permission.DEVICE_POWER,
                mHandler,
                Context.RECEIVER_EXPORTED);

        final IntentFilter clickFilter = new IntentFilter();
        clickFilter.addAction(ACTION_CLICK_IGNORE);
        clickFilter.addAction(ACTION_CLICK_SHUTDOWN);
        mContext.registerReceiverAsUser(
                mReceiver,
                UserHandle.ALL,
                clickFilter,
                android.Manifest.permission.DEVICE_POWER,
                mHandler,
                Context.RECEIVER_NOT_EXPORTED);
    }

    private void handleStateIntent(Intent intent) {
        final String stage = intent.getStringExtra(EXTRA_STAGE);
        final int compDeci = intent.getIntExtra(EXTRA_COMP_TEMP_DECI_C, -1);
        final int batDeci = intent.getIntExtra(EXTRA_BAT_TEMP_DECI_C, -1);
        final boolean charging = intent.getBooleanExtra(EXTRA_CHARGING, false);
        final long deadlineElapsed = intent.getLongExtra(EXTRA_DEADLINE_ELAPSED_MS, 0L);
        final boolean dryRun = intent.getBooleanExtra(EXTRA_DRY_RUN, false);
        final String tempLabel = formatTempLabel(compDeci, batDeci);

        if (STAGE_NOTIFY.equals(stage)) {
            showNotifyStage(tempLabel, charging);
        } else if (STAGE_COUNTDOWN.equals(stage)) {
            showCountdownStage(tempLabel, charging, deadlineElapsed, dryRun);
        } else if (STAGE_DISMISS.equals(stage)) {
            dismissAll();
        }
    }

    private void showNotifyStage(String tempLabel, boolean charging) {
        dismissCountdownDialog();
        final String text = mContext.getString(
                charging ? R.string.aurora_thermal_guard_notify_text_charging
                        : R.string.aurora_thermal_guard_notify_text,
                tempLabel);

        final PendingIntent ignorePi = PendingIntent.getBroadcast(
                mContext, 101,
                new Intent(ACTION_CLICK_IGNORE).setPackage(mContext.getPackageName()),
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        final PendingIntent shutdownPi = PendingIntent.getBroadcast(
                mContext, 102,
                new Intent(ACTION_CLICK_SHUTDOWN).setPackage(mContext.getPackageName()),
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);

        final Notification.Builder nb = new Notification.Builder(mContext, NotificationChannels.ALERTS)
                .setSmallIcon(R.drawable.ic_device_thermostat_24)
                .setContentTitle(mContext.getString(R.string.aurora_thermal_guard_notify_title))
                .setContentText(text)
                .setStyle(new Notification.BigTextStyle().bigText(text))
                .setVisibility(Notification.VISIBILITY_PUBLIC)
                .setCategory(Notification.CATEGORY_ALARM)
                .setOngoing(true)
                .setAutoCancel(false)
                .setColor(Utils.getColorAttrDefaultColor(mContext, android.R.attr.colorError))
                .addAction(new Notification.Action.Builder(
                        null,
                        mContext.getString(R.string.aurora_thermal_guard_action_ignore),
                        ignorePi).build())
                .addAction(new Notification.Action.Builder(
                        null,
                        mContext.getString(R.string.aurora_thermal_guard_action_shutdown_now),
                        shutdownPi).build());
        NotificationUtils.overrideNotificationAppName(mContext, nb, false);
        mNoMan.notifyAsUser(TAG_NOTIFICATION, NOTIFICATION_ID, nb.build(), UserHandle.ALL);
        vibrateAttention();
    }

    private void showCountdownStage(
            String tempLabel, boolean charging, long deadlineElapsedMs, boolean dryRun) {
        mNoMan.cancelAsUser(TAG_NOTIFICATION, NOTIFICATION_ID, UserHandle.ALL);
        dismissCountdownDialog();

        try {
            mPowerManager.wakeUp(
                    SystemClock.uptimeMillis(),
                    PowerManager.WAKE_REASON_APPLICATION,
                    "aurora_thermal_guard_countdown");
        } catch (RuntimeException e) {
            Slog.w(TAG, "Failed to wake screen for countdown dialog", e);
        }

        mCountdownDeadlineElapsedMs = deadlineElapsedMs > 0L
                ? deadlineElapsedMs
                : (SystemClock.elapsedRealtime() + 60_000L);
        mCountdownTempLabel = tempLabel;
        mCountdownCharging = charging;
        mCountdownDryRun = dryRun;

        final int initialSec = (int) ((Math.max(0L,
                mCountdownDeadlineElapsedMs - SystemClock.elapsedRealtime()) + 999L) / 1000L);

        final SystemUIDialog d = mDialogFactory.create();
        d.setCancelable(false);
        d.setCanceledOnTouchOutside(false);
        d.setShowForAllUsers(true);
        d.setIconAttribute(android.R.attr.alertDialogIcon);
        d.setTitle(R.string.aurora_thermal_guard_countdown_title);
        d.setMessage(buildCountdownMessage(tempLabel, charging, initialSec, dryRun));
        d.setNegativeButton(R.string.aurora_thermal_guard_action_cancel_ignore,
                (dialog, which) -> {
                    dismissCountdownDialog();
                    sendUserAction(USER_ACTION_IGNORE);
                });
        d.setPositiveButton(R.string.aurora_thermal_guard_action_shutdown_now,
                (dialog, which) -> {
                    dismissCountdownDialog();
                    sendUserAction(USER_ACTION_SHUTDOWN_NOW);
                });
        d.setOnDismissListener(dialog -> {
            mHandler.removeCallbacks(mCountdownTickRunnable);
            if (mCountdownDialog == dialog) {
                mCountdownDialog = null;
            }
        });
        if (d.getWindow() != null) {
            d.getWindow().addFlags(
                    WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON
                            | WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
                            | WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED);
        }
        d.show();
        mCountdownDialog = d;
        vibrateAttention();
        mHandler.postDelayed(mCountdownTickRunnable, 500L);
    }

    private void dismissAll() {
        mNoMan.cancelAsUser(TAG_NOTIFICATION, NOTIFICATION_ID, UserHandle.ALL);
        dismissCountdownDialog();
    }

    private void dismissCountdownDialog() {
        mHandler.removeCallbacks(mCountdownTickRunnable);
        if (mCountdownDialog != null) {
            final SystemUIDialog d = mCountdownDialog;
            mCountdownDialog = null;
            if (d.isShowing()) {
                d.dismiss();
            }
        }
    }

    private void sendUserAction(String userAction) {
        final Intent intent = new Intent(ACTION_THERMAL_GUARD_USER_ACTION);
        intent.setPackage("android");
        intent.addFlags(Intent.FLAG_RECEIVER_FOREGROUND);
        intent.putExtra(EXTRA_USER_ACTION, userAction);
        mContext.sendBroadcastAsUser(
                intent, UserHandle.SYSTEM, android.Manifest.permission.DEVICE_POWER);
    }

    private void vibrateAttention() {
        final Vibrator vibrator = mContext.getSystemService(Vibrator.class);
        if (vibrator != null && vibrator.hasVibrator()) {
            vibrator.vibrate(VibrationEffect.createWaveform(ALERT_VIBRATION_PATTERN, -1));
        }
    }

    private String buildCountdownMessage(
            String tempLabel, boolean charging, int remainingSec, boolean dryRun) {
        final String base = mContext.getString(
                charging ? R.string.aurora_thermal_guard_countdown_message_charging
                        : R.string.aurora_thermal_guard_countdown_message,
                tempLabel, remainingSec);
        if (dryRun) {
            return base + mContext.getString(R.string.aurora_thermal_guard_countdown_dry_run_suffix);
        }
        return base;
    }

    private static String formatTempLabel(int compDeci, int batDeci) {
        final int chosen = compDeci > 0 ? compDeci : batDeci;
        if (chosen <= 0) {
            return "--°C";
        }
        return String.format(Locale.getDefault(), "%.1f°C", chosen / 10.0f);
    }
}
