package sa.drivetek.connect.tethering;

import android.os.IBinder;
import android.os.ParcelFileDescriptor;

/**
 * Runs inside the Shizuku user service process (shell or root, never the app's own UID).
 *
 * It publishes an Android test network backed by a kernel TUN and asks tethering to prefer test
 * networks as its upstream, so Wi-Fi hotspot and USB-tethered clients are forwarded into that
 * TUN. The app's tunnel attaches the TUN descriptor and carries its packets through the active
 * Drivetek Connect tunnel.
 */
interface ITetheringService {
    /** release(): tethering was stopped and the test network is gone. */
    const int RELEASE_OK = 0;
    /** release(): tethering could not be confirmed stopped; the route is kept to fail closed. */
    const int RELEASE_STOP_UNCONFIRMED = 1;

    /**
     * Makes sure the test network TUN exists, tethering prefers it and any active hotspot or USB
     * tethering is using it. Returns a descriptor to attach to the tunnel, or null on failure
     * (after failing closed: no tethered client is left on an unprotected upstream).
     *
     * @param dnsServers DNS servers to advertise on the test network, matching the VPN's DNS.
     * @param appToken   binder owned by the app process; if it dies, the helper releases the route.
     */
    @nullable ParcelFileDescriptor acquire(in String[] dnsServers, IBinder appToken) = 1;

    /**
     * Stops any active tethering and then removes the test network and the test-network
     * preference. Safe to call when nothing is owned.
     */
    int release() = 2;

    /** Called by Shizuku when the service is removed; cleans up and exits the process. */
    void destroy() = 16777114;
}
