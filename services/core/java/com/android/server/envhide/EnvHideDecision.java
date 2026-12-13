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

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Pure fail-closed policy evaluator for per-process Bionic Environment Hide.
 *
 * <p>Returns the exact {@code flagsMask} to inject into the specialized app
 * process via Zygote, or {@code 0} when disabled/exempt/unproven/in conflict.
 *
 * <ul>
 *   <li><b>Whitelist mode</b>: only listed packages receive {@code flagsMask};
 *       unlisted apps (e.g., anti-cheat games like Honor of Kings) receive {@code 0}
 *       and experience zero libc hooks. Shared UIDs enable only if ALL members
 *       are selected.</li>
 *   <li><b>Blacklist mode</b>: all ordinary third-party apps receive {@code flagsMask}
 *       EXCEPT listed packages. If ANY member of a shared UID is blacklisted,
 *       the entire UID receives {@code 0}.</li>
 * </ul>
 */
public final class EnvHideDecision {
    public enum Outcome {
        ENABLED,
        DISABLED_GLOBAL_OFF,
        DISABLED_ZERO_MASK,
        DISABLED_NOT_IN_WHITELIST,
        DISABLED_IN_BLACKLIST,
        DISABLED_SHARED_UID_CONFLICT,
        DISABLED_ISOLATED_OR_SANDBOX,
        DISABLED_SYSTEM_PROCESS,
        DISABLED_UNPROVEN_IDENTITY,
        DISABLED_FAIL_CLOSED
    }

    public static final class Result {
        public final Outcome outcome;
        public final int flagsMask;

        public Result(Outcome outcome, int flagsMask) {
            this.outcome = outcome;
            this.flagsMask = flagsMask;
        }
    }

    public static final class Request {
        public final boolean serviceReady;
        public final boolean configReadable;
        public final boolean parseFailed;
        public final boolean isolated;
        public final boolean sdkSandbox;
        public final boolean webViewZygote;
        public final boolean startChildZygote;
        public final boolean systemOrShellOrInstaller;
        public final String packageName;
        public final int userId;
        public final int uid;
        public final List<String> packagesForUid;
        public final boolean packagesForUidResolved;
        public final EnvHideConfig config;

        public Request(boolean serviceReady, boolean configReadable, boolean parseFailed,
                boolean isolated, boolean sdkSandbox, boolean webViewZygote,
                boolean startChildZygote, boolean systemOrShellOrInstaller,
                String packageName, int userId, int uid, List<String> packagesForUid,
                boolean packagesForUidResolved, EnvHideConfig config) {
            this.serviceReady = serviceReady;
            this.configReadable = configReadable;
            this.parseFailed = parseFailed;
            this.isolated = isolated;
            this.sdkSandbox = sdkSandbox;
            this.webViewZygote = webViewZygote;
            this.startChildZygote = startChildZygote;
            this.systemOrShellOrInstaller = systemOrShellOrInstaller;
            this.packageName = packageName;
            this.userId = userId;
            this.uid = uid;
            this.packagesForUid = packagesForUid;
            this.packagesForUidResolved = packagesForUidResolved;
            this.config = config;
        }
    }

    private EnvHideDecision() {}

    public static Result evaluate(Request request) {
        if (request == null || !request.serviceReady || !request.configReadable
                || request.parseFailed || request.config == null) {
            return new Result(Outcome.DISABLED_FAIL_CLOSED, 0);
        }
        if (request.startChildZygote || request.webViewZygote || request.isolated
                || request.sdkSandbox) {
            return new Result(Outcome.DISABLED_ISOLATED_OR_SANDBOX, 0);
        }
        if (request.systemOrShellOrInstaller) {
            return new Result(Outcome.DISABLED_SYSTEM_PROCESS, 0);
        }
        if (!request.config.enabled) {
            return new Result(Outcome.DISABLED_GLOBAL_OFF, 0);
        }
        final int mask = request.config.flagsMask & EnvHideConfig.ALL_KNOWN_FLAGS;
        if (mask == 0) {
            return new Result(Outcome.DISABLED_ZERO_MASK, 0);
        }
        final String packageName = EnvHideConfig.normalizePackage(request.packageName);
        if (packageName == null) {
            return new Result(Outcome.DISABLED_UNPROVEN_IDENTITY, 0);
        }
        if (!request.packagesForUidResolved || request.packagesForUid == null) {
            return new Result(Outcome.DISABLED_FAIL_CLOSED, 0);
        }
        final List<String> members = normalizeAll(request.packagesForUid);
        if (members.isEmpty() || !members.contains(packageName)) {
            return new Result(Outcome.DISABLED_UNPROVEN_IDENTITY, 0);
        }

        final Set<String> listed = request.config.packages;
        if (request.config.mode == EnvHideConfig.Mode.WHITELIST) {
            if (listed.isEmpty()) {
                return new Result(Outcome.DISABLED_NOT_IN_WHITELIST, 0);
            }
            if (members.size() == 1) {
                return listed.contains(packageName)
                        ? new Result(Outcome.ENABLED, mask)
                        : new Result(Outcome.DISABLED_NOT_IN_WHITELIST, 0);
            }
            int selectedCount = 0;
            for (String member : members) {
                if (listed.contains(member)) {
                    selectedCount++;
                }
            }
            if (selectedCount == 0) {
                return new Result(Outcome.DISABLED_NOT_IN_WHITELIST, 0);
            }
            if (selectedCount != members.size()) {
                return new Result(Outcome.DISABLED_SHARED_UID_CONFLICT, 0);
            }
            return new Result(Outcome.ENABLED, mask);
        } else {
            // BLACKLIST mode: any listed member disables hide for the entire UID.
            for (String member : members) {
                if (listed.contains(member)) {
                    return new Result(Outcome.DISABLED_IN_BLACKLIST, 0);
                }
            }
            return new Result(Outcome.ENABLED, mask);
        }
    }

    private static List<String> normalizeAll(Collection<String> packages) {
        if (packages == null || packages.isEmpty()) {
            return Collections.emptyList();
        }
        LinkedHashSet<String> unique = new LinkedHashSet<>();
        for (String pkg : packages) {
            String normalized = EnvHideConfig.normalizePackage(pkg);
            if (normalized != null) {
                unique.add(normalized);
            }
        }
        List<String> sorted = new ArrayList<>(unique);
        Collections.sort(sorted);
        return sorted;
    }
}
