/*
 * Copyright (C) 2026 The PenguinOS Project
 * Copyright (C) 2026 AuroraAOSP
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.systemui.prism

import android.graphics.Rect
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier

interface LockscreenClockFace {
    val isEnabled: Boolean

    val cosUnlock: Boolean

    val fadeEnd: Float

    @Composable fun Placeholder(large: Boolean, modifier: Modifier)

    @Composable fun Overlay(alpha: () -> Float, unlocking: () -> Float)

    fun handoff(): Handoff?

    fun onHandedOff()

    /** Return drawing ownership when the launcher animation ends or is cancelled. */
    fun onHandoffFinished() {}

    data class Handoff(val bounds: Rect, val fontHeight: Int)
}
