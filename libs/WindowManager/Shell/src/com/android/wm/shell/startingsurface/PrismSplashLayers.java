/*
 * SPDX-FileCopyrightText: 2026 AuroraOS
 * SPDX-License-Identifier: Apache-2.0
 *
 * Ported from PixelMotionSuite (PoweredBySaintDiana) @ a44acb2.
 */
package com.android.wm.shell.startingsurface;

import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.ActivityInfo;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.drawable.BitmapDrawable;
import android.graphics.drawable.Drawable;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.SystemClock;
import android.provider.Settings;
import android.text.TextUtils;
import android.util.Log;

import androidx.annotation.Nullable;

import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.nio.charset.StandardCharsets;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * WM Shell receiver and Prism `system.motion.v1` (`splashLayers`) consumer for layered
 * app-icon splash screens. Only applies to standard system-icon splash windows and falls back
 * silently to stock behavior whenever disabled, expired, or unmatched.
 */
public final class PrismSplashLayers {
    private static final String TAG = "PrismSplashLayers";
    private static final String ACTION = "org.auroraos.prism.action.SPLASH_LAYERS_V1";
    private static final String PERMISSION =
            "android.permission.CONTROL_REMOTE_APP_TRANSITION_ANIMATIONS";
    private static final int SIZE = 144;
    private static final int MAX_ENTRIES = 8;

    private static final File SAFE_MODE_FLAG = new File("/data/system/prism/safe_mode.flag");
    private static final File GENERATION_FILE = new File("/data/system/prism/generation.txt");
    private static final String SECURE_MOTION_JSON = "aurora_prism_motion_json";
    private static final File MOTION_FILE = new File("/data/system/prism/active/motion.json");
    private static final File MOTION_FILE_ALT = new File("/data/system/prism/active/system/motion.json");
    private static volatile String sLastOverrideRaw = "";

    public static final class ResolvedLayer {
        public final int backgroundColor;
        @Nullable public final Drawable foregroundDrawable;
        public final float foregroundScale;

        ResolvedLayer(int backgroundColor, @Nullable Drawable foregroundDrawable,
                float foregroundScale) {
            this.backgroundColor = backgroundColor;
            this.foregroundDrawable = foregroundDrawable;
            this.foregroundScale = foregroundScale;
        }
    }

    private static final class Entry {
        final long stamp;
        final int background;
        final int[] foreground;

        Entry(long stamp, int background, int[] foreground) {
            this.stamp = stamp;
            this.background = background;
            this.foreground = foreground;
        }
    }

    private static final class Config {
        static final Config DEFAULT = new Config(true, "dominant", 0, false, 1.0f, 1200);
        final boolean enabled;
        final String backgroundMode;
        final int customBgColor;
        final boolean hasCustomBg;
        final float foregroundScale;
        final int lifetimeMs;

        Config(boolean enabled, String backgroundMode, int customBgColor, boolean hasCustomBg,
                float foregroundScale, int lifetimeMs) {
            this.enabled = enabled;
            this.backgroundMode = backgroundMode;
            this.customBgColor = customBgColor;
            this.hasCustomBg = hasCustomBg;
            this.foregroundScale = foregroundScale;
            this.lifetimeMs = lifetimeMs;
        }
    }

    private static final Map<String, Entry> ENTRIES = new LinkedHashMap<>();
    private static volatile boolean sRegistered;
    private static Handler sDelivery;
    private static volatile Config sConfig = Config.DEFAULT;
    private static volatile long sGeneration = Long.MIN_VALUE;
    private static volatile long sLastCheck = 0L;

    private PrismSplashLayers() {}

    public static void ensureRegistered(Context context) {
        if (sRegistered || context == null) return;
        synchronized (PrismSplashLayers.class) {
            if (sRegistered) return;
            try {
                Context appCtx = context.getApplicationContext();
                HandlerThread thread = new HandlerThread("PrismSplashLayers");
                thread.start();
                sDelivery = new Handler(thread.getLooper());
                appCtx.registerReceiver(new BroadcastReceiver() {
                    @Override
                    public void onReceive(Context unused, Intent intent) {
                        if (intent == null || !ACTION.equals(intent.getAction())) return;
                        String target = intent.getStringExtra("target");
                        long stamp = intent.getLongExtra("time", 0L);
                        int bg = intent.getIntExtra("background", 0);
                        int[] fg = intent.getIntArrayExtra("foreground");
                        if (target == null || stamp <= 0L || (bg >>> 24) != 255
                                || fg == null || fg.length != SIZE * SIZE) {
                            return;
                        }
                        synchronized (ENTRIES) {
                            pruneLocked(SystemClock.uptimeMillis(), readConfig().lifetimeMs);
                            ENTRIES.put(target, new Entry(stamp, bg, fg));
                            while (ENTRIES.size() > MAX_ENTRIES) {
                                Iterator<String> it = ENTRIES.keySet().iterator();
                                if (it.hasNext()) {
                                    it.next();
                                    it.remove();
                                }
                            }
                        }
                    }
                }, new IntentFilter(ACTION), PERMISSION, sDelivery, Context.RECEIVER_EXPORTED);
                sRegistered = true;
            } catch (Throwable error) {
                Log.w(TAG, "Failed to register splash layers receiver", error);
            }
        }
    }

    @Nullable
    public static ResolvedLayer take(Context context, @Nullable ActivityInfo ai) {
        if (context == null || ai == null) return null;
        ensureRegistered(context);
        Config cfg = readConfig(context);
        if (!cfg.enabled) return null;
        String key = new ComponentName(ai.packageName, ai.name).flattenToShortString();
        Entry entry;
        synchronized (ENTRIES) {
            pruneLocked(SystemClock.uptimeMillis(), cfg.lifetimeMs);
            entry = ENTRIES.remove(key);
        }
        if (entry == null) return null;
        int bgColor = entry.background;
        if ("custom".equals(cfg.backgroundMode) && cfg.hasCustomBg) {
            bgColor = cfg.customBgColor;
        }
        Bitmap bmp = Bitmap.createBitmap(entry.foreground, SIZE, SIZE, Bitmap.Config.ARGB_8888);
        Drawable fgDrawable = new BitmapDrawable(context.getResources(), bmp);
        return new ResolvedLayer(bgColor, fgDrawable, cfg.foregroundScale);
    }

    private static void pruneLocked(long now, int lifetimeMs) {
        Iterator<Map.Entry<String, Entry>> it = ENTRIES.entrySet().iterator();
        while (it.hasNext()) {
            Entry e = it.next().getValue();
            if (now < e.stamp || now - e.stamp > lifetimeMs) {
                it.remove();
            }
        }
    }

    private static Config readConfig(@Nullable Context context) {
        long now = SystemClock.uptimeMillis();
        if (sLastCheck != 0L && now - sLastCheck < 500L) return sConfig;
        sLastCheck = now;
        if (SAFE_MODE_FLAG.exists()) {
            sGeneration = Long.MIN_VALUE;
            sLastOverrideRaw = "";
            sConfig = Config.DEFAULT;
            return sConfig;
        }
        long gen = GENERATION_FILE.isFile() ? readLong(GENERATION_FILE) : Long.MIN_VALUE;
        String overrideRaw = "";
        if (context != null) {
            try {
                String r = Settings.Secure.getString(
                        context.getApplicationContext().getContentResolver(), SECURE_MOTION_JSON);
                overrideRaw = r == null ? "" : r.trim();
            } catch (Throwable ignored) {}
        }
        if (gen == sGeneration && TextUtils.equals(overrideRaw, sLastOverrideRaw)) return sConfig;
        sGeneration = gen;
        sLastOverrideRaw = overrideRaw;
        File srcFile = MOTION_FILE.isFile() ? MOTION_FILE
                : (MOTION_FILE_ALT.isFile() ? MOTION_FILE_ALT : null);
        try {
            JSONObject sp = null;
            if (srcFile != null) {
                sp = new JSONObject(readText(srcFile)).optJSONObject("splashLayers");
            }
            if (!TextUtils.isEmpty(overrideRaw)) {
                JSONObject userSp = new JSONObject(overrideRaw).optJSONObject("splashLayers");
                if (userSp != null) {
                    if (sp == null) {
                        sp = userSp;
                    } else {
                        Iterator<String> keys = userSp.keys();
                        while (keys.hasNext()) {
                            String k = keys.next();
                            sp.put(k, userSp.get(k));
                        }
                    }
                }
            }
            if (sp == null) {
                sConfig = Config.DEFAULT;
                return sConfig;
            }
            boolean enabled = sp.optBoolean("enabled", true);
            String mode = sp.optString("backgroundMode", "dominant");
            int customColor = 0;
            boolean hasCustom = false;
            if (!sp.isNull("customBackgroundColor")) {
                String hex = sp.optString("customBackgroundColor", "");
                if (!hex.isEmpty()) {
                    customColor = Color.parseColor(hex);
                    hasCustom = true;
                }
            }
            float fgScale = (float) Math.max(0.5, Math.min(1.5, sp.optDouble("foregroundScale", 1.0)));
            int lifetime = Math.max(200, Math.min(5000, sp.optInt("lifetimeMs", 1200)));
            sConfig = new Config(enabled, mode, customColor, hasCustom, fgScale, lifetime);
        } catch (Throwable error) {
            Log.w(TAG, "Invalid splashLayers config; using defaults", error);
            sConfig = Config.DEFAULT;
        }
        return sConfig;
    }

    private static long readLong(File file) {
        try {
            return Long.parseLong(readText(file).trim());
        } catch (Throwable ignored) {
            return Long.MIN_VALUE;
        }
    }

    private static String readText(File file) throws Exception {
        long len = file.length();
        if (len <= 0 || len > 128 * 1024) throw new IllegalArgumentException("Bad size");
        byte[] buf = new byte[(int) len];
        try (FileInputStream in = new FileInputStream(file)) {
            int off = 0;
            while (off < buf.length) {
                int r = in.read(buf, off, buf.length - off);
                if (r < 0) break;
                off += r;
            }
            return new String(buf, 0, off, StandardCharsets.UTF_8);
        }
    }
}
