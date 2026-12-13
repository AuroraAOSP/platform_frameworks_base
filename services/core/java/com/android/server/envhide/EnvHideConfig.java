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
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Pure-Java configuration model and parser for Aurora Environment Hide v2.
 *
 * <p>No Android framework dependency so host-side dry-run tests can compile and
 * verify all whitelist/blacklist and flag bitmask combinations directly with javac.
 *
 * <p>JSON format stored in {@code Settings.Secure.AURORA_ENV_HIDE_CONFIG}:
 * <pre>
 * {
 *   "enabled": true,
 *   "mode": "whitelist",
 *   "flags": {
 *     "cmdline": true,
 *     "selinuxVintf": true,
 *     "rroMaps": true,
 *     "propsAccess": true,
 *     "mountsStatfs": false
 *   },
 *   "packages": ["com.eg.android.AlipayGphone"]
 * }
 * </pre>
 */
public final class EnvHideConfig {
    public static final String SETTING_KEY = "aurora_env_hide_config";

    public static final int FLAG_CMDLINE = 1 << 0;
    public static final int FLAG_SELINUX_VINTF = 1 << 1;
    public static final int FLAG_RRO_MAPS = 1 << 2;
    public static final int FLAG_PROPS_ACCESS = 1 << 3;
    public static final int FLAG_MOUNTS_STATFS = 1 << 4;

    /** Default safe mask: cmdline + selinux/vintf + rro/maps + props/faccessat. Mounts/statfs OFF. */
    public static final int DEFAULT_FLAGS_MASK =
            FLAG_CMDLINE | FLAG_SELINUX_VINTF | FLAG_RRO_MAPS | FLAG_PROPS_ACCESS;

    public static final int ALL_KNOWN_FLAGS =
            DEFAULT_FLAGS_MASK | FLAG_MOUNTS_STATFS;

    public enum Mode {
        WHITELIST,
        BLACKLIST
    }

    public static final class ParseResult {
        public final boolean parseFailed;
        public final EnvHideConfig config;

        public ParseResult(boolean parseFailed, EnvHideConfig config) {
            this.parseFailed = parseFailed;
            this.config = config;
        }
    }

    private static final Pattern PACKAGE_NAME =
            Pattern.compile("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+");
    private static final Pattern JSON_BOOL_FIELD =
            Pattern.compile("\"([A-Za-z0-9_]+)\"\\s*:\\s*(true|false)");
    private static final Pattern JSON_MODE_FIELD =
            Pattern.compile("\"mode\"\\s*:\\s*\"([A-Za-z0-9_-]+)\"");
    private static final Pattern JSON_PACKAGES_ARRAY =
            Pattern.compile("\"packages\"\\s*:\\s*\\[(.*?)\\]", Pattern.DOTALL);
    private static final Pattern JSON_QUOTED_STRING =
            Pattern.compile("\"([^\"\\\\]*)\"");

    public final boolean enabled;
    public final Mode mode;
    public final int flagsMask;
    public final Set<String> packages;

    public EnvHideConfig(boolean enabled, Mode mode, int flagsMask, Collection<String> packages) {
        this.enabled = enabled;
        this.mode = mode == null ? Mode.WHITELIST : mode;
        this.flagsMask = flagsMask & ALL_KNOWN_FLAGS;
        LinkedHashSet<String> normalized = new LinkedHashSet<>();
        if (packages != null) {
            for (String pkg : packages) {
                String n = normalizePackage(pkg);
                if (n != null) {
                    normalized.add(n);
                }
            }
        }
        List<String> sorted = new ArrayList<>(normalized);
        Collections.sort(sorted);
        this.packages = Collections.unmodifiableSet(new LinkedHashSet<>(sorted));
    }

    public static EnvHideConfig defaultDisabled() {
        return new EnvHideConfig(false, Mode.WHITELIST, DEFAULT_FLAGS_MASK, Collections.emptyList());
    }

    public static String normalizePackage(String packageName) {
        if (packageName == null) {
            return null;
        }
        String trimmed = packageName.trim();
        if (trimmed.isEmpty() || trimmed.indexOf('/') >= 0 || trimmed.indexOf(':') >= 0
                || trimmed.indexOf(' ') >= 0 || trimmed.indexOf('\0') >= 0) {
            return null;
        }
        return PACKAGE_NAME.matcher(trimmed).matches() ? trimmed : null;
    }

    public static ParseResult parse(String raw) {
        if (raw == null || raw.trim().isEmpty()) {
            return new ParseResult(false, defaultDisabled());
        }
        String trimmed = raw.trim();
        if (!trimmed.startsWith("{") || !trimmed.endsWith("}")) {
            return new ParseResult(true, defaultDisabled());
        }

        boolean enabled = false;
        boolean foundEnabled = false;
        boolean cmdline = true;
        boolean selinuxVintf = true;
        boolean rroMaps = true;
        boolean propsAccess = true;
        boolean mountsStatfs = false;

        Matcher boolMatcher = JSON_BOOL_FIELD.matcher(trimmed);
        while (boolMatcher.find()) {
            String key = boolMatcher.group(1);
            boolean val = "true".equals(boolMatcher.group(2));
            switch (key) {
                case "enabled":
                    enabled = val;
                    foundEnabled = true;
                    break;
                case "cmdline":
                    cmdline = val;
                    break;
                case "selinuxVintf":
                    selinuxVintf = val;
                    break;
                case "rroMaps":
                    rroMaps = val;
                    break;
                case "propsAccess":
                    propsAccess = val;
                    break;
                case "mountsStatfs":
                    mountsStatfs = val;
                    break;
                default:
                    break;
            }
        }

        Mode mode = Mode.WHITELIST;
        Matcher modeMatcher = JSON_MODE_FIELD.matcher(trimmed);
        if (modeMatcher.find()) {
            String modeStr = modeMatcher.group(1);
            if ("whitelist".equalsIgnoreCase(modeStr)) {
                mode = Mode.WHITELIST;
            } else if ("blacklist".equalsIgnoreCase(modeStr)) {
                mode = Mode.BLACKLIST;
            } else {
                return new ParseResult(true, defaultDisabled());
            }
        }

        List<String> packages = new ArrayList<>();
        Matcher arrMatcher = JSON_PACKAGES_ARRAY.matcher(trimmed);
        if (arrMatcher.find()) {
            String inside = arrMatcher.group(1).trim();
            if (!inside.isEmpty()) {
                Matcher strMatcher = JSON_QUOTED_STRING.matcher(inside);
                while (strMatcher.find()) {
                    String token = strMatcher.group(1);
                    String normalized = normalizePackage(token);
                    if (normalized == null) {
                        return new ParseResult(true, defaultDisabled());
                    }
                    packages.add(normalized);
                }
            }
        } else if (!foundEnabled) {
            return new ParseResult(true, defaultDisabled());
        }

        int mask = 0;
        if (cmdline) mask |= FLAG_CMDLINE;
        if (selinuxVintf) mask |= FLAG_SELINUX_VINTF;
        if (rroMaps) mask |= FLAG_RRO_MAPS;
        if (propsAccess) mask |= FLAG_PROPS_ACCESS;
        if (mountsStatfs) mask |= FLAG_MOUNTS_STATFS;

        return new ParseResult(false, new EnvHideConfig(enabled, mode, mask, packages));
    }

    public String serialize() {
        StringBuilder sb = new StringBuilder();
        sb.append("{\n");
        sb.append("  \"enabled\": ").append(enabled).append(",\n");
        sb.append("  \"mode\": \"").append(mode == Mode.BLACKLIST ? "blacklist" : "whitelist").append("\",\n");
        sb.append("  \"flags\": {\n");
        sb.append("    \"cmdline\": ").append((flagsMask & FLAG_CMDLINE) != 0).append(",\n");
        sb.append("    \"selinuxVintf\": ").append((flagsMask & FLAG_SELINUX_VINTF) != 0).append(",\n");
        sb.append("    \"rroMaps\": ").append((flagsMask & FLAG_RRO_MAPS) != 0).append(",\n");
        sb.append("    \"propsAccess\": ").append((flagsMask & FLAG_PROPS_ACCESS) != 0).append(",\n");
        sb.append("    \"mountsStatfs\": ").append((flagsMask & FLAG_MOUNTS_STATFS) != 0).append("\n");
        sb.append("  },\n");
        sb.append("  \"packages\": [");
        int i = 0;
        for (String pkg : packages) {
            if (i++ > 0) sb.append(", ");
            sb.append("\"").append(pkg).append("\"");
        }
        sb.append("]\n");
        sb.append("}");
        return sb.toString();
    }
}
