/*
 * SPDX-FileCopyrightText: The uwuAOSP Project
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.server.wm;

import static android.content.pm.ActivityInfo.SCREEN_ORIENTATION_BEHIND;
import static android.content.pm.ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE;
import static android.content.pm.ActivityInfo.SCREEN_ORIENTATION_LOCKED;
import static android.content.pm.ActivityInfo.SCREEN_ORIENTATION_PORTRAIT;
import static android.content.pm.ActivityInfo.SCREEN_ORIENTATION_USER;
import static android.content.res.Configuration.ORIENTATION_LANDSCAPE;
import static android.content.res.Configuration.ORIENTATION_PORTRAIT;
import static android.content.res.Configuration.ORIENTATION_UNDEFINED;

import static org.junit.Assert.assertEquals;

import android.graphics.Rect;

import androidx.test.filters.SmallTest;

import org.junit.Test;

@SmallTest
public class MomentOrientationPolicyTests {
    @Test
    public void explicitLandscapeDoesNotDependOnDisplayOrientation() {
        assertEquals(ORIENTATION_LANDSCAPE, MomentOrientationPolicy.resolve(
                ORIENTATION_LANDSCAPE, SCREEN_ORIENTATION_LANDSCAPE,
                new Rect(0, 0, 1080, 1920), ORIENTATION_PORTRAIT));
    }

    @Test
    public void explicitPortraitDoesNotDependOnDisplayOrientation() {
        assertEquals(ORIENTATION_PORTRAIT, MomentOrientationPolicy.resolve(
                ORIENTATION_PORTRAIT, SCREEN_ORIENTATION_PORTRAIT,
                new Rect(0, 0, 1920, 1080), ORIENTATION_LANDSCAPE));
    }

    @Test
    public void lockedOrientationKeepsTheResolvedActivityOrientation() {
        assertEquals(ORIENTATION_LANDSCAPE, MomentOrientationPolicy.resolve(
                ORIENTATION_LANDSCAPE, SCREEN_ORIENTATION_LOCKED,
                new Rect(0, 0, 1080, 1920), ORIENTATION_PORTRAIT));
    }

    @Test
    public void behindRetainsContentOrientationInsteadOfFollowingDesktop() {
        assertEquals(ORIENTATION_LANDSCAPE, MomentOrientationPolicy.resolve(
                ORIENTATION_UNDEFINED, SCREEN_ORIENTATION_BEHIND,
                new Rect(0, 0, 1920, 1080), ORIENTATION_PORTRAIT));
    }

    @Test
    public void userOrientationFollowsTheDisplayWithoutChangingIt() {
        assertEquals(ORIENTATION_PORTRAIT, MomentOrientationPolicy.resolve(
                ORIENTATION_UNDEFINED, SCREEN_ORIENTATION_USER,
                new Rect(0, 0, 1920, 1080), ORIENTATION_PORTRAIT));
    }
}
