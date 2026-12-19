# Drivetek Connect for Android: network handoff recovery

## [TECH_STACK]

Existing Kotlin Android VpnService and network callbacks, app-local Unix socket, and the bundled olm backend. No dependency changes.

## [SYSTEM_FLOW]

1. The selected underlying network changes while the tunnel is running.
2. Coalesce transition callbacks and ask the active backend to rebind its UDP socket and reinitiate peer reachability, without replacing the VPN interface.
3. Observe the first successful request to the private DAV proxy and compare against stock 1.7.1 on the same emulator.

## [ARCHITECTURE]

`SystemDnsMonitor` detects changes in the selected physical network independently of DNS changes. It coalesces callbacks for 750 ms and cancels pending work when the network disappears or monitoring stops. `TunnelManager` serializes the local `POST /rebind` request with VPN lifecycle operations and logs the outcome without request details. No route ACL, DNS, split-tunnel, Always-On, or server policy changed.

## [ORPHANS & PENDING]

No Android items pending. The affected JVM tests passed, and the signed 1.8 APK logged 16 successful socket rebinds without restarting the VPN in eight Android emulator cycles. The initial Wi-Fi-to-LTE DAV request timed out once on stock 1.7.1 and never on 1.8; the slowest recovery fell from 13.3 s to 2.73 s in this sample. iOS packet-tunnel behavior is outside the Android fix.
