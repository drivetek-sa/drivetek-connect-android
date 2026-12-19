package sa.drivetek.connect.tethering

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.util.Log
import androidx.preference.PreferenceManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import rikka.shizuku.Shizuku
import sa.drivetek.connect.BuildConfig
import sa.drivetek.connect.util.TunnelManager
import sa.drivetek.connect.util.TunnelState
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * "Share VPN via Tethering": lets Wi-Fi hotspot and USB-tethered devices use the active tunnel
 * (see [TetheringUserService] for how the shell helper routes them into a test-network TUN).
 *
 * This class owns the app-side lifecycle:
 *  - when the toggle is on and the tunnel is fully connected, it asks the helper for the test-
 *    network TUN descriptor and attaches it to the running tunnel (the Go backend carries that
 *    traffic through the same WireGuard device, peers, routes and DNS proxy);
 *  - when the tunnel disconnects, it detaches the TUN from the backend (the helper keeps the TUN
 *    open, so tethered clients are blocked instead of leaking to cellular/Wi-Fi);
 *  - when the toggle is turned off, it asks the helper to stop tethering and remove the TUN.
 */
class TetheringShareManager(
    context: Context,
    private val tunnelManager: TunnelManager,
) {
    private val tag = "TetheringShare"
    private val appContext = context.applicationContext
    private val prefs: SharedPreferences = PreferenceManager.getDefaultSharedPreferences(appContext)

    private val worker = ScheduledThreadPoolExecutor(1) { runnable ->
        Thread(runnable, "TetheringShare").apply { isDaemon = true }
    }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val retryScheduled = AtomicBoolean(false)

    // Everything below is touched only on the worker thread, except where noted.
    @Volatile private var latestState: TunnelState = tunnelManager.tunnelState.value
    private var service: ITetheringService? = null
    private var connection: ServiceConnection? = null
    /** The tethering TUN is currently attached to the tunnel backend. */
    private var attached = false
    /** The helper owns a test-network route (TUN published and tethering restarted on it). */
    private var routeActive = false
    /** Told to the helper; if this app process dies, the helper releases the route and exits. */
    private val appToken = Binder()

    private val prefsListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == PREF_KEY) scheduleReconcile()
    }

    fun start() {
        prefs.registerOnSharedPreferenceChangeListener(prefsListener)
        scope.launch {
            tunnelManager.tunnelState.collect { state ->
                latestState = state
                scheduleReconcile()
            }
        }
        runCatching {
            Shizuku.addBinderReceivedListenerSticky { scheduleReconcile() }
            Shizuku.addBinderDeadListener { scheduleReconcile() }
            Shizuku.addRequestPermissionResultListener { _, _ -> scheduleReconcile() }
        }
    }

    /**
     * Called when the user turns the toggle on. Requests the Shizuku permission if it can, or
     * returns a message explaining what is missing. Returns null when nothing needs to be said.
     */
    fun onUserEnabled(): Int? {
        if (Build.VERSION.SDK_INT < MIN_ANDROID_API) return MSG_UNSUPPORTED
        val ready = runCatching { Shizuku.pingBinder() }.getOrDefault(false)
        if (!ready) return MSG_SHIZUKU_NOT_RUNNING
        if (Shizuku.isPreV11() || Shizuku.getVersion() < MIN_SHIZUKU_VERSION) return MSG_SHIZUKU_TOO_OLD
        if (Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED) {
            if (Shizuku.shouldShowRequestPermissionRationale()) return MSG_SHIZUKU_PERMISSION
            runCatching { Shizuku.requestPermission(REQUEST_PERMISSION_CODE) }
            return MSG_SHIZUKU_PERMISSION_REQUESTED
        }
        scheduleReconcile()
        return null
    }

    private fun isShizukuReady(): Boolean = runCatching {
        Build.VERSION.SDK_INT >= MIN_ANDROID_API &&
            Shizuku.pingBinder() && !Shizuku.isPreV11() && Shizuku.getVersion() >= MIN_SHIZUKU_VERSION &&
            Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
    }.getOrDefault(false)

    private fun scheduleReconcile() {
        runCatching { worker.execute { reconcile() } }
    }

    private fun scheduleRetry() {
        if (Build.VERSION.SDK_INT < MIN_ANDROID_API) return
        if (!retryScheduled.compareAndSet(false, true)) return
        runCatching {
            worker.schedule({ retryScheduled.set(false); reconcile() }, RETRY_DELAY_MS, TimeUnit.MILLISECONDS)
        }
    }

    private fun reconcile() {
        try {
            val enabled = prefs.getBoolean(PREF_KEY, false)
            if (TetheringSharePolicy.shouldAttach(enabled, latestState)) {
                attachIfNeeded()
            } else {
                detachIfAttached()
                if (!enabled) releaseRoute()
            }
        } catch (error: Throwable) {
            Log.e(tag, "Reconcile failed", error)
            scheduleRetry()
        }
    }

    private fun attachIfNeeded() {
        if (attached) return
        val svc = boundService()
        if (svc == null) {
            // Not ready yet (Shizuku or permission): the Shizuku listeners wake us when it is.
            if (isShizukuReady()) scheduleRetry()
            return
        }
        val dnsServers = tunnelManager.currentVpnDnsServers().toTypedArray()
        val fd: ParcelFileDescriptor = try {
            svc.acquire(dnsServers, appToken) ?: run { scheduleRetry(); return }
        } catch (error: Throwable) {
            Log.w(tag, "Tethering helper acquire failed", error)
            dropConnection()
            scheduleRetry()
            return
        }
        routeActive = true
        // attachTetherDevice takes ownership of the descriptor in every case.
        attached = tunnelManager.attachTetherDevice(fd.detachFd())
        if (!attached) scheduleRetry()
    }

    private fun detachIfAttached() {
        if (!attached) return
        tunnelManager.detachTetherDevice()
        attached = false
    }

    private fun releaseRoute() {
        if (!routeActive && !attached) return
        detachIfAttached()
        val svc = boundService()
        if (svc == null) {
            // Keep the route until the helper can stop tethering, so clients stay blocked.
            if (isShizukuReady()) scheduleRetry()
            return
        }
        try {
            when (svc.release()) {
                ITetheringService.RELEASE_OK -> routeActive = false
                // Tethering could not be confirmed stopped; keep the route so clients stay blocked.
                else -> scheduleRetry()
            }
        } catch (error: Throwable) {
            Log.w(tag, "Tethering helper release failed", error)
            dropConnection()
            scheduleRetry()
        }
    }

    private fun boundService(): ITetheringService? {
        val current = service
        if (current != null) {
            if (runCatching { current.asBinder().isBinderAlive }.getOrDefault(false)) return current
            service = null
            connection = null
        }
        // A bind is already in flight; onServiceConnected will run reconcile again.
        if (connection != null) return null
        if (!isShizukuReady()) return null
        val args = userServiceArgs()
        val conn = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
                val self = this
                runCatching {
                    worker.execute {
                        if (connection === self) {
                            service = binder?.let { ITetheringService.Stub.asInterface(it) }
                            reconcile()
                        }
                    }
                }
            }

            override fun onServiceDisconnected(name: ComponentName?) {
                val self = this
                runCatching {
                    worker.execute {
                        if (connection === self) {
                            service = null
                            connection = null
                            routeGoneAfterHelperDeath()
                        }
                    }
                }
            }

            override fun onBindingDied(name: ComponentName?) {
                onServiceDisconnected(name)
            }
        }
        connection = conn
        return try {
            Shizuku.bindUserService(args, conn)
            null
        } catch (error: Throwable) {
            Log.w(tag, "Unable to bind the tethering helper", error)
            connection = null
            null
        }
    }

    /** The helper process (and with it its test network) is gone; start over on a new helper. */
    private fun routeGoneAfterHelperDeath() {
        detachIfAttached()
        routeActive = false
        scheduleReconcile()
    }

    private fun dropConnection() {
        val conn = connection
        connection = null
        service = null
        if (conn != null) {
            runCatching { Shizuku.unbindUserService(userServiceArgs(), conn, false) }
        }
    }

    private fun userServiceArgs(): Shizuku.UserServiceArgs = Shizuku.UserServiceArgs(
        ComponentName(appContext.packageName, TetheringUserService::class.java.name)
    )
        .tag(USER_SERVICE_TAG)
        .daemon(true)
        .processNameSuffix("tethering")
        .debuggable(BuildConfig.DEBUG)
        .version(USER_SERVICE_VERSION)

    companion object {
        const val PREF_KEY = "tetheringShareEnabled"
        const val REQUEST_PERMISSION_CODE = 4701
        const val MSG_SHIZUKU_NOT_RUNNING = 1
        const val MSG_SHIZUKU_TOO_OLD = 2
        const val MSG_SHIZUKU_PERMISSION = 3
        const val MSG_SHIZUKU_PERMISSION_REQUESTED = 4
        const val MSG_UNSUPPORTED = 5

        /** Test-network-based tethering needs Android 13 or newer. */
        const val MIN_ANDROID_API = 33

        /** Shizuku server version that provides the UserService Context constructor. */
        const val MIN_SHIZUKU_VERSION = 13
        private const val USER_SERVICE_TAG = "drivetek-tethering"
        private const val USER_SERVICE_VERSION = 1
        private const val RETRY_DELAY_MS = 2_000L
    }
}

object TetheringSharePolicy {
    /** The tethering TUN is attached to the tunnel only while the tunnel is fully connected. */
    fun shouldAttach(enabled: Boolean, state: TunnelState): Boolean =
        enabled && state.isFullyConnected
}
