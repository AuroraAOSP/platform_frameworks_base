/*
 * Copyright (C) 2026 AuroraAOSP / Prism Engine
 * Licensed under the Apache License, Version 2.0
 */
package com.android.systemui.prism.windowing

import android.content.ComponentName
import android.content.Context
import android.provider.Settings
import java.io.File

object PrismWindowingConfig {
    const val SETTING_ENABLED = "prism.windowing.enabled"
    const val SETTING_GUEST_PKG = "prism.windowing.guest.pkg"
    const val SETTING_GUEST_SVC = "prism.windowing.guest.svc"

    const val ACTION_GUEST_SERVICE = "com.aurora.prism.windowing.ACTION_GUEST_SERVICE"
    const val SAFE_MODE_FLAG_PATH = "/data/system/prism/windowing_safe_mode.flag"

    const val PROTOCOL_VERSION = 1
    const val MAX_TASK_SLOTS = 8
    const val MAX_KV_VALUE_CHARS = 131_072
    const val MAX_CRASHES_BEFORE_FALLBACK = 3
    const val CRASH_WINDOW_MS = 60_000L
    const val BIND_TIMEOUT_MS = 3_000L

    fun isSafeModeActive(): Boolean = File(SAFE_MODE_FLAG_PATH).exists()

    fun isEnabled(context: Context): Boolean {
        if (isSafeModeActive()) return false
        return Settings.Secure.getInt(context.contentResolver, SETTING_ENABLED, 0) == 1
    }

    fun resolveGuestComponent(context: Context): ComponentName? {
        if (!isEnabled(context)) return null
        val pkg = Settings.Secure.getString(context.contentResolver, SETTING_GUEST_PKG)?.trim()
        val svc = Settings.Secure.getString(context.contentResolver, SETTING_GUEST_SVC)?.trim()
        if (pkg.isNullOrEmpty() || svc.isNullOrEmpty()) return null
        return ComponentName(pkg, svc)
    }
}
