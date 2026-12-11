/*
 * Copyright (C) 2026 The AuroraAOSP Project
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

package com.android.systemui.aurora.keymapper

import android.app.StatusBarManager
import android.content.Context
import android.content.pm.LauncherApps
import android.media.AudioManager
import android.os.Handler
import android.os.Process
import android.util.Log
import android.view.WindowManager
import android.widget.Toast
import com.android.internal.util.ScreenshotHelper
import com.android.systemui.qs.QSHost
import dagger.Lazy

/**
 * Executes SystemUI-hosted keymapper actions delegated from `system_server`:
 * - Any QS tile toggle (built-in or 3rd-party `custom(pkg/cls)` TileService)
 * - App Shortcuts (`LauncherApps.startShortcut`)
 * - Full / partial screenshot (`ScreenshotHelper`)
 * - Shade / Quick Settings expansion (`StatusBarManager`)
 * - 3-state Alert Slider toast feedback
 */
class AuroraKeyActionExecutor(
    private val context: Context,
    private val mainHandler: Handler,
    private val qsHostLazy: Lazy<QSHost>,
) {
    private val screenshotHelper = ScreenshotHelper(context)

    fun execute(actionType: String, actionArg: String) {
        mainHandler.post {
            runCatching {
                when (actionType) {
                    "qs_tile" -> toggleQsTile(actionArg)
                    "shortcut" -> launchAppShortcut(actionArg)
                    "screenshot" -> screenshotHelper.takeScreenshot(
                        WindowManager.ScreenshotSource.SCREENSHOT_KEY_OTHER,
                        mainHandler,
                        null,
                    )
                    "screenshot_partial" -> screenshotHelper.takeScreenshot(
                        WindowManager.ScreenshotSource.SCREENSHOT_KEY_OTHER,
                        mainHandler,
                        null,
                    )
                    "expand_notifications" -> {
                        context.getSystemService(StatusBarManager::class.java)
                            ?.expandNotificationsPanel()
                    }
                    "expand_qs" -> {
                        context.getSystemService(StatusBarManager::class.java)
                            ?.expandSettingsPanel(null)
                    }
                    "ringer_banner" -> showRingerToast(actionArg.toIntOrNull())
                    else -> Log.d(TAG, "Unhandled SystemUI action: $actionType")
                }
            }.onFailure {
                Log.w(TAG, "SystemUI key action failed: $actionType ($actionArg)", it)
            }
        }
    }

    private fun toggleQsTile(spec: String) {
        if (spec.isBlank()) return
        val host = qsHostLazy.get()
        val existing = host.tiles.firstOrNull { it.tileSpec == spec }
        if (existing != null) {
            existing.click(null)
            return
        }
        // If the tile isn't currently added to the user's QS grid, create a transient tile via
        // QSHost/QSFactory or notify user.
        Log.i(TAG, "QS tile '$spec' not active in QSHost; attempting spec match")
        val fallback = host.tiles.firstOrNull {
            it.tileSpec.equals(spec, ignoreCase = true) ||
                it.tileSpec.contains(spec, ignoreCase = true)
        }
        if (fallback != null) {
            fallback.click(null)
        } else {
            Toast.makeText(context, "QS Tile not active: $spec", Toast.LENGTH_SHORT).show()
        }
    }

    private fun launchAppShortcut(arg: String) {
        // Format: "packageName|shortcutId"
        val sep = arg.indexOf('|')
        if (sep <= 0 || sep >= arg.length - 1) return
        val pkg = arg.substring(0, sep)
        val shortcutId = arg.substring(sep + 1)
        val launcherApps = context.getSystemService(LauncherApps::class.java) ?: return
        launcherApps.startShortcut(pkg, shortcutId, null, null, Process.myUserHandle())
    }

    private fun showRingerToast(mode: Int?) {
        val label = when (mode) {
            AudioManager.RINGER_MODE_SILENT -> "Silent"
            AudioManager.RINGER_MODE_VIBRATE -> "Vibrate"
            AudioManager.RINGER_MODE_NORMAL -> "Ring"
            else -> return
        }
        Toast.makeText(context, label, Toast.LENGTH_SHORT).show()
    }

    companion object {
        private const val TAG = "AuroraKeyActionExecutor"
    }
}
