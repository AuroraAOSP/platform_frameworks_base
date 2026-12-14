/*
 * Copyright (C) 2026 AuroraAOSP / Prism Engine
 * Licensed under the Apache License, Version 2.0
 */
package com.android.systemui.prism.windowing

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.graphics.Rect
import android.media.MediaMetadata
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.net.Uri
import android.util.Log
import com.aurora.prism.windowing.IPrismWindowingHost
import com.aurora.prism.windowing.PrismDropPayload
import com.aurora.prism.windowing.PrismMediaState
import com.aurora.prism.windowing.PrismNavState
import com.aurora.prism.windowing.PrismTaskSlotInfo
import java.util.concurrent.CopyOnWriteArrayList

class PrismWindowingHostBridge(
    private val context: Context,
    private val slotManager: PrismTaskSlotManager,
    private val onCornerConfigChanged: (Boolean, Boolean, Int, Float) -> Unit,
    private val onBackgroundChanged: (String, Boolean, Float) -> Unit,
    private val onExitWorkspace: () -> Unit
) : IPrismWindowingHost.Stub() {

    private val prefs: SharedPreferences = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val recentClips = CopyOnWriteArrayList<String>()
    private val clipboardManager: ClipboardManager? = context.getSystemService(ClipboardManager::class.java)
    private val clipListener = ClipboardManager.OnPrimaryClipChangedListener {
        val text = clipboardManager?.primaryClip?.getItemAt(0)?.coerceToText(context)?.toString()?.trim()
        if (!text.isNullOrEmpty()) {
            recentClips.remove(text)
            recentClips.add(0, text)
            while (recentClips.size > MAX_RECENT_CLIPS) recentClips.removeAt(recentClips.lastIndex)
        }
    }
    @Volatile private var latestNavState: PrismNavState = PrismNavState.INACTIVE

    init {
        runCatching { clipboardManager?.addPrimaryClipChangedListener(clipListener) }
    }

    fun release() {
        runCatching { clipboardManager?.removePrimaryClipChangedListener(clipListener) }
    }

    fun updateNavigationState(navState: PrismNavState) { latestNavState = navState }

    override fun getProtocolVersion(): Int = PrismWindowingConfig.PROTOCOL_VERSION
    override fun createTaskSlot(role: Int, boundsPx: Rect, cornerRadiusPx: Float): String? =
        slotManager.createSlot(role, boundsPx, cornerRadiusPx)
    override fun launchAppInSlot(slotId: String, packageName: String, className: String): Boolean =
        slotManager.launchAppInSlot(slotId, packageName, className)
    override fun launchIntentInSlot(slotId: String, intent: Intent): Boolean =
        slotManager.launchIntentInSlot(slotId, intent)
    override fun updateSlotLayout(
        slotId: String, boundsPx: Rect, zOrder: Int, cornerRadiusPx: Float, alpha: Float, visible: Boolean
    ): Boolean = slotManager.updateSlotLayout(slotId, boundsPx, zOrder, cornerRadiusPx, alpha, visible)
    override fun swapSlots(slotIdA: String, slotIdB: String, durationMs: Int): Boolean =
        slotManager.swapSlots(slotIdA, slotIdB, durationMs)
    override fun focusSlot(slotId: String): Boolean = slotManager.focusSlot(slotId)
    override fun promoteSlotToFullscreen(slotId: String): Boolean = slotManager.promoteSlotToFullscreen(slotId)
    override fun closeSlot(slotId: String): Boolean = slotManager.closeSlot(slotId)
    override fun getActiveSlots(): List<PrismTaskSlotInfo> = slotManager.getActiveSlots()

    override fun getInstalledLaunchers(): List<String> {
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
        return context.packageManager.queryIntentActivities(intent, 0)
            .mapNotNull { it.activityInfo?.packageName }.distinct()
    }

    override fun setEmbeddedHomeLauncher(packageName: String): Boolean {
        if (packageName !in getInstalledLaunchers()) return false
        prefs.edit().putString(KEY_EMBEDDED_HOME_PKG, packageName).apply()
        return true
    }

    override fun showEmbeddedHomeInSlot(slotId: String): Boolean {
        val chosen = prefs.getString(KEY_EMBEDDED_HOME_PKG, null) ?: getInstalledLaunchers().firstOrNull() ?: return false
        val homeIntent = Intent(Intent.ACTION_MAIN).apply {
            addCategory(Intent.CATEGORY_HOME); `package` = chosen; addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return slotManager.launchIntentInSlot(slotId, homeIntent)
    }

    override fun getMediaState(): PrismMediaState = runCatching {
        val msm = context.getSystemService(MediaSessionManager::class.java)
        val c = msm?.getActiveSessions(null)?.firstOrNull() ?: return PrismMediaState.EMPTY
        val meta = c.metadata; val pb = c.playbackState
        PrismMediaState(
            meta?.getString(MediaMetadata.METADATA_KEY_TITLE).orEmpty(),
            meta?.getString(MediaMetadata.METADATA_KEY_ARTIST).orEmpty(),
            c.packageName.orEmpty(),
            pb?.state == PlaybackState.STATE_PLAYING,
            pb?.position ?: 0L,
            meta?.getLong(MediaMetadata.METADATA_KEY_DURATION) ?: 0L,
            true
        )
    }.getOrElse { PrismMediaState.EMPTY }

    override fun sendMediaAction(action: String): Boolean = runCatching {
        val msm = context.getSystemService(MediaSessionManager::class.java)
        val c = msm?.getActiveSessions(null)?.firstOrNull() ?: return false
        when (action) {
            "play_pause" -> {
                if (c.playbackState?.state == PlaybackState.STATE_PLAYING) c.transportControls.pause()
                else c.transportControls.play()
                true
            }
            "next" -> { c.transportControls.skipToNext(); true }
            "previous" -> { c.transportControls.skipToPrevious(); true }
            "open_app" -> { c.sessionActivity?.send(); true }
            else -> false
        }
    }.getOrDefault(false)

    override fun getNavigationState(): PrismNavState = latestNavState

    override fun dispatchCrossAppShare(targetSlotId: String, payload: PrismDropPayload): Boolean {
        val targetSlot = slotManager.getSlot(targetSlotId) ?: return false
        if (targetSlot.packageName.isEmpty()) return false
        val shareIntent = Intent(Intent.ACTION_SEND).apply {
            type = payload.mimeType.ifEmpty { "text/plain" }
            `package` = targetSlot.packageName
            if (payload.text.isNotEmpty()) putExtra(Intent.EXTRA_TEXT, payload.text)
            if (payload.uriString.isNotEmpty()) {
                runCatching {
                    val uri = Uri.parse(payload.uriString)
                    putExtra(Intent.EXTRA_STREAM, uri)
                    clipData = ClipData.newRawUri("prism_drop", uri)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
            }
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return slotManager.launchIntentInSlot(targetSlotId, shareIntent)
    }

    override fun getRecentClipboardItems(maxCount: Int): List<String> =
        recentClips.take(maxCount.coerceIn(1, MAX_RECENT_CLIPS))

    override fun setCornerTriggerConfig(
        leftTopEnabled: Boolean, rightTopEnabled: Boolean, triggerSizeDp: Int, sensitivity: Float
    ): Boolean { onCornerConfigChanged(leftTopEnabled, rightTopEnabled, triggerSizeDp, sensitivity); return true }

    override fun setWorkspaceBackground(colorHex: String, syncSystemWallpaper: Boolean, blurRadiusDp: Float): Boolean {
        onBackgroundChanged(colorHex, syncSystemWallpaper, blurRadiusDp.coerceIn(0f, 64f)); return true
    }

    override fun exitWorkspaceMode(): Boolean { onExitWorkspace(); return true }

    override fun getThemeSetting(key: String, defaultValue: String): String =
        if (key.isBlank()) defaultValue else prefs.getString("kv_$key", defaultValue) ?: defaultValue

    override fun putThemeSetting(key: String, value: String): Boolean {
        if (key.isBlank() || value.length > PrismWindowingConfig.MAX_KV_VALUE_CHARS) {
            Log.w(TAG, "Rejected KV write for key=$key len=${value.length}"); return false
        }
        prefs.edit().putString("kv_$key", value).apply(); return true
    }

    companion object {
        private const val TAG = "PrismWindowingHostBridge"
        private const val PREFS_NAME = "prism_windowing_host_kv"
        private const val KEY_EMBEDDED_HOME_PKG = "embedded_home_launcher_pkg"
        private const val MAX_RECENT_CLIPS = 12
    }
}
