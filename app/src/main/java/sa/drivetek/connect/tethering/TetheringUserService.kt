package sa.drivetek.connect.tethering

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkAddress
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.TetheringManager
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.util.Log
import androidx.annotation.Keep
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.net.InetAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Shizuku user service (runs as shell, or root when Shizuku was started that way).
 *
 * Rootless tethering relies on three Android platform features that are only reachable with shell
 * privileges:
 *  - TestNetworkManager creates a real kernel TUN that is published as a test network.
 *  - TetheringManager.setPreferTestNetworks(true) makes Android choose a test network as the
 *    tethering upstream instead of mobile data or Wi-Fi.
 *  - TetheringManager's event callbacks tell us which downstreams are active and which upstream
 *    Android actually selected, so we can fail closed if it is not our TUN.
 *
 * Android keeps doing DHCP, NAT, forwarding and the downstream DNS service for hotspot and USB
 * tethering; it just forwards that traffic to our TUN instead of a physical network. The app's
 * tunnel attaches a duplicate of the TUN descriptor and carries its packets through WireGuard
 * with the tunnel's existing peers, routes (private resources, exit node) and DNS.
 *
 * The test network TUN is owned by this process. The app may come and go (VPN connect/disconnect);
 * while the TUN stays open but nothing reads it, tethered clients are blocked rather than leaked.
 */
@Keep
class TetheringUserService(context: Context) : ITetheringService.Stub() {

    private data class Tethered(val type: Int, val name: String)

    private val shellContext: Context by lazy { ShellContextCompat.create(context) }
    private val connectivityManager: ConnectivityManager by lazy {
        shellContext.getSystemService(ConnectivityManager::class.java)
            ?: error("ConnectivityManager is unavailable")
    }

    // Hidden framework APIs are reached through reflection; this process is not subject to hidden
    // API restrictions, so the calls work on every Android version the feature supports.
    private class Framework(private val shellContext: Context) {
        @Suppress("DEPRECATION")
        val tetheringManager: Any = (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.BAKLAVA) {
            shellContext.getSystemService(TetheringManager::class.java)
        } else {
            shellContext.getSystemService(Context.TETHERING_SERVICE)
        }) ?: error("TetheringManager is unavailable")

        val testNetworkManager: Any =
            shellContext.getSystemService("test_network") ?: error("TestNetworkManager is unavailable")

        val eventCallbackClass: Class<*> = Class.forName("android.net.TetheringManager\$TetheringEventCallback")
        val tetheringInterfaceClass: Class<*> = Class.forName("android.net.TetheringInterface")
        val tetheringRequestClass: Class<*> = Class.forName("android.net.TetheringManager\$TetheringRequest")
        val tetheringRequestBuilderClass: Class<*> =
            Class.forName("android.net.TetheringManager\$TetheringRequest\$Builder")
        val startCallbackClass: Class<*> = Class.forName("android.net.TetheringManager\$StartTetheringCallback")
        val stopCallbackClass: Class<*>? =
            runCatching { Class.forName("android.net.TetheringManager\$StopTetheringCallback") }.getOrNull()

        val getType: Method = tetheringInterfaceClass.getMethod("getType")
        val getInterface: Method = tetheringInterfaceClass.getMethod("getInterface")
        val registerCallback: Method = tetheringManager.javaClass.getMethod(
            "registerTetheringEventCallback", Executor::class.java, eventCallbackClass,
        )
        val unregisterCallback: Method = tetheringManager.javaClass.getMethod(
            "unregisterTetheringEventCallback", eventCallbackClass,
        )
        val setPrefer: Method = tetheringManager.javaClass.getMethod("setPreferTestNetworks", java.lang.Boolean.TYPE)
        val start: Method = tetheringManager.javaClass.getMethod(
            "startTethering", tetheringRequestClass, Executor::class.java, startCallbackClass,
        )
        val stopRequest: Method? = if (stopCallbackClass != null) {
            runCatching {
                tetheringManager.javaClass.getMethod(
                    "stopTethering", tetheringRequestClass, Executor::class.java, stopCallbackClass,
                )
            }.getOrNull()
        } else null
        val stopType: Method? =
            runCatching { tetheringManager.javaClass.getMethod("stopTethering", Integer.TYPE) }.getOrNull()

        val createTun: Method = testNetworkManager.javaClass.getMethod(
            "createTunInterface", Array<LinkAddress>::class.java,
        )
        val setupTestNetwork: Method = testNetworkManager.javaClass.getMethod(
            "setupTestNetwork", LinkProperties::class.java, java.lang.Boolean.TYPE, IBinder::class.java,
        )
        val teardownTestNetwork: Method = testNetworkManager.javaClass.getMethod(
            "teardownTestNetwork", Network::class.java,
        )
        val linkAddressFromCidr: java.lang.reflect.Constructor<*> =
            LinkAddress::class.java.getDeclaredConstructor(String::class.java).apply { isAccessible = true }

        fun tetheringRequest(type: Int): Any {
            val builder = tetheringRequestBuilderClass.getConstructor(Integer.TYPE).newInstance(type)
            return tetheringRequestBuilderClass.getMethod("build").invoke(builder)
        }
    }

    private val framework: Framework by lazy { Framework(shellContext) }
    private val classLoader: ClassLoader get() = javaClass.classLoader

    /** Guards [tethered], [upstream] and the route fields. Callbacks only touch these. */
    private val lock = Object()
    /** Serializes operations that wait for callbacks (acquire, release, upstream checks). */
    private val opLock = Any()
    /** Never blocks: framework callbacks are delivered here. */
    private val callbacks: java.util.concurrent.ExecutorService = Executors.newSingleThreadExecutor { r ->
        Thread(r, "DrivetekTethering-callbacks").apply { isDaemon = true }
    }
    /** Runs the fail-closed checks triggered by callbacks. */
    private val ops: java.util.concurrent.ExecutorService = Executors.newSingleThreadExecutor { r ->
        Thread(r, "DrivetekTethering-ops").apply { isDaemon = true }
    }

    // Route state, guarded by lock.
    private var tun: ParcelFileDescriptor? = null
    private var interfaceName: String? = null
    private var publishedNetwork: Network? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private var interfacesKnown = false
    private var tethered: List<Tethered> = emptyList()
    private var upstream: Network? = null
    private var appDeathRecipient: IBinder.DeathRecipient? = null
    private var appToken: IBinder? = null
    private var registered = false

    private val eventCallback: Any by lazy {
        Proxy.newProxyInstance(classLoader, arrayOf(framework.eventCallbackClass)) { proxy, method, args ->
            when (method.name) {
                "onTetheredInterfacesChanged" -> {
                    onTetheredInterfacesChanged(args?.firstOrNull())
                    null
                }
                "onUpstreamChanged" -> {
                    onUpstreamChanged(args?.firstOrNull() as? Network)
                    null
                }
                "equals" -> proxy === args?.firstOrNull()
                "hashCode" -> System.identityHashCode(proxy)
                "toString" -> "DrivetekTetheringEventCallback"
                else -> null
            }
        }
    }

    private fun ensureRegistered() {
        synchronized(lock) {
            if (registered) return
            framework.registerCallback.invoke(framework.tetheringManager, callbacks, eventCallback)
            registered = true
        }
    }

    // MARK: - ITetheringService

    override fun acquire(dnsServers: Array<out String>?, token: IBinder?): ParcelFileDescriptor? {
        synchronized(opLock) {
            try {
                ensureRegistered()
                watchApp(token)
                val iface = ensureRoute(dnsServers?.toList().orEmpty())
                if (iface == null) {
                    failClosed()
                    return null
                }
                val types = activeTypes()
                if (types == null) {
                    Log.w(TAG, "Unable to read the active tethering types")
                    failClosed()
                    return null
                }
                if (types.isNotEmpty() && !ensureTetheringUsesRoute(iface, types)) {
                    Log.w(TAG, "Tethering could not be moved to the VPN route")
                    failClosed()
                    return null
                }
                val fd = synchronized(lock) { tun }
                if (fd == null) return null
                Log.i(TAG, "Tethering route ready on $iface (active types: $types)")
                return fd
            } catch (error: Throwable) {
                Log.e(TAG, "Unable to prepare the tethering route", error)
                failClosed()
                return null
            }
        }
    }

    override fun release(): Int {
        synchronized(opLock) {
            val hasSession = synchronized(lock) { tun != null }
            if (!hasSession) {
                // Nothing owned by this process. Just make sure an earlier helper process did not
                // leave the test-network preference behind; do not touch tethering the user
                // enabled normally.
                runCatching { ensureRegistered(); framework.setPrefer.invoke(framework.tetheringManager, false) }
                return RELEASE_OK
            }
            if (!stopTetheringTypes()) {
                Log.e(TAG, "release: tethering stop unconfirmed; keeping the protected route")
                return RELEASE_STOP_UNCONFIRMED
            }
            cleanupRoute()
            Log.i(TAG, "Tethering route released")
            return RELEASE_OK
        }
    }

    override fun destroy() {
        Log.i(TAG, "Destroying tethering service")
        runCatching { release() }.onFailure { Log.w(TAG, "Cleanup on destroy failed", it) }
        runCatching { if (registered) framework.unregisterCallback.invoke(framework.tetheringManager, eventCallback) }
        callbacks.shutdownNow()
        ops.shutdownNow()
        System.exit(0)
    }

    /** Releasing the route is the safe response when the app process that owns the VPN dies. */
    private fun watchApp(token: IBinder?) {
        if (token == null) return
        synchronized(lock) {
            if (appToken === token) return
            val previous = appToken
            val previousRecipient = appDeathRecipient
            appToken = token
            val recipient = IBinder.DeathRecipient {
                Log.i(TAG, "App process died; releasing tethering route")
                runCatching { release() }
                System.exit(0)
            }
            appDeathRecipient = recipient
            if (previous != null && previousRecipient != null) {
                runCatching { previous.unlinkToDeath(previousRecipient, 0) }
            }
            runCatching { token.linkToDeath(recipient, 0) }.onFailure {
                appToken = null
                appDeathRecipient = null
            }
        }
    }

    // MARK: - Framework callbacks (callbacks thread)

    private fun onTetheredInterfacesChanged(raw: Any?) {
        val list = parseTethered(raw)
        synchronized(lock) {
            tethered = list
            interfacesKnown = true
            lock.notifyAll()
        }
        ops.execute { verifyUpstream() }
    }

    private fun onUpstreamChanged(network: Network?) {
        synchronized(lock) {
            upstream = network
            lock.notifyAll()
        }
        ops.execute { verifyUpstream() }
    }

    private fun parseTethered(raw: Any?): List<Tethered> {
        val set = raw as? Set<*> ?: return emptyList()
        return set.mapNotNull { item ->
            runCatching {
                Tethered(
                    framework.getType.invoke(item) as Int,
                    framework.getInterface.invoke(item) as String,
                )
            }.getOrNull()
        }
    }

    /**
     * Fail-closed check: whenever Android reports a concrete tethering upstream that is not our TUN
     * while a downstream is tethered, stop that tethering immediately so clients never stay on an
     * unprotected upstream.
     */
    private fun verifyUpstream() {
        synchronized(opLock) {
            val iface = synchronized(lock) {
                if (interfaceName == null || tethered.isEmpty()) return
                interfaceName
            } ?: return
            val network = synchronized(lock) { upstream } ?: return
            val name = resolveInterfaceName(network) ?: return
            if (name != iface) {
                Log.w(TAG, "Tethering upstream $name is not the VPN route $iface; stopping tethering")
                stopTetheringTypes()
            }
        }
    }

    // MARK: - Route creation

    /** Creates the test network TUN if needed and returns its interface name. */
    private fun ensureRoute(dnsServers: List<String>): String? {
        synchronized(lock) {
            val existing = interfaceName
            if (tun != null && existing != null) return existing
        }
        framework.setPrefer.invoke(framework.tetheringManager, true)
        val address = framework.linkAddressFromCidr.newInstance(TETHER_IPV4_CIDR) as LinkAddress
        val addresses = arrayOf(address)
        val testInterface = framework.createTun.invoke(framework.testNetworkManager, addresses as Any)
            ?: return null
        val fd = testInterface.javaClass.getMethod("getFileDescriptor").invoke(testInterface) as ParcelFileDescriptor
        val iface = testInterface.javaClass.getMethod("getInterfaceName").invoke(testInterface) as String
        synchronized(lock) {
            tun = fd
            interfaceName = iface
            publishedNetwork = null
        }
        Log.i(TAG, "Created test network TUN $iface")

        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
                if (linkProperties.interfaceName != iface) return
                synchronized(lock) {
                    publishedNetwork = network
                    lock.notifyAll()
                }
            }
        }
        connectivityManager.requestNetwork(testNetworkRequest(), callback)
        synchronized(lock) { networkCallback = callback }

        val linkProperties = LinkProperties().apply {
            interfaceName = iface
            setLinkAddresses(listOf(address))
            val resolved = dnsServers.mapNotNull { server ->
                runCatching { InetAddress.getByName(server) }.getOrNull()
            }
            if (resolved.isNotEmpty()) setDnsServers(resolved)
        }
        // The lifetime token is a Binder owned by this process: if the helper process dies, Android
        // tears the test network down rather than leaving a stale published network behind.
        val token = Binder()
        framework.setupTestNetwork.invoke(framework.testNetworkManager, linkProperties, true, token)

        val published = synchronized(lock) {
            awaitLocked(TEST_NETWORK_TIMEOUT_MS) { publishedNetwork != null }
        }
        if (!published) {
            Log.e(TAG, "Android did not publish the test network on $iface")
            return null
        }
        Log.i(TAG, "Test network published on $iface")
        return iface
    }

    private fun testNetworkRequest(): NetworkRequest = NetworkRequest.Builder()
        .addTransportType(TRANSPORT_TEST)
        .removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
        .removeCapability(NetworkCapabilities.NET_CAPABILITY_TRUSTED)
        .build()

    private fun cleanupRoute() {
        val callback: ConnectivityManager.NetworkCallback?
        val network: Network?
        val fd: ParcelFileDescriptor?
        synchronized(lock) {
            callback = networkCallback
            network = publishedNetwork
            fd = tun
            networkCallback = null
            publishedNetwork = null
            tun = null
            interfaceName = null
        }
        if (callback != null) runCatching { connectivityManager.unregisterNetworkCallback(callback) }
        if (network != null) {
            runCatching { framework.teardownTestNetwork.invoke(framework.testNetworkManager, network) }
                .onFailure { Log.w(TAG, "Unable to tear down the test network", it) }
        }
        runCatching { fd?.close() }
        runCatching { framework.setPrefer.invoke(framework.tetheringManager, false) }
            .onFailure { Log.w(TAG, "Unable to clear test network preference", it) }
    }

    // MARK: - Tethering Manager operations

    /** Active downstream types, waiting briefly for the first callback snapshot. Null if unknown. */
    private fun activeTypes(): List<Int>? {
        return synchronized(lock) {
            if (!interfacesKnown) awaitLocked(CALLBACK_TIMEOUT_MS) { interfacesKnown }
            if (interfacesKnown) tethered.map { it.type }.distinct() else null
        }
    }

    /**
     * Restarts the active downstreams if Android is not already using our test network as their
     * upstream, and verifies the new upstream. Android only evaluates the test-network preference
     * when tethering (re)starts, so an already running hotspot/USB session must be restarted.
     */
    private fun ensureTetheringUsesRoute(iface: String, types: List<Int>): Boolean {
        var current = synchronized(lock) { upstream }
        if (current == null) {
            // Android reports the current upstream right after the callback is registered.
            synchronized(lock) {
                if (awaitLocked(UPSTREAM_WAIT_MS) { upstream != null }) current = upstream
            }
            if (current != null && resolveInterfaceName(current) == iface) {
                Log.i(TAG, "Tethering already uses $iface")
                return true
            }
        }
        if (current != null && resolveInterfaceName(current) == iface) {
            Log.i(TAG, "Tethering already uses $iface")
            return true
        }
        // An existing session may still be latched to its old physical upstream: restart it so
        // Android applies the test-network preference while choosing the new upstream.
        if (!stopTetheringTypes()) return false
        synchronized(lock) { upstream = null }
        for (type in types) {
            if (!startTetheringTypeAndVerify(type, iface)) return false
        }
        return true
    }

    private fun startTetheringTypeAndVerify(type: Int, iface: String): Boolean {
        var attempt = 0
        while (attempt < MAX_UPSTREAM_ATTEMPTS) {
            attempt++
            if (!startTetheringType(type)) {
                Log.w(TAG, "startTethering($type) failed")
                return false
            }
            if (!awaitLockedCondition(CALLBACK_TIMEOUT_MS) { tethered.any { it.type == type } }) {
                Log.w(TAG, "Tethering type $type did not become active")
                return false
            }
            if (awaitUpstreamMatches(iface, UPSTREAM_TIMEOUT_MS)) {
                Log.i(TAG, "Tethering type $type now uses $iface")
                return true
            }
            Log.w(TAG, "Tethering type $type did not select $iface (attempt $attempt)")
            requestStopTethering(type)
            if (!awaitLockedCondition(CALLBACK_TIMEOUT_MS) { tethered.none { it.type == type } }) {
                return false
            }
            synchronized(lock) { upstream = null }
        }
        return false
    }

    private fun startTetheringType(type: Int): Boolean {
        val request = framework.tetheringRequest(type)
        val latch = CountDownLatch(1)
        val result = AtomicInteger(-1)
        val callbackClass = framework.startCallbackClass
        val callback = Proxy.newProxyInstance(classLoader, arrayOf(callbackClass)) { proxy, method, args ->
            when (method.name) {
                "onTetheringStarted" -> {
                    result.set(TETHER_ERROR_NO_ERROR)
                    latch.countDown()
                    null
                }
                "onTetheringFailed" -> {
                    result.set((args?.firstOrNull() as? Number)?.toInt() ?: TETHER_ERROR_INTERNAL_ERROR)
                    latch.countDown()
                    null
                }
                "equals" -> proxy === args?.firstOrNull()
                "hashCode" -> System.identityHashCode(proxy)
                "toString" -> "DrivetekStartTetheringCallback"
                else -> null
            }
        }
        return try {
            framework.start.invoke(framework.tetheringManager, request, callbacks, callback)
            if (!latch.await(CALLBACK_TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
                Log.w(TAG, "startTethering($type) timed out")
                false
            } else {
                if (result.get() != TETHER_ERROR_NO_ERROR) {
                    Log.w(TAG, "startTethering($type) failed with ${result.get()}")
                }
                result.get() == TETHER_ERROR_NO_ERROR
            }
        } catch (error: Throwable) {
            Log.e(TAG, "startTethering($type) threw", error)
            false
        }
    }

    private fun requestStopTethering(type: Int) {
        val stopRequest = framework.stopRequest
        val stopCallbackClass = framework.stopCallbackClass
        if (stopRequest != null && stopCallbackClass != null) {
            try {
                val callback = Proxy.newProxyInstance(classLoader, arrayOf(stopCallbackClass)) { proxy, method, args ->
                    when (method.name) {
                        "equals" -> proxy === args?.firstOrNull()
                        "hashCode" -> System.identityHashCode(proxy)
                        "toString" -> "DrivetekStopTetheringCallback"
                        else -> null
                    }
                }
                stopRequest.invoke(framework.tetheringManager, framework.tetheringRequest(type), callbacks, callback)
                return
            } catch (error: Throwable) {
                Log.w(TAG, "stopTethering(request) failed, trying the legacy call", error)
            }
        }
        try {
            framework.stopType?.invoke(framework.tetheringManager, type)
                ?: Log.w(TAG, "No stopTethering method is available")
        } catch (error: Throwable) {
            Log.w(TAG, "stopTethering($type) failed", error)
        }
    }

    /** Stops all active downstream types and waits until Android reports them gone. */
    private fun stopTetheringTypes(): Boolean {
        val known = synchronized(lock) {
            if (!interfacesKnown) awaitLocked(CALLBACK_TIMEOUT_MS) { interfacesKnown }
            interfacesKnown
        }
        if (!known) {
            // Android never reported its tethered interfaces; stop every type and require a
            // confirmed empty list before releasing the protected route.
            ALL_TYPES.forEach { requestStopTethering(it) }
            return awaitLockedCondition(CALLBACK_TIMEOUT_MS) { interfacesKnown && tethered.isEmpty() }
        }
        val toStop = synchronized(lock) { tethered.map { it.type }.distinct() }
        if (toStop.isEmpty()) return true
        toStop.forEach { requestStopTethering(it) }
        return awaitLockedCondition(CALLBACK_TIMEOUT_MS) { tethered.isEmpty() }
    }

    /** Stops whatever is still tethered and releases the route only if that is confirmed. */
    private fun failClosed() {
        if (stopTetheringTypes()) {
            if (synchronized(lock) { tun != null }) cleanupRoute()
        } else {
            Log.e(TAG, "Fail closed: tethering stop unconfirmed; keeping the test network to block clients")
        }
    }

    private fun awaitLockedCondition(timeoutMs: Long, condition: () -> Boolean): Boolean =
        synchronized(lock) { awaitLocked(timeoutMs, condition) }

    /** Must be called while holding [lock]. */
    private fun awaitLocked(timeoutMs: Long, condition: () -> Boolean): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!condition()) {
            val left = deadline - System.currentTimeMillis()
            if (left <= 0) return false
            try {
                lock.wait(left)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return false
            }
        }
        return true
    }

    private fun awaitUpstreamMatches(iface: String, timeoutMs: Long): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (true) {
            val network = synchronized(lock) { upstream }
            if (network != null) {
                val name = runCatching { connectivityManager.getLinkProperties(network)?.interfaceName }.getOrNull()
                if (name == iface) return true
                if (!name.isNullOrBlank()) return false
            }
            val left = deadline - System.currentTimeMillis()
            if (left <= 0) return false
            try {
                synchronized(lock) { lock.wait(left.coerceAtMost(200)) }
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return false
            }
        }
    }

    private fun resolveInterfaceName(network: Network): String? {
        repeat(3) { attempt ->
            val name = runCatching { connectivityManager.getLinkProperties(network)?.interfaceName }.getOrNull()
            if (!name.isNullOrBlank()) return name
            if (attempt < 2) runCatching { Thread.sleep(100) }
        }
        return null
    }

    private companion object {
        const val TAG = "DrivetekTethering"
        /** Documentation range address; TestNetworkManager installs a default route for it. */
        const val TETHER_IPV4_CIDR = "192.0.2.2/24"
        const val TRANSPORT_TEST = 7
        val ALL_TYPES = listOf(TetheringManager.TETHERING_WIFI, 1 /* USB */)
        const val TETHER_ERROR_NO_ERROR = 0
        const val TETHER_ERROR_INTERNAL_ERROR = -1
        const val CALLBACK_TIMEOUT_MS = 10_000L
        const val UPSTREAM_TIMEOUT_MS = 5_000L
        const val UPSTREAM_WAIT_MS = 2_000L
        const val TEST_NETWORK_TIMEOUT_MS = 15_000L
        const val MAX_UPSTREAM_ATTEMPTS = 3
    }
}
