/*
 * Copyright (C) 2026 VoltageOS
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

import android.content.Context;
import android.os.Build;
import android.provider.Settings;
import android.text.TextUtils;
import android.util.Log;

import org.json.JSONObject;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;

import sun.misc.Unsafe;

/**
 * VoltageOS-compatible per-app Build / Build.VERSION spoofing helper invoked
 * from {@link PropImitationHooks#setProps(Context)}.
 *
 * <p>Reads {@code Settings.Secure.getString(cr, "aurora_app_spoof_config")}
 * with schema:
 * <pre>
 * {
 *   "enabled": true,
 *   "games": {
 *     "com.example.game": { "MODEL": "ASUS_AI2401_A", "MANUFACTURER": "asus" }
 *   }
 * }
 * </pre>
 *
 * @hide
 */
public final class AuroraAppSpoofHelper {
    private static final String TAG = "AuroraAppSpoof";
    public static final String SETTING_KEY = "aurora_app_spoof_config";

    private AuroraAppSpoofHelper() {}

    public static boolean isPhotosSpoofEnabled(Context context) {
        return readBooleanFlag(context, "photos_spoof", true);
    }

    public static boolean isNetflixSpoofEnabled(Context context) {
        return readBooleanFlag(context, "netflix_spoof", true);
    }

    private static boolean readBooleanFlag(Context context, String key, boolean defaultValue) {
        if (context == null) {
            return defaultValue;
        }
        try {
            String raw = Settings.Secure.getString(context.getContentResolver(), SETTING_KEY);
            if (TextUtils.isEmpty(raw)) {
                return defaultValue;
            }
            JSONObject root = new JSONObject(raw);
            return root.optBoolean(key, defaultValue);
        } catch (Throwable t) {
            return defaultValue;
        }
    }

    public static boolean applyForPackage(Context context, String packageName) {
        if (context == null || TextUtils.isEmpty(packageName)) {
            return false;
        }
        String raw;
        try {
            raw = Settings.Secure.getString(context.getContentResolver(), SETTING_KEY);
        } catch (Throwable t) {
            return false;
        }
        if (TextUtils.isEmpty(raw)) {
            return false;
        }
        try {
            JSONObject root = new JSONObject(raw);
            if (!root.optBoolean("enabled", false)) {
                return false;
            }
            JSONObject apps = root.optJSONObject("games");
            if (apps == null) {
                apps = root.optJSONObject("apps");
            }
            if (apps == null || !apps.has(packageName)) {
                return false;
            }
            JSONObject entry = apps.optJSONObject(packageName);
            if (entry == null) {
                return false;
            }
            if (entry.has("props") && entry.optJSONObject("props") != null) {
                entry = entry.optJSONObject("props");
            }
            Map<String, String> props = new LinkedHashMap<>();
            Iterator<String> keys = entry.keys();
            while (keys.hasNext()) {
                String k = keys.next();
                if (k == null || k.contains(".") || entry.isNull(k)) {
                    continue;
                }
                String v = entry.optString(k, "").trim();
                if (!v.isEmpty()) {
                    props.put(k, v);
                }
            }
            if (props.isEmpty()) {
                return false;
            }
            for (Map.Entry<String, String> kv : props.entrySet()) {
                setBuildField(kv.getKey(), kv.getValue());
            }
            return true;
        } catch (Throwable t) {
            Log.w(TAG, "Failed to apply per-app spoof for " + packageName, t);
            return false;
        }
    }

    private static Field resolveField(String key) throws NoSuchFieldException {
        String fieldName = key;
        if (fieldName.startsWith("Build.")) {
            fieldName = fieldName.substring("Build.".length());
        }
        if (fieldName.startsWith("VERSION.")) {
            String vk = fieldName.substring("VERSION.".length());
            if ("FIRST_API_LEVEL".equals(vk)) vk = "DEVICE_INITIAL_SDK_INT";
            return Build.VERSION.class.getDeclaredField(vk);
        }
        if ("FIRST_API_LEVEL".equals(fieldName)) {
            return Build.VERSION.class.getDeclaredField("DEVICE_INITIAL_SDK_INT");
        }
        try {
            return Build.class.getDeclaredField(fieldName);
        } catch (NoSuchFieldException e) {
            return Build.VERSION.class.getDeclaredField(fieldName);
        }
    }

    private static void setBuildField(String key, String value) {
        try {
            Field field = resolveField(key);
            if (!Modifier.isStatic(field.getModifiers())) {
                return;
            }
            Class<?> type = field.getType();
            Object parsed;
            if (type == String.class) {
                parsed = value;
            } else if (type == Integer.TYPE) {
                parsed = Integer.parseInt(value);
            } else if (type == Long.TYPE) {
                parsed = Long.parseLong(value);
            } else if (type == Boolean.TYPE) {
                parsed = Boolean.parseBoolean(value);
            } else {
                return;
            }
            if (!writeStaticUnsafe(field, parsed)) {
                field.setAccessible(true);
                try {
                    field.set(null, parsed);
                } finally {
                    field.setAccessible(false);
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "Skip per-app Build field " + key, t);
        }
    }

    private static boolean writeStaticUnsafe(Field field, Object value) {
        try {
            Unsafe unsafe = Unsafe.getUnsafe();
            Method getOffset = Field.class.getMethod("getOffset");
            Class<?> owner = field.getDeclaringClass();
            Class.forName(owner.getName(), true, owner.getClassLoader());
            long offset = ((Integer) getOffset.invoke(field)).longValue();
            Class<?> type = field.getType();
            if (type == Integer.TYPE) {
                Unsafe.class.getMethod("putIntVolatile", Object.class, long.class, int.class)
                        .invoke(unsafe, owner, offset, (Integer) value);
            } else if (type == Long.TYPE) {
                Unsafe.class.getMethod("putLongVolatile", Object.class, long.class, long.class)
                        .invoke(unsafe, owner, offset, (Long) value);
            } else if (type == Boolean.TYPE) {
                unsafe.putBoolean(owner, offset, (Boolean) value);
                Unsafe.class.getMethod("fullFence").invoke(unsafe);
            } else {
                Unsafe.class.getMethod("putObjectVolatile", Object.class, long.class, Object.class)
                        .invoke(unsafe, owner, offset, value);
            }
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }
}
