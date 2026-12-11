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

package com.android.internal.util;

import android.content.ContentResolver;
import android.content.Context;
import android.os.SystemProperties;
import android.provider.Settings;

import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;

/**
 * Per-target hide for the installed application list. The secure setting holds a
 * comma-separated package list; listed packages are filtered out of package queries
 * for non-exempt callers (system, root, shell, default home and the caller itself
 * are exempt).
 *
 * <p>Logic aligned with Neoteric OS {@code HideAppListUtils}; package renamed to
 * {@code com.android.internal.util} to match the existing Aurora port of
 * {@link HideDeveloperStatusUtils}.
 *
 * @hide
 */
public final class HideAppListUtils {
    private HideAppListUtils() {
    }

    public static boolean shouldHideAppList(Context context, String packageName) {
        if (context == null) {
            return false;
        }
        return shouldHideAppList(context.getContentResolver(), packageName);
    }

    public static boolean shouldHideAppList(ContentResolver cr, String packageName) {
        if (cr == null || packageName == null) {
            return false;
        }
        if (!SystemProperties.getBoolean("sys.boot_completed", false)) {
            return false;
        }
        final Set<String> apps = getApps(cr);
        return !apps.isEmpty() && apps.contains(packageName);
    }

    public static Set<String> getApps(Context context) {
        return context == null ? new HashSet<>() : getApps(context.getContentResolver());
    }

    public static Set<String> getApps(ContentResolver cr) {
        if (cr == null) {
            return new HashSet<>();
        }
        String apps;
        try {
            apps = Settings.Secure.getString(cr, Settings.Secure.HIDE_APPLIST);
        } catch (IllegalStateException e) {
            return new HashSet<>();
        }
        if (apps != null && !apps.isEmpty() && !apps.equals(",")) {
            return new HashSet<>(Arrays.asList(apps.split(",")));
        }
        return new HashSet<>();
    }
}
