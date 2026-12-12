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

package com.android.server.envhide;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.database.ContentObserver;
import android.net.Uri;
import android.os.Handler;
import android.os.Process;
import android.os.UserHandle;
import android.os.UserManager;
import android.provider.Settings;
import android.util.ArrayMap;
import android.util.Slog;

import com.android.server.LocalServices;
import com.android.server.SystemService;
import com.android.server.pm.UserManagerInternal;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Watches per-user {@code aurora_env_hide_config} and maintains an immutable
 * snapshot for {@link com.android.server.am.ProcessList} to pass exact Bionic
 * bitmask flags during Zygote specialization.
 */
public final class EnvHidePolicyService extends SystemService {
    private static final String TAG = "AuroraEnvHidePolicy";

    private final Context mContext;
    private final AtomicReference<Snapshot> mSnapshot = new AtomicReference<>();
    private Handler mHandler;
    private volatile boolean mReady;

    public EnvHidePolicyService(Context context) {
        super(context);
        mContext = context;
    }

    @Override
    public void onStart() {
        mHandler = com.android.internal.os.BackgroundThread.getHandler();
        LocalServices.addService(EnvHideInternal.class, new LocalService());
    }

    @Override
    public void onBootPhase(int phase) {
        if (phase != SystemService.PHASE_SYSTEM_SERVICES_READY) {
            return;
        }
        registerListeners();
        rebuildSnapshot("boot");
        mReady = true;
    }

    private void registerListeners() {
        Uri settingUri = Settings.Secure.getUriFor(EnvHideConfig.SETTING_KEY);
        mContext.getContentResolver().registerContentObserver(settingUri, false,
                new ContentObserver(mHandler) {
                    @Override
                    public void onChange(boolean selfChange, Uri uri, int userId) {
                        rebuildSnapshot("setting-changed:" + userId);
                    }
                }, UserHandle.USER_ALL);

        IntentFilter packageFilter = new IntentFilter();
        packageFilter.addAction(Intent.ACTION_PACKAGE_ADDED);
        packageFilter.addAction(Intent.ACTION_PACKAGE_REMOVED);
        packageFilter.addAction(Intent.ACTION_PACKAGE_CHANGED);
        packageFilter.addDataScheme("package");
        mContext.registerReceiverForAllUsers(new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                if (intent == null) return;
                final boolean replacing = intent.getBooleanExtra(Intent.EXTRA_REPLACING, false);
                final String action = intent.getAction();
                final Uri data = intent.getData();
                final String packageName = data != null ? data.getSchemeSpecificPart() : null;
                final int uid = intent.getIntExtra(Intent.EXTRA_UID, -1);
                final int userId = uid >= 0 ? UserHandle.getUserId(uid) : getSendingUserId();
                mHandler.post(() -> handlePackageEvent(action, packageName, userId, replacing));
            }
        }, packageFilter, null, mHandler);

        IntentFilter userFilter = new IntentFilter();
        userFilter.addAction(Intent.ACTION_USER_ADDED);
        userFilter.addAction(Intent.ACTION_USER_REMOVED);
        userFilter.addAction(Intent.ACTION_USER_STARTED);
        userFilter.addAction(Intent.ACTION_USER_STOPPED);
        userFilter.addAction(Intent.ACTION_USER_UNLOCKED);
        mContext.registerReceiverForAllUsers(new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                mHandler.post(() -> rebuildSnapshot("user-lifecycle"));
            }
        }, userFilter, null, mHandler);
    }

    private void handlePackageEvent(String action, String packageName, int userId, boolean replacing) {
        if (Intent.ACTION_PACKAGE_REMOVED.equals(action) && !replacing
                && packageName != null && userId >= 0) {
            dropPackageFromUserConfig(userId, packageName);
        }
        rebuildSnapshot("package:" + action);
    }

    private void dropPackageFromUserConfig(int userId, String packageName) {
        String normalized = EnvHideConfig.normalizePackage(packageName);
        if (normalized == null) return;
        try {
            String raw = Settings.Secure.getStringForUser(mContext.getContentResolver(),
                    EnvHideConfig.SETTING_KEY, userId);
            EnvHideConfig.ParseResult parsed = EnvHideConfig.parse(raw);
            if (parsed.parseFailed || !parsed.config.packages.contains(normalized)) {
                return;
            }
            List<String> remaining = new ArrayList<>(parsed.config.packages);
            remaining.remove(normalized);
            EnvHideConfig updated = new EnvHideConfig(
                    parsed.config.enabled, parsed.config.mode, parsed.config.flagsMask, remaining);
            Settings.Secure.putStringForUser(mContext.getContentResolver(),
                    EnvHideConfig.SETTING_KEY, updated.serialize(), userId);
        } catch (RuntimeException e) {
            Slog.w(TAG, "Failed to drop uninstalled package from env-hide config: " + packageName, e);
        }
    }

    private void rebuildSnapshot(String reason) {
        try {
            mSnapshot.set(buildSnapshot());
        } catch (RuntimeException e) {
            Slog.w(TAG, "Failed to rebuild env-hide snapshot (" + reason + ")", e);
            if (mSnapshot.get() == null) {
                mSnapshot.set(Snapshot.failClosed());
            }
        }
    }

    private Snapshot buildSnapshot() {
        ArrayMap<Integer, EnvHideConfig> configByUser = new ArrayMap<>();
        ArrayMap<Integer, Boolean> parseFailedByUser = new ArrayMap<>();
        List<Integer> userIds = currentUserIds();
        for (int i = 0; i < userIds.size(); i++) {
            int userId = userIds.get(i);
            try {
                String raw = Settings.Secure.getStringForUser(mContext.getContentResolver(),
                        EnvHideConfig.SETTING_KEY, userId);
                EnvHideConfig.ParseResult parsed = EnvHideConfig.parse(raw);
                parseFailedByUser.put(userId, parsed.parseFailed);
                configByUser.put(userId, parsed.parseFailed
                        ? EnvHideConfig.defaultDisabled() : parsed.config);
            } catch (RuntimeException e) {
                Slog.w(TAG, "Unable to read env-hide config for user " + userId, e);
                parseFailedByUser.put(userId, true);
                configByUser.put(userId, EnvHideConfig.defaultDisabled());
            }
        }
        return new Snapshot(configByUser, parseFailedByUser);
    }

    private List<Integer> currentUserIds() {
        ArrayList<Integer> userIds = new ArrayList<>();
        try {
            UserManagerInternal umi = LocalServices.getService(UserManagerInternal.class);
            if (umi != null) {
                int[] ids = umi.getUserIds();
                if (ids != null) {
                    for (int id : ids) userIds.add(id);
                    return userIds;
                }
            }
        } catch (RuntimeException e) {
            Slog.w(TAG, "UserManagerInternal unavailable", e);
        }
        try {
            UserManager um = mContext.getSystemService(UserManager.class);
            if (um != null) {
                for (android.content.pm.UserInfo user : um.getUsers()) {
                    if (user != null) userIds.add(user.id);
                }
            }
        } catch (RuntimeException e) {
            Slog.w(TAG, "UserManager unavailable", e);
        }
        if (userIds.isEmpty()) userIds.add(UserHandle.USER_SYSTEM);
        return userIds;
    }

    private String[] resolvePackagesForUid(int uid) {
        try {
            return mContext.getPackageManager().getPackagesForUid(uid);
        } catch (RuntimeException e) {
            Slog.w(TAG, "PackageManager failed for uid " + uid, e);
            return null;
        }
    }

    private boolean isSystemAppPackage(String packageName, int userId) {
        if (packageName == null) return true;
        try {
            ApplicationInfo info = mContext.getPackageManager().getApplicationInfoAsUser(
                    packageName, 0, userId);
            if (info == null) return false;
            return (info.flags & (ApplicationInfo.FLAG_SYSTEM
                    | ApplicationInfo.FLAG_UPDATED_SYSTEM_APP)) != 0;
        } catch (PackageManager.NameNotFoundException | RuntimeException e) {
            return false;
        }
    }

    private static boolean isSystemOrShellUid(int uid) {
        final int appId = UserHandle.getAppId(uid);
        return appId < Process.FIRST_APPLICATION_UID
                || appId == Process.SYSTEM_UID
                || appId == Process.SHELL_UID
                || appId == Process.ROOT_UID
                || appId == Process.PHONE_UID
                || appId == Process.BLUETOOTH_UID;
    }

    private final class LocalService implements EnvHideInternal {
        @Override
        public int resolveHideFlagsForStart(StartRequest request) {
            try {
                if (!mReady || request == null) {
                    return 0;
                }
                Snapshot snapshot = mSnapshot.get();
                if (snapshot == null) {
                    return 0;
                }
                boolean configReadable = snapshot.configByUser.containsKey(request.userId);
                Boolean parseFailed = snapshot.parseFailedByUser.get(request.userId);
                EnvHideConfig config = snapshot.configByUser.get(request.userId);
                boolean failed = parseFailed != null && parseFailed;

                // System apps are always exempt in blacklist mode to avoid breaking
                // SystemUI / Launcher / Settings / Updater / GMS core internals.
                boolean isSystemProcess = isSystemOrShellUid(request.uid)
                        || (config != null && config.mode == EnvHideConfig.Mode.BLACKLIST
                                && isSystemAppPackage(request.packageName, request.userId));

                String[] packages = resolvePackagesForUid(request.uid);
                boolean resolved = packages != null;
                List<String> packageList = resolved ? Arrays.asList(packages) : null;

                EnvHideDecision.Request decisionReq = new EnvHideDecision.Request(
                        true, configReadable, failed,
                        request.isolated, request.sdkSandbox, request.webViewZygote,
                        request.startChildZygote, isSystemProcess,
                        request.packageName, request.userId, request.uid,
                        packageList, resolved, config);
                return EnvHideDecision.evaluate(decisionReq).flagsMask;
            } catch (RuntimeException e) {
                Slog.w(TAG, "EnvHide decision failed; returning 0", e);
                return 0;
            }
        }
    }

    private static final class Snapshot {
        final ArrayMap<Integer, EnvHideConfig> configByUser;
        final ArrayMap<Integer, Boolean> parseFailedByUser;

        Snapshot(ArrayMap<Integer, EnvHideConfig> configByUser,
                ArrayMap<Integer, Boolean> parseFailedByUser) {
            this.configByUser = configByUser;
            this.parseFailedByUser = parseFailedByUser;
        }

        static Snapshot failClosed() {
            return new Snapshot(new ArrayMap<>(), new ArrayMap<>());
        }
    }
}
