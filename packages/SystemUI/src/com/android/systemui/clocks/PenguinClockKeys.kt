// SPDX-License-Identifier: Apache-2.0
package com.android.systemui.clocks

/**
 * Local Secure-setting keys used by the PenguinOS clock style library. Keeping them here avoids
 * adding vendor-specific constants to the AOSP Settings provider and makes the port self-contained.
 */
object PenguinClockKeys {
    const val STYLE = "lock_screen_custom_clock_style"
    const val COLOR_MODE = "lock_screen_custom_clock_color_mode"
    const val CUSTOM_COLOR = "lock_screen_custom_clock_custom_color"
    const val OPACITY = "lock_screen_custom_clock_opacity"
    const val MARGIN_TOP = "lock_screen_custom_clock_margin_top"
    const val SIZE = "lock_screen_custom_clock_size_scale"
    const val AOD_ANIM = "lock_screen_custom_clock_aod_anim"
    const val ALBUM_ART_COLOR = "lock_screen_custom_clock_album_art_color"
    const val WOBBLE_ON_CHARGE = "lock_screen_custom_clock_wobble_on_charge"
    const val MARGIN_START = "lock_screen_custom_clock_margin_start"
    const val GRADIENT_ENABLED = "lock_screen_custom_clock_gradient_enabled"
    const val GRADIENT_COLOR_START = "lock_screen_custom_clock_gradient_color_start"
    const val GRADIENT_COLOR_END = "lock_screen_custom_clock_gradient_color_end"
    const val GRADIENT_ANCHOR_Y = "lock_screen_custom_clock_gradient_anchor_y"
    const val GRADIENT_RADIUS = "lock_screen_custom_clock_gradient_radius"
}
