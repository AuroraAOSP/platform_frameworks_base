/*
 * Copyright (C) 2026 AuroraAOSP / Prism Engine
 * Licensed under the Apache License, Version 2.0
 */
package com.aurora.prism.windowing;

import android.content.Intent;
import android.graphics.Rect;
import com.aurora.prism.windowing.PrismDropPayload;
import com.aurora.prism.windowing.PrismMediaState;
import com.aurora.prism.windowing.PrismNavState;
import com.aurora.prism.windowing.PrismTaskSlotInfo;

interface IPrismWindowingHost {
    int getProtocolVersion();
    String createTaskSlot(int role, in Rect boundsPx, float cornerRadiusPx);
    boolean launchAppInSlot(String slotId, String packageName, String className);
    boolean launchIntentInSlot(String slotId, in Intent intent);
    boolean updateSlotLayout(String slotId, in Rect boundsPx, int zOrder, float cornerRadiusPx, float alpha, boolean visible);
    boolean swapSlots(String slotIdA, String slotIdB, int durationMs);
    boolean focusSlot(String slotId);
    boolean promoteSlotToFullscreen(String slotId);
    boolean closeSlot(String slotId);
    List<PrismTaskSlotInfo> getActiveSlots();
    List<String> getInstalledLaunchers();
    boolean setEmbeddedHomeLauncher(String packageName);
    boolean showEmbeddedHomeInSlot(String slotId);
    PrismMediaState getMediaState();
    boolean sendMediaAction(String action);
    PrismNavState getNavigationState();
    boolean dispatchCrossAppShare(String targetSlotId, in PrismDropPayload payload);
    List<String> getRecentClipboardItems(int maxCount);
    boolean setCornerTriggerConfig(boolean leftTopEnabled, boolean rightTopEnabled, int triggerSizeDp, float sensitivity);
    boolean setWorkspaceBackground(String colorHex, boolean syncSystemWallpaper, float blurRadiusDp);
    boolean exitWorkspaceMode();
    String getThemeSetting(String key, String defaultValue);
    boolean putThemeSetting(String key, String value);
}
