// SPDX-License-Identifier: Apache-2.0
package com.android.server.aurorazerotier;

import android.net.INetd;
import android.net.InetAddresses;
import android.net.IpPrefix;
import android.net.LinkAddress;
import android.net.RouteInfoParcel;
import android.os.Binder;
import android.os.IBinder;
import android.os.Process;
import android.os.RemoteException;
import android.os.ServiceManager;
import android.os.ServiceSpecificException;
import android.system.OsConstants;
import android.util.Slog;

import java.util.ArrayList;
import java.util.HashSet;

/** Owns netd entries for the ephemeral ZeroTier TAP and withdraws them on Binder death. */
public final class ZeroTierRouteBridge extends IZeroTierRouteBridge.Stub {
    private static final String TAG = "ZeroTierRouteBridge";
    private static final String SERVICE = "aurora_zerotier_routes";
    private static final String INTERFACE = "aurorazt0";

    private static final class Lease {
        final IBinder owner;
        final IBinder.DeathRecipient death;
        final ArrayList<LinkAddress> addresses = new ArrayList<>();
        final ArrayList<RouteInfoParcel> routes = new ArrayList<>();
        boolean attached;

        Lease(IBinder owner, IBinder.DeathRecipient death) {
            this.owner = owner;
            this.death = death;
        }
    }

    private Lease mLease;

    public static void publish() {
        ServiceManager.addService(SERVICE, new ZeroTierRouteBridge());
    }

    private static void enforceCaller() {
        // SELinux restricts lookup and Binder calls to the ZeroTier daemon. Also require
        // the init-configured system UID to reject calls from app UIDs and other users.
        if (Binder.getCallingUid() != Process.SYSTEM_UID) {
            throw new SecurityException("ZeroTier routing caller is not the system daemon");
        }
    }

    private static INetd netd() throws RemoteException {
        final INetd netd = INetd.Stub.asInterface(ServiceManager.checkService("netd"));
        if (netd == null) throw new RemoteException("netd unavailable");
        return netd;
    }

    @Override
    public synchronized void apply(IBinder owner, String[] addresses,
            String[] destinations, String[] gateways) throws RemoteException {
        enforceCaller();
        if (owner == null || addresses == null || addresses.length == 0 || addresses.length > 32
                || destinations == null || gateways == null || destinations.length > 160
                || destinations.length != gateways.length) {
            throw new IllegalArgumentException("Invalid ZeroTier link configuration");
        }
        final var parsedAddresses = new ArrayList<LinkAddress>(addresses.length);
        for (String address : addresses) {
            final var parsed = new LinkAddress(address);
            if (parsed.getPrefixLength() == 0 || !isUsable(parsed.getAddress())) {
                throw new IllegalArgumentException("Invalid ZeroTier interface address");
            }
            parsedAddresses.add(parsed);
        }
        final var parsedRoutes = new ArrayList<RouteInfoParcel>(destinations.length);
        final var seen = new HashSet<IpPrefix>();
        for (int index = 0; index < destinations.length; index++) {
            final var destination = new IpPrefix(destinations[index]);
            if (destination.getPrefixLength() == 0 || !isUsable(destination.getAddress())
                    || !seen.add(destination) || gateways[index] == null) {
                throw new IllegalArgumentException("Invalid or duplicate ZeroTier route");
            }
            final var route = new RouteInfoParcel();
            route.destination = destination.toString();
            route.ifName = INTERFACE;
            route.nextHop = "";
            if (!gateways[index].isEmpty()) {
                final var gateway = InetAddresses.parseNumericAddress(gateways[index]);
                if (!isUsable(gateway)
                        || gateway.getAddress().length != destination.getAddress().getAddress().length
                        || parsedAddresses.stream().noneMatch(address ->
                                !address.getAddress().equals(gateway)
                                && new IpPrefix(address.getAddress(), address.getPrefixLength())
                                        .contains(gateway))) {
                    throw new IllegalArgumentException("Unreachable ZeroTier gateway");
                }
                route.nextHop = gateway.getHostAddress();
            }
            route.isLocalRoute = true;
            parsedRoutes.add(route);
        }

        final long identity = Binder.clearCallingIdentity();
        try {
            final INetd netd = netd();
            withdraw(netd);
            final Lease lease = new Lease(owner, () -> ownerDied(owner));
            owner.linkToDeath(lease.death, 0);
            mLease = lease;
            try {
                netd.networkAddInterface(INetd.LOCAL_NET_ID, INTERFACE);
                lease.attached = true;
                for (LinkAddress address : parsedAddresses) {
                    netd.interfaceAddAddress(INTERFACE, address.getAddress().getHostAddress(),
                            address.getPrefixLength());
                    lease.addresses.add(address);
                }
                for (RouteInfoParcel route : parsedRoutes) {
                    netd.networkAddRouteParcel(INetd.LOCAL_NET_ID, route);
                    lease.routes.add(route);
                }
            } catch (RemoteException | RuntimeException failure) {
                try {
                    withdraw(netd);
                } catch (RemoteException | RuntimeException cleanup) {
                    failure.addSuppressed(cleanup);
                }
                throw failure;
            }
        } finally {
            Binder.restoreCallingIdentity(identity);
        }
    }

    @Override
    public synchronized void clear(IBinder owner) throws RemoteException {
        enforceCaller();
        if (mLease == null || !mLease.owner.equals(owner)) return;
        final long identity = Binder.clearCallingIdentity();
        try {
            withdraw(netd());
        } finally {
            Binder.restoreCallingIdentity(identity);
        }
    }

    private synchronized void ownerDied(IBinder owner) {
        if (mLease == null || !mLease.owner.equals(owner)) return;
        try {
            withdraw(netd());
        } catch (RemoteException | RuntimeException failure) {
            Slog.w(TAG, "Could not withdraw ZeroTier routes after daemon death", failure);
        }
    }

    private void withdraw(INetd netd) throws RemoteException {
        final Lease lease = mLease;
        if (lease == null) return;
        for (int i = lease.routes.size() - 1; i >= 0; i--) {
            try {
                netd.networkRemoveRouteParcel(INetd.LOCAL_NET_ID, lease.routes.get(i));
            } catch (ServiceSpecificException error) {
                if (!alreadyGone(error)) throw error;
            }
            lease.routes.remove(i);
        }
        for (int i = lease.addresses.size() - 1; i >= 0; i--) {
            final LinkAddress address = lease.addresses.get(i);
            try {
                netd.interfaceDelAddress(INTERFACE, address.getAddress().getHostAddress(),
                        address.getPrefixLength());
            } catch (ServiceSpecificException error) {
                if (!alreadyGone(error) && error.errorCode != OsConstants.EADDRNOTAVAIL) throw error;
            }
            lease.addresses.remove(i);
        }
        if (lease.attached) {
            try {
                netd.networkRemoveInterface(INetd.LOCAL_NET_ID, INTERFACE);
            } catch (ServiceSpecificException error) {
                if (!alreadyGone(error)) throw error;
            }
        }
        lease.owner.unlinkToDeath(lease.death, 0);
        mLease = null;
    }

    private static boolean isUsable(java.net.InetAddress address) {
        return !address.isAnyLocalAddress() && !address.isLoopbackAddress()
                && !address.isLinkLocalAddress() && !address.isMulticastAddress();
    }

    private static boolean alreadyGone(ServiceSpecificException error) {
        return error.errorCode == OsConstants.ENODEV || error.errorCode == OsConstants.ENOENT
                || error.errorCode == OsConstants.ESRCH;
    }
}
