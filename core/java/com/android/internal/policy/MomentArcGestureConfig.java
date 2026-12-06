/*
 * SPDX-FileCopyrightText: The uwuAOSP Project
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.internal.policy;

import android.content.Context;
import android.content.res.Resources;
import android.provider.Settings;

import com.android.internal.R;

/** Shared defaults and limits for the MomentArc trigger area. @hide */
public final class MomentArcGestureConfig {
    public static final int MIN_WIDTH_DP = 8;
    public static final int MAX_WIDTH_DP = 96;
    public static final int MIN_HEIGHT_DP = 8;
    public static final int MAX_HEIGHT_DP = 64;

    private MomentArcGestureConfig() {}

    public static int getDefaultWidthDp(Context context) {
        return readDefaultDp(context.getResources(), R.dimen.config_momentArcGestureWidth,
                MIN_WIDTH_DP, MAX_WIDTH_DP);
    }

    public static int getDefaultHeightDp(Context context) {
        return readDefaultDp(context.getResources(), R.dimen.config_momentArcGestureHeight,
                MIN_HEIGHT_DP, MAX_HEIGHT_DP);
    }

    public static int getWidthDp(Context context, int userId) {
        final int value = Settings.Secure.getIntForUser(context.getContentResolver(),
                Settings.Secure.MOMENT_ARC_GESTURE_WIDTH, -1, userId);
        return value <= 0 ? getDefaultWidthDp(context)
                : Math.max(MIN_WIDTH_DP, Math.min(MAX_WIDTH_DP, value));
    }

    public static int getHeightDp(Context context, int userId) {
        final int value = Settings.Secure.getIntForUser(context.getContentResolver(),
                Settings.Secure.MOMENT_ARC_GESTURE_HEIGHT, -1, userId);
        return value <= 0 ? getDefaultHeightDp(context)
                : Math.max(MIN_HEIGHT_DP, Math.min(MAX_HEIGHT_DP, value));
    }

    private static int readDefaultDp(Resources resources, int id, int min, int max) {
        final int dp = Math.round(resources.getDimension(id)
                / resources.getDisplayMetrics().density);
        return Math.max(min, Math.min(max, dp));
    }
}
