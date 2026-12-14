/*
 * Copyright (C) 2026 AuroraAOSP / Prism Engine
 * Licensed under the Apache License, Version 2.0
 */
package com.aurora.prism.windowing;

import com.aurora.prism.windowing.PrismMediaState;
import com.aurora.prism.windowing.PrismNavState;
import com.aurora.prism.windowing.PrismTaskSlotInfo;

oneway interface IPrismWindowingHostCallback {
    void onSlotTaskChanged(in PrismTaskSlotInfo slotInfo);
    void onSlotRemoved(String slotId);
    void onMediaStateChanged(in PrismMediaState mediaState);
    void onNavigationStateChanged(in PrismNavState navState);
    void onCornerTriggerFired(boolean isRightCorner);
    void onWorkspaceVisibilityChanged(boolean visible);
}
