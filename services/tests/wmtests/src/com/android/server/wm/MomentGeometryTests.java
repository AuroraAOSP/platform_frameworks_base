/*
 * SPDX-FileCopyrightText: The uwuAOSP Project
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.server.wm;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import android.graphics.Insets;
import android.graphics.Rect;

import androidx.test.filters.SmallTest;
import androidx.test.runner.AndroidJUnit4;

import org.junit.Test;
import org.junit.runner.RunWith;

@SmallTest
@RunWith(AndroidJUnit4.class)
public class MomentGeometryTests {
    @Test
    public void contentRatioExcludesSystemBars() {
        final Insets bars = Insets.of(24, 60, 12, 48);
        for (boolean landscape : new boolean[]{false, true}) {
            final Rect bounds = MomentGeometry.getContentBounds(1080, landscape,
                    MomentGeometry.DEFAULT_CONTENT_ASPECT_RATIO, bars);
            bounds.inset(bars.left, bars.top, bars.right, bars.bottom);
            final int shortEdge = landscape ? bounds.height() : bounds.width();
            final int longEdge = landscape ? bounds.width() : bounds.height();
            assertEquals(Math.round(shortEdge * 16f / 9f), longEdge);
        }
    }

    @Test
    public void contentRatioIsIndependentOfOrientation() {
        final Rect portrait = MomentGeometry.getContentBounds(1080, false,
                MomentGeometry.DEFAULT_CONTENT_ASPECT_RATIO, Insets.NONE);
        final Rect landscape = MomentGeometry.getContentBounds(1080, true,
                MomentGeometry.DEFAULT_CONTENT_ASPECT_RATIO, Insets.NONE);
        assertEquals(portrait.width(), landscape.height());
        assertEquals(portrait.height(), landscape.width());
    }

    @Test
    public void excessiveInsetsKeepTheContentLongEdgePositive() {
        final Rect bounds = MomentGeometry.getContentBounds(100, false,
                MomentGeometry.DEFAULT_CONTENT_ASPECT_RATIO, Insets.of(60, 0, 60, 0));
        assertTrue(bounds.height() > 0);
    }
}
