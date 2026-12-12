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

/**
 * Local-only system_server interface consulted during app process creation.
 * Never published as a public Binder service so apps cannot query which
 * packages are configured for environment hiding.
 */
public interface EnvHideInternal {
    /**
     * Computes the exact Bionic environment-hide bitmask for the starting process.
     * Must never throw; failures always return {@code 0}.
     */
    int resolveHideFlagsForStart(StartRequest request);

    final class StartRequest {
        public final int uid;
        public final int userId;
        public final String packageName;
        public final boolean isolated;
        public final boolean sdkSandbox;
        public final boolean webViewZygote;
        public final boolean startChildZygote;

        public StartRequest(int uid, int userId, String packageName, boolean isolated,
                boolean sdkSandbox, boolean webViewZygote, boolean startChildZygote) {
            this.uid = uid;
            this.userId = userId;
            this.packageName = packageName;
            this.isolated = isolated;
            this.sdkSandbox = sdkSandbox;
            this.webViewZygote = webViewZygote;
            this.startChildZygote = startChildZygote;
        }
    }
}
