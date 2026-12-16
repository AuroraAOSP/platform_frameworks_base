// SPDX-License-Identifier: Apache-2.0
package com.android.systemui.aurora.lockscreen

import android.content.ContentResolver
import android.content.Context
import android.database.ContentObserver
import android.os.Handler
import android.os.Looper
import android.os.UserHandle
import android.provider.Settings

/**
 * Self-contained SystemUI mirror of `org.prismengine.lockscreen.AuroraLockscreenContract`.
 *
 * Kept inside `com.android.systemui.aurora.lockscreen` so SystemUI has zero compile-time
 * dependency on `vendor/auroraos/prism-engine` and can be dropped cleanly onto VoltageOS 17
 * or any AOSP 17 base.
 */
object AuroraLockscreenKeys {
    const val ACTION_LOCKSCREEN_STUDIO = "org.auroraaosp.action.LOCKSCREEN_STUDIO"

    const val KEY_LONG_PRESS_EDIT = "aurora_ls_long_press_edit"
    const val KEY_WIDGETS_ENABLED = "aurora_ls_widgets_enabled"
    const val KEY_WIDGETS_SLOTS = "aurora_ls_widgets_slots"
    const val KEY_WIDGETS_STYLE = "aurora_ls_widgets_style"
    const val KEY_SHORTCUT_LEFT = "aurora_ls_shortcut_left"
    const val KEY_SHORTCUT_RIGHT = "aurora_ls_shortcut_right"
    const val KEY_EDGE_LIGHT_ENABLED = "aurora_ls_edge_light_enabled"
    const val KEY_EDGE_LIGHT_STYLE = "aurora_ls_edge_light_style"
    const val KEY_EDGE_LIGHT_COLOR_MODE = "aurora_ls_edge_light_color_mode"
    const val KEY_EDGE_LIGHT_CUSTOM_COLOR = "aurora_ls_edge_light_custom_color"

    const val DEFAULT_WIDGETS_SLOTS = "weather,battery,media,torch"
    const val DEFAULT_WIDGETS_STYLE = "glass_capsule"
    const val DEFAULT_SHORTCUT_LEFT = "flashlight"
    const val DEFAULT_SHORTCUT_RIGHT = "camera"
    const val DEFAULT_EDGE_LIGHT_STYLE = "pulse"
    const val DEFAULT_EDGE_LIGHT_COLOR_MODE = "prism_token"
    const val DEFAULT_EDGE_LIGHT_CUSTOM_COLOR = 0xFF64B5F6.toInt()

    val ALL_KEYS = listOf(
        KEY_LONG_PRESS_EDIT,
        KEY_WIDGETS_ENABLED,
        KEY_WIDGETS_SLOTS,
        KEY_WIDGETS_STYLE,
        KEY_SHORTCUT_LEFT,
        KEY_SHORTCUT_RIGHT,
        KEY_EDGE_LIGHT_ENABLED,
        KEY_EDGE_LIGHT_STYLE,
        KEY_EDGE_LIGHT_COLOR_MODE,
        KEY_EDGE_LIGHT_CUSTOM_COLOR,
    )
}

data class AuroraLockscreenConfig(
    val longPressEdit: Boolean = true,
    val widgetsEnabled: Boolean = true,
    val widgetSlots: List<String> = listOf("weather", "battery", "media", "torch"),
    val widgetsStyle: String = AuroraLockscreenKeys.DEFAULT_WIDGETS_STYLE,
    val shortcutLeft: String = AuroraLockscreenKeys.DEFAULT_SHORTCUT_LEFT,
    val shortcutRight: String = AuroraLockscreenKeys.DEFAULT_SHORTCUT_RIGHT,
    val edgeLightEnabled: Boolean = true,
    val edgeLightStyle: String = AuroraLockscreenKeys.DEFAULT_EDGE_LIGHT_STYLE,
    val edgeLightColorMode: String = AuroraLockscreenKeys.DEFAULT_EDGE_LIGHT_COLOR_MODE,
    val edgeLightCustomColor: Int = AuroraLockscreenKeys.DEFAULT_EDGE_LIGHT_CUSTOM_COLOR,
) {
    companion object {
        fun read(context: Context, userId: Int): AuroraLockscreenConfig {
            val cr = context.contentResolver
            val rawSlots = readString(cr, AuroraLockscreenKeys.KEY_WIDGETS_SLOTS, AuroraLockscreenKeys.DEFAULT_WIDGETS_SLOTS, userId)
            val parsedSlots = rawSlots.split(',')
                .map { it.trim().lowercase() }
                .filter { it.isNotEmpty() }
                .take(4)
                .ifEmpty { AuroraLockscreenKeys.DEFAULT_WIDGETS_SLOTS.split(',') }
            return AuroraLockscreenConfig(
                longPressEdit = readBool(cr, AuroraLockscreenKeys.KEY_LONG_PRESS_EDIT, true, userId),
                widgetsEnabled = readBool(cr, AuroraLockscreenKeys.KEY_WIDGETS_ENABLED, true, userId),
                widgetSlots = parsedSlots,
                widgetsStyle = readString(cr, AuroraLockscreenKeys.KEY_WIDGETS_STYLE, AuroraLockscreenKeys.DEFAULT_WIDGETS_STYLE, userId),
                shortcutLeft = readString(cr, AuroraLockscreenKeys.KEY_SHORTCUT_LEFT, AuroraLockscreenKeys.DEFAULT_SHORTCUT_LEFT, userId),
                shortcutRight = readString(cr, AuroraLockscreenKeys.KEY_SHORTCUT_RIGHT, AuroraLockscreenKeys.DEFAULT_SHORTCUT_RIGHT, userId),
                edgeLightEnabled = readBool(cr, AuroraLockscreenKeys.KEY_EDGE_LIGHT_ENABLED, true, userId),
                edgeLightStyle = readString(cr, AuroraLockscreenKeys.KEY_EDGE_LIGHT_STYLE, AuroraLockscreenKeys.DEFAULT_EDGE_LIGHT_STYLE, userId),
                edgeLightColorMode = readString(cr, AuroraLockscreenKeys.KEY_EDGE_LIGHT_COLOR_MODE, AuroraLockscreenKeys.DEFAULT_EDGE_LIGHT_COLOR_MODE, userId),
                edgeLightCustomColor = readInt(cr, AuroraLockscreenKeys.KEY_EDGE_LIGHT_CUSTOM_COLOR, AuroraLockscreenKeys.DEFAULT_EDGE_LIGHT_CUSTOM_COLOR, userId),
            )
        }

        private fun readBool(cr: ContentResolver, key: String, default: Boolean, userId: Int): Boolean =
            runCatching {
                Settings.Secure.getIntForUser(cr, key, if (default) 1 else 0, userId) != 0
            }.getOrDefault(default)

        private fun readInt(cr: ContentResolver, key: String, default: Int, userId: Int): Int =
            runCatching {
                Settings.Secure.getIntForUser(cr, key, default, userId)
            }.getOrDefault(default)

        private fun readString(cr: ContentResolver, key: String, default: String, userId: Int): String =
            runCatching {
                Settings.Secure.getStringForUser(cr, key, userId)?.takeIf { it.isNotBlank() } ?: default
            }.getOrDefault(default)
    }
}

/**
 * Lifecycle-safe [ContentObserver] wrapper for `aurora_ls_*` secure settings.
 */
internal class AuroraLockscreenSettingsObserver(
    private val context: Context,
    private val onChanged: () -> Unit,
) {
    private var registered = false
    private val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
        override fun onChange(selfChange: Boolean) {
            onChanged()
        }
    }

    fun register() {
        if (registered) return
        val cr = context.contentResolver
        AuroraLockscreenKeys.ALL_KEYS.forEach { key ->
            runCatching {
                cr.registerContentObserver(
                    Settings.Secure.getUriFor(key),
                    false,
                    observer,
                    UserHandle.USER_ALL,
                )
            }
        }
        registered = true
    }

    fun unregister() {
        if (!registered) return
        registered = false
        runCatching { context.contentResolver.unregisterContentObserver(observer) }
    }
}
