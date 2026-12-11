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

package com.android.server.policy;

import android.content.Context;
import android.content.Intent;
import android.media.AudioManager;
import android.os.Handler;
import android.os.UserHandle;
import android.provider.Settings;
import android.util.Log;
import android.view.KeyEvent;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

/**
 * Aurora system-level key mapper.
 *
 * <p>Config lives in {@code Settings.Secure.aurora_keymap}; it is read lazily and cached for a
 * short time. Keys with a matching rule are consumed in
 * {@link PhoneWindowManager#interceptKeyBeforeQueueing(KeyEvent, int)}, including while the
 * screen is off. Actions are executed in system_server, so no accessibility service is needed.
 *
 * <p>Supported actions: none, media_next, media_prev, media_play, launch (package),
 * broadcast (action), key (key code), ringer_silent, ringer_vibrate, ringer_normal.
 */
final class AuroraKeyMapper {
    private static final String TAG = "AuroraKeyMapper";
    private static final String SETTING = "aurora_keymap";
    private static final long LONG_PRESS_MS = 500;
    private static final long DOUBLE_TAP_MS = 300;
    private static final long CACHE_MS = 1000;

    static final String ACTION_FEEDBACK = "org.auroraaosp.action.KEY_FEEDBACK";

    private static final class Rule {
        int keyCode;
        String gesture; // short | long | double
        String action;
        String arg;
    }

    private final Context mContext;
    private final Handler mHandler;

    private final List<Rule> mRules = new ArrayList<>();
    private boolean mFeedback;
    private String mFeedbackSide = "right";
    private float mFeedbackIntensity = 0.65f;
    private long mConfigAt;

    private int mDownKey = KeyEvent.KEYCODE_UNKNOWN;
    private boolean mLongFired;
    private final Runnable mLongAction = this::fireLong;

    private int mLastTapKey = KeyEvent.KEYCODE_UNKNOWN;
    private long mLastTapAt;
    private boolean mDoublePending;
    private final Runnable mSingleAfterDouble = this::firePendingShort;

    AuroraKeyMapper(Context context, Handler handler) {
        mContext = context;
        mHandler = handler;
    }

    boolean handleKey(KeyEvent event, boolean interactive) {
        final int keyCode = event.getKeyCode();
        if (keyCode == KeyEvent.KEYCODE_UNKNOWN) {
            return false;
        }
        loadConfigIfNeeded();
        if (mRules.isEmpty()) {
            return false;
        }

        final boolean down = event.getAction() == KeyEvent.ACTION_DOWN;
        final boolean repeat = event.getRepeatCount() > 0;

        if (down && !repeat) {
            if (mDownKey != KeyEvent.KEYCODE_UNKNOWN && mDownKey != keyCode) {
                cancelPending();
            }
            if (!hasRule(keyCode)) {
                return false;
            }
            if (mDoublePending && keyCode == mLastTapKey) {
                mDoublePending = false;
                mHandler.removeCallbacks(mSingleAfterDouble);
                mDownKey = keyCode;
                mLongFired = false;
                if (hasRule(keyCode, "long")) {
                    mHandler.postDelayed(mLongAction, LONG_PRESS_MS);
                }
                sendFeedback(keyCode);
                return true;
            }
            mDownKey = keyCode;
            mLongFired = false;
            if (hasRule(keyCode, "long")) {
                mHandler.postDelayed(mLongAction, LONG_PRESS_MS);
            }
            sendFeedback(keyCode);
            return true;
        }

        if (down && repeat) {
            return mDownKey == keyCode;
        }

        // ACTION_UP
        if (mDownKey != keyCode) {
            return false;
        }
        mHandler.removeCallbacks(mLongAction);
        final boolean longFired = mLongFired;
        mDownKey = KeyEvent.KEYCODE_UNKNOWN;
        mLongFired = false;

        if (longFired) {
            return true;
        }
        if (hasRule(keyCode, "double")) {
            if (mDoublePending && mLastTapKey == keyCode
                    && System.currentTimeMillis() - mLastTapAt <= DOUBLE_TAP_MS) {
                mDoublePending = false;
                mHandler.removeCallbacks(mSingleAfterDouble);
                fire(keyCode, "double");
                mLastTapKey = KeyEvent.KEYCODE_UNKNOWN;
                return true;
            }
            mDoublePending = true;
            mLastTapKey = keyCode;
            mLastTapAt = System.currentTimeMillis();
            mHandler.postDelayed(mSingleAfterDouble, DOUBLE_TAP_MS);
            return true;
        }
        fire(keyCode, "short");
        return true;
    }

    private void fireLong() {
        if (mDownKey == KeyEvent.KEYCODE_UNKNOWN) {
            return;
        }
        mLongFired = true;
        fire(mDownKey, "long");
    }

    private void firePendingShort() {
        if (!mDoublePending) {
            return;
        }
        mDoublePending = false;
        final int key = mLastTapKey;
        mLastTapKey = KeyEvent.KEYCODE_UNKNOWN;
        if (key != KeyEvent.KEYCODE_UNKNOWN) {
            fire(key, "short");
        }
    }

    private void cancelPending() {
        mHandler.removeCallbacks(mLongAction);
        mHandler.removeCallbacks(mSingleAfterDouble);
        mDownKey = KeyEvent.KEYCODE_UNKNOWN;
        mLongFired = false;
        mDoublePending = false;
        mLastTapKey = KeyEvent.KEYCODE_UNKNOWN;
    }

    private boolean hasRule(int keyCode) {
        for (Rule r : mRules) {
            if (r.keyCode == keyCode) {
                return true;
            }
        }
        return false;
    }

    private boolean hasRule(int keyCode, String gesture) {
        for (Rule r : mRules) {
            if (r.keyCode == keyCode && gesture.equals(r.gesture)) {
                return true;
            }
        }
        return false;
    }

    private void fire(int keyCode, String gesture) {
        for (Rule r : mRules) {
            if (r.keyCode == keyCode && gesture.equals(r.gesture)) {
                execute(r);
                return;
            }
        }
    }

    private void execute(Rule rule) {
        try {
            switch (rule.action) {
                case "none":
                    break;
                case "media_next":
                    dispatchMedia(KeyEvent.KEYCODE_MEDIA_NEXT);
                    break;
                case "media_prev":
                    dispatchMedia(KeyEvent.KEYCODE_MEDIA_PREVIOUS);
                    break;
                case "media_play":
                    dispatchMedia(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE);
                    break;
                case "launch":
                    launch(rule.arg);
                    break;
                case "broadcast":
                    mContext.sendBroadcastAsUser(
                            new Intent(rule.arg).setPackage(null), UserHandle.CURRENT);
                    break;
                case "key":
                    injectKey(Integer.parseInt(rule.arg));
                    break;
                case "ringer_silent":
                    ringer(AudioManager.RINGER_MODE_SILENT);
                    break;
                case "ringer_vibrate":
                    ringer(AudioManager.RINGER_MODE_VIBRATE);
                    break;
                case "ringer_normal":
                    ringer(AudioManager.RINGER_MODE_NORMAL);
                    break;
                default:
                    Log.w(TAG, "unknown action " + rule.action);
            }
        } catch (Exception e) {
            Log.w(TAG, "action failed: " + rule.action, e);
        }
    }

    private void dispatchMedia(int keyCode) {
        AudioManager am = mContext.getSystemService(AudioManager.class);
        if (am == null) {
            return;
        }
        am.dispatchMediaKeyEvent(new KeyEvent(KeyEvent.ACTION_DOWN, keyCode));
        am.dispatchMediaKeyEvent(new KeyEvent(KeyEvent.ACTION_UP, keyCode));
    }

    private void launch(String pkg) {
        if (pkg == null || pkg.isEmpty()) {
            return;
        }
        Intent intent = mContext.getPackageManager().getLaunchIntentForPackage(pkg);
        if (intent == null) {
            Log.w(TAG, "no launch intent for " + pkg);
            return;
        }
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        mContext.startActivityAsUser(intent, UserHandle.CURRENT);
    }

    private void injectKey(int keyCode) {
        try {
            android.hardware.input.InputManager im =
                    mContext.getSystemService(android.hardware.input.InputManager.class);
            if (im == null) {
                return;
            }
            im.injectInputEvent(new KeyEvent(KeyEvent.ACTION_DOWN, keyCode),
                    android.hardware.input.InputManager.INJECT_INPUT_EVENT_MODE_ASYNC);
            im.injectInputEvent(new KeyEvent(KeyEvent.ACTION_UP, keyCode),
                    android.hardware.input.InputManager.INJECT_INPUT_EVENT_MODE_ASYNC);
        } catch (Exception e) {
            Log.w(TAG, "inject failed", e);
        }
    }

    private void ringer(int mode) {
        AudioManager am = mContext.getSystemService(AudioManager.class);
        if (am != null) {
            am.setRingerModeInternal(mode);
        }
    }

    private void sendFeedback(int keyCode) {
        if (!mFeedback) {
            return;
        }
        Intent intent = new Intent(ACTION_FEEDBACK);
        intent.setPackage("org.auroraaosp.keymapper");
        intent.putExtra("keycode", keyCode);
        intent.putExtra("side", mFeedbackSide);
        intent.putExtra("intensity", mFeedbackIntensity);
        mContext.sendBroadcastAsUser(intent, UserHandle.CURRENT);
    }

    private void loadConfigIfNeeded() {
        final long now = System.currentTimeMillis();
        if (now - mConfigAt < CACHE_MS) {
            return;
        }
        mConfigAt = now;
        mRules.clear();
        mFeedback = false;
        try {
            String raw = Settings.Secure.getString(mContext.getContentResolver(), SETTING);
            if (raw == null || raw.isEmpty()) {
                return;
            }
            JSONObject root = new JSONObject(raw);
            mFeedback = root.optBoolean("feedback", false);
            mFeedbackSide = root.optString("feedbackSide", "right");
            mFeedbackIntensity = (float) root.optDouble("feedbackIntensity", 0.65);
            JSONArray rules = root.optJSONArray("rules");
            if (rules == null) {
                return;
            }
            for (int i = 0; i < rules.length(); i++) {
                JSONObject o = rules.optJSONObject(i);
                if (o == null) {
                    continue;
                }
                Rule r = new Rule();
                r.keyCode = o.optInt("key", KeyEvent.KEYCODE_UNKNOWN);
                r.gesture = o.optString("gesture", "short");
                r.action = o.optString("action", "none");
                r.arg = o.optString("arg", "");
                if (r.keyCode != KeyEvent.KEYCODE_UNKNOWN) {
                    mRules.add(r);
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "bad keymap config", e);
            mRules.clear();
        }
    }
}
