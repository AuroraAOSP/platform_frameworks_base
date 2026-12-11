/*
 * Copyright (C) 2026 AuroraAOSP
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

package com.android.server.display.color;

/**
 * Local system_server interface bridging {@link com.android.server.display.DisplayPowerState}
 * and {@link AuroraDisplayOpticsController}.
 */
public interface AuroraDisplayOpticsInternal {
    /**
     * Transforms requested screen backlight values before they are sent to PhotonicModulator.
     *
     * <p>When Pseudo-DC CTM mode is active and the screen is ON below the DC threshold, clamps
     * {@code outBacklight[0]} and {@code outBacklight[1]} to the threshold and updates the
     * SurfaceFlinger DC color matrix. Also notifies brightness-linked color calibration of the
     * current effective brightness.
     *
     * @param displayId             Logical display ID.
     * @param screenState           Display state (e.g. {@link android.view.Display#STATE_ON}).
     * @param requestedBacklight    Requested backlight in [0, 1] or -1 (off).
     * @param requestedSdrBacklight Requested SDR backlight in [0, 1] or -1 (off).
     * @param outBacklight          Length-2 array receiving [hwBacklight, hwSdrBacklight].
     * @return true if {@code outBacklight} was modified relative to the requested values.
     */
    boolean transformBacklight(
            int displayId,
            int screenState,
            float requestedBacklight,
            float requestedSdrBacklight,
            float[] outBacklight);

    /**
     * Registers a callback that triggers an immediate backlight re-evaluation when DC settings
     * change while the screen is on.
     */
    void registerBacklightRefreshCallback(int displayId, Runnable callback);

    /** Unregisters a previously registered refresh callback. */
    void unregisterBacklightRefreshCallback(int displayId, Runnable callback);
}
