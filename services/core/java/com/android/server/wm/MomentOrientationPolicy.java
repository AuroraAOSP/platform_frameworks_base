/*
 * SPDX-FileCopyrightText: The uwuAOSP Project
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.server.wm;

import static android.content.res.Configuration.ORIENTATION_LANDSCAPE;
import static android.content.res.Configuration.ORIENTATION_PORTRAIT;

import android.content.pm.ActivityInfo;
import android.graphics.Rect;

/** Resolves content orientation independently of the physical display's orientation authority. */
final class MomentOrientationPolicy {
    private MomentOrientationPolicy() {}

    static int resolve(ActivityRecord activity, Rect currentBounds, int displayOrientation) {
        // Fixed, reverse, locked and natural-orientation requests are resolved by WM, including
        // its per-app overrides. Flexible requests follow the existing display, not a new sensor
        // listener that could rotate the desktop on behalf of the floating activity.
        return resolve(activity != null ? activity.getRequestedConfigurationOrientation() : 0,
                activity != null ? activity.getOverrideOrientation()
                        : ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED,
                currentBounds, displayOrientation);
    }

    static int resolve(int requestedConfigurationOrientation, int requestedOrientation,
            Rect currentBounds, int displayOrientation) {
        if (requestedConfigurationOrientation == ORIENTATION_LANDSCAPE
                || requestedConfigurationOrientation == ORIENTATION_PORTRAIT) {
            return requestedConfigurationOrientation;
        }
        switch (requestedOrientation) {
            case ActivityInfo.SCREEN_ORIENTATION_USER:
            case ActivityInfo.SCREEN_ORIENTATION_FULL_USER:
            case ActivityInfo.SCREEN_ORIENTATION_SENSOR:
            case ActivityInfo.SCREEN_ORIENTATION_FULL_SENSOR:
                return displayOrientation == ORIENTATION_LANDSCAPE
                        ? ORIENTATION_LANDSCAPE : ORIENTATION_PORTRAIT;
            default:
                // UNSPECIFIED and BEHIND retain the task's content orientation. In particular,
                // a temporary SDK page must not silently turn an existing landscape task upright.
                if (!currentBounds.isEmpty()) {
                    return currentBounds.width() > currentBounds.height()
                            ? ORIENTATION_LANDSCAPE : ORIENTATION_PORTRAIT;
                }
                return displayOrientation == ORIENTATION_LANDSCAPE
                        ? ORIENTATION_LANDSCAPE : ORIENTATION_PORTRAIT;
        }
    }
}
