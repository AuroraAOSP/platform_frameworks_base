// SPDX-License-Identifier: Apache-2.0
package com.android.systemui.lockscreen

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.database.ContentObserver
import android.os.Handler
import android.os.Looper
import android.os.UserHandle
import android.provider.Settings
import android.util.Log
import com.android.systemui.CoreStartable
import com.android.systemui.broadcast.BroadcastDispatcher
import com.android.systemui.dagger.SysUISingleton
import com.android.systemui.prism.PrismClockReturnFlight
import com.android.systemui.prism.PrismFluidClockConfig
import com.android.systemui.prism.PrismGlassConfig
import com.android.systemui.prism.PrismGlassSupport
import java.io.File
import javax.inject.Inject
import org.json.JSONObject

/**
 * Hot-reloads the Prism liquid-glass optics and ColorOS-style fluid clock parameters when
 * `THEME_CHANGED` is broadcast, records the Launcher home-clock rectangle published through
 * `CLOCK_SNAPSHOT`, and handles StatusBar clock anti-ghosting hide/restore requests from Launcher3.
 */
@SysUISingleton
class PrismGlassStartable @Inject constructor(
    private val context: Context,
    private val broadcastDispatcher: BroadcastDispatcher,
) : CoreStartable {
    private val controlReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                ACTION_SET_PRISM_GLASS -> {
                    val json = intent.getStringExtra(EXTRA_GLASS_JSON) ?: return
                    writeGlassJson(json)
                }
                ACTION_SET_CLOCK_GLASS -> {
                    val enabled = intent.getBooleanExtra(EXTRA_ENABLED, true)
                    Settings.Secure.putIntForUser(
                        context?.contentResolver ?: return,
                        "lock_screen_clock_liquid_glass",
                        if (enabled) 1 else 0,
                        UserHandle.USER_CURRENT,
                    )
                    PrismGlassSupport.refreshClockGlass()
                }
            }
        }
    }

    private fun writeGlassJson(raw: String) {
        runCatching {
            JSONObject(raw)
            Settings.Secure.putStringForUser(
                context.contentResolver,
                PrismGlassConfig.SECURE_KEY,
                raw,
                UserHandle.USER_CURRENT,
            )
            val file = File("/data/system/prism/active/glass.json")
            runCatching {
                file.parentFile?.mkdirs()
                val tmp = File(file.parentFile, ".glass.json.tmp")
                tmp.writeText(raw)
                tmp.setReadable(true, false)
                if (!tmp.renameTo(file)) {
                    file.writeText(raw)
                    tmp.delete()
                }
            }
            PrismGlassConfig.reload()
            PrismFluidClockConfig.reload()
            Log.i(TAG, "glass config updated via control broadcast")
        }.onFailure { Log.w(TAG, "failed to write glass config", it) }
    }

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                ACTION_CLOCK_SNAPSHOT -> {
                    PrismClockReturnFlight.recordSnapshot(
                        intent.getIntExtra(PrismClockReturnFlight.EXTRA_LEFT, 0),
                        intent.getIntExtra(PrismClockReturnFlight.EXTRA_TOP, 0),
                        intent.getIntExtra(PrismClockReturnFlight.EXTRA_RIGHT, 0),
                        intent.getIntExtra(PrismClockReturnFlight.EXTRA_BOTTOM, 0),
                    )
                    PrismClockReturnFlight.broadcastStatusBarClockSnapshot(force = false)
                }
                ACTION_SET_STATUSBAR_CLOCK_HIDDEN -> {
                    val hidden = intent.getBooleanExtra(PrismClockReturnFlight.EXTRA_HIDDEN, false)
                    val fadeInMs = intent.getLongExtra(PrismClockReturnFlight.EXTRA_FADE_IN_MS, 0L)
                    PrismClockReturnFlight.setStatusBarClockFlightHidden(hidden, fadeInMs)
                }
                else -> {
                    PrismGlassConfig.reload()
                    PrismFluidClockConfig.reload()
                    PrismClockReturnFlight.broadcastStatusBarClockSnapshot(force = true)
                }
            }
        }
    }

    override fun start() {
        PrismGlassConfig.appContext = context
        PrismGlassConfig.reload()
        PrismClockReturnFlight.init(context)
        broadcastDispatcher.registerReceiver(
            receiver = receiver,
            filter = IntentFilter(ACTION_THEME_CHANGED).apply {
                addAction(ACTION_CLOCK_SNAPSHOT)
                addAction(ACTION_SET_STATUSBAR_CLOCK_HIDDEN)
            },
            user = UserHandle.ALL,
            flags = Context.RECEIVER_EXPORTED,
        )
        context.registerReceiver(
            controlReceiver,
            IntentFilter().apply {
                addAction(ACTION_SET_PRISM_GLASS)
                addAction(ACTION_SET_CLOCK_GLASS)
            },
            Manifest.permission.WRITE_SECURE_SETTINGS,
            null,
            Context.RECEIVER_EXPORTED,
        )
        val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean) {
                PrismGlassConfig.reload()
                PrismFluidClockConfig.reload()
                PrismGlassSupport.refreshClockGlass()
            }
        }
        runCatching {
            context.contentResolver.registerContentObserver(
                Settings.Secure.getUriFor("lock_screen_clock_liquid_glass"),
                false,
                observer,
                UserHandle.USER_ALL,
            )
            context.contentResolver.registerContentObserver(
                Settings.Secure.getUriFor(PrismGlassConfig.SECURE_KEY),
                false,
                observer,
                UserHandle.USER_ALL,
            )
        }
    }

    companion object {
        private const val TAG = "PrismGlassStartable"
        private const val ACTION_THEME_CHANGED = "org.prismengine.action.THEME_CHANGED"
        private const val ACTION_CLOCK_SNAPSHOT = PrismClockReturnFlight.ACTION_CLOCK_SNAPSHOT
        private const val ACTION_SET_STATUSBAR_CLOCK_HIDDEN =
            PrismClockReturnFlight.ACTION_SET_STATUSBAR_CLOCK_HIDDEN
        private const val ACTION_SET_PRISM_GLASS = "org.auroraaosp.action.SET_PRISM_GLASS"
        private const val ACTION_SET_CLOCK_GLASS = "org.auroraaosp.action.SET_CLOCK_GLASS"
        private const val EXTRA_GLASS_JSON = "json"
        private const val EXTRA_ENABLED = "enabled"
    }
}
