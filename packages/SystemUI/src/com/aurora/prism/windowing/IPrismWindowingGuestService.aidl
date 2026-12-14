/*
 * Copyright (C) 2026 AuroraAOSP / Prism Engine
 * Licensed under the Apache License, Version 2.0
 */
package com.aurora.prism.windowing;

import android.os.IBinder;
import android.view.SurfaceControlViewHost;
import com.aurora.prism.windowing.IPrismWindowingHost;
import com.aurora.prism.windowing.IPrismWindowingHostCallback;

interface IPrismWindowingGuestService {
    SurfaceControlViewHost.SurfacePackage attachWorkspaceChrome(
        IBinder hostToken,
        int displayId,
        int width,
        int height,
        IPrismWindowingHost host,
        IPrismWindowingHostCallback callback
    );
    void resizeWorkspaceChrome(int width, int height);
    void onWorkspaceEntered(boolean fromRightCorner);
    void onWorkspaceExited();
    void detachWorkspaceChrome();
}
