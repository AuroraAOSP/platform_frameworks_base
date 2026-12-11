// SPDX-License-Identifier: Apache-2.0
package com.android.server.aurorazerotier;

import android.os.IBinder;

/** Internal system-server bridge for the dedicated ZeroTier TAP. */
interface IZeroTierRouteBridge {
    void apply(IBinder owner, in String[] addresses, in String[] destinations, in String[] gateways);
    void clear(IBinder owner);
}
