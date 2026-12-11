/*
 * Copyright (C) 2025-2026 AxionOS Project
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

package com.android.systemui.lockscreen

import android.app.Activity
import android.appwidget.AppWidgetHost
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProviderInfo
import android.content.Intent
import android.os.Bundle
import android.os.UserHandle
import android.provider.Settings
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject

/**
 * Allocates a keyguard widget id with the SystemUI AppWidgetHost and delegates provider
 * selection to the platform AppWidgetPickActivity. The picker binds the id; this activity then
 * appends it to the controller's config and finishes with RESULT_OK.
 */
class KeyguardWidgetConfigActivity : Activity() {
    private val host by lazy { AppWidgetHost(this, KeyguardAppWidgetHost.HOST_ID) }
    private var widgetId = AppWidgetManager.INVALID_APPWIDGET_ID

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState != null) {
            widgetId = savedInstanceState.getInt(STATE_WIDGET_ID, AppWidgetManager.INVALID_APPWIDGET_ID)
            return
        }
        widgetId = host.allocateAppWidgetId()
        val picker = Intent(AppWidgetManager.ACTION_APPWIDGET_PICK).apply {
            putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, widgetId)
            putExtra(
                AppWidgetManager.OPTION_APPWIDGET_HOST_CATEGORY,
                AppWidgetProviderInfo.WIDGET_CATEGORY_KEYGUARD,
            )
        }
        startActivityForResult(picker, REQUEST_PICK)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt(STATE_WIDGET_ID, widgetId)
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQUEST_PICK) return
        if (resultCode == RESULT_OK && widgetId != AppWidgetManager.INVALID_APPWIDGET_ID) {
            saveWidget()
            setResult(RESULT_OK, Intent().putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, widgetId))
        } else {
            deleteWidget()
            setResult(RESULT_CANCELED)
        }
        finish()
    }

    private fun saveWidget() {
        val provider = AppWidgetManager.getInstance(this)
            .getAppWidgetInfo(widgetId)?.provider
        if (provider == null) {
            Log.w(TAG, "Picker returned no provider for widget $widgetId")
            deleteWidget()
            setResult(RESULT_CANCELED)
            return
        }
        val current = Settings.System.getStringForUser(
            contentResolver,
            KeyguardWidgetHostController.SETTING_CONFIG,
            UserHandle.USER_CURRENT,
        ).orEmpty()
        val entries = runCatching { JSONArray(current.ifBlank { "[]" }) }
            .getOrDefault(JSONArray())
        entries.put(
            JSONObject().apply {
                put("appWidgetId", widgetId)
                put("provider", provider.flattenToString())
                put("cellX", 0)
                put("cellY", 0)
                put("spanX", 2)
                put("spanY", 1)
            },
        )
        Settings.System.putStringForUser(
            contentResolver,
            KeyguardWidgetHostController.SETTING_CONFIG,
            entries.toString(),
            UserHandle.USER_CURRENT,
        )
        Settings.System.putIntForUser(
            contentResolver,
            KeyguardWidgetHostController.SETTING_ENABLED,
            1,
            UserHandle.USER_CURRENT,
        )
    }

    private fun deleteWidget() {
        if (widgetId == AppWidgetManager.INVALID_APPWIDGET_ID) return
        runCatching { host.deleteAppWidgetId(widgetId) }
        widgetId = AppWidgetManager.INVALID_APPWIDGET_ID
    }

    companion object {
        private const val TAG = "KgWidgetConfig"
        private const val REQUEST_PICK = 1
        private const val STATE_WIDGET_ID = "state_widget_id"
    }
}
