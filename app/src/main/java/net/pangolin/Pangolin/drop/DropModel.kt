package net.pangolin.Pangolin.drop

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.Settings
import android.util.Log
import android.webkit.MimeTypeMap
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import androidx.preference.PreferenceManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import net.pangolin.Pangolin.R
import net.pangolin.Pangolin.util.APIClient
import net.pangolin.Pangolin.util.AccountManager
import net.pangolin.Pangolin.util.AuthManager
import net.pangolin.Pangolin.util.LauncherResource
import net.pangolin.Pangolin.util.TunnelManager
import java.io.File
import java.io.InputStream
import java.net.URI
import java.net.UnknownHostException
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/** Where Drop stands, in the order the screen explains it. */
enum class DropPhase {
    /** Turned off in Settings. */
    OFF,
    SIGNED_OUT,
    DISCONNECTED,
    /** Looking for the org's drop resource. */
    SEARCHING,
    /** The org has no drop resource. */
    NOT_FOUND,
    READY,
}

@Serializable
data class DropReceived(val name: String, val location: String, val time: Long)

data class DropSending(val id: Long, val name: String, val inbox: String, val sent: Long, val size: Long)

data class DropState(
    /** SEARCHING until the loop first runs, so nothing reads the start as "off". */
    val phase: DropPhase = DropPhase.SEARCHING,
    /** This device's inbox. */
    val device: String = "",
    /** The other devices' inboxes, sorted; null until listed. */
    val inboxes: List<String>? = null,
    val received: List<DropReceived> = emptyList(),
    val sending: List<DropSending> = emptyList(),
    val error: String? = null,
)

/** A file picked to send, opened already: a share's read grant ends with its activity. */
class DropOutgoing(val name: String, val size: Long, val stream: InputStream)

/**
 * Drop on this phone: finds the org's drop resource, collects this device's inbox into
 * Downloads (every few seconds while the app is open, less often in the background) and sends
 * files to other devices. Runs while signed in, connected and turned on in Settings.
 */
class DropModel(
    private val context: Context,
    private val apiClient: APIClient,
    private val authManager: AuthManager,
    private val accountManager: AccountManager,
    private val tunnelManager: TunnelManager,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val prefs: SharedPreferences = PreferenceManager.getDefaultSharedPreferences(context)
    private val json = Json { ignoreUnknownKeys = true }

    private val _state = MutableStateFlow(DropState(received = loadHistory()))
    val state: StateFlow<DropState> = _state.asStateFlow()

    private val enabled = MutableStateFlow(prefs.getBoolean(KEY_ENABLED, true))
    private val inbox = MutableStateFlow(myInbox())

    // Kept here: SharedPreferences holds its listeners weakly.
    private val prefsListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        when (key) {
            KEY_ENABLED -> enabled.value = prefs.getBoolean(KEY_ENABLED, true)
            KEY_INBOX -> inbox.value = myInbox()
        }
    }

    @Volatile
    private var foreground = false
    @Volatile
    private var refreshInboxes = false
    private val kicks = Channel<Unit>(Channel.CONFLATED)
    private val sendIds = AtomicLong()
    private val notificationIds = AtomicInteger(NOTIFICATION_BASE)

    /** What the loop knows about the server for one user and org. */
    private class Session(val scope: String?) {
        var base: String? = null
        var client: DropClient? = null
        var discoveredAt = 0L
        var inboxReady = false
        var inboxesAt = 0L
        /** Files saved but not deleted from the server, so not downloaded again. */
        val skip = HashSet<String>()
        var lastError: String? = null
        /** The last `/.wait/` token for this inbox; "" asks for an answer at once. */
        var waitState = ""
        /** The files the last wait answer named ready, for the next round; null: check the inbox. */
        var waitReady: Set<String>? = null
        /** The server had no `/.wait/`: poll until then. */
        var noWaitUntil = 0L
    }

    private sealed interface WaitOutcome {
        class Answer(val result: DropClient.WaitResult) : WaitOutcome
        class Failed(val error: Exception) : WaitOutcome
        object Kicked : WaitOutcome
    }

    @Volatile
    private var session = Session(null)

    private val sink: DropClient.Sink by lazy {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            MediaStoreSink(context.contentResolver)
        } else {
            FileSink(legacyDir(), nio = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
        }
    }

    private data class Params(val enabled: Boolean, val inbox: String, val scope: String?, val connected: Boolean)

    /** Starts the loop. Call once, on the main thread. */
    fun start() {
        prefs.registerOnSharedPreferenceChangeListener(prefsListener)
        ProcessLifecycleOwner.get().lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onStart(owner: LifecycleOwner) {
                foreground = true
                kick()
            }

            override fun onStop(owner: LifecycleOwner) {
                foreground = false
            }
        })
        val userScope = combine(
            authManager.isAuthenticated,
            authManager.sessionExpired,
            authManager.currentOrg,
            accountManager.store.map { it.activeUserId },
        ) { authenticated, expired, org, userId ->
            if (authenticated && !expired && org != null) "$userId|${org.orgId}" else null
        }
        val connected = tunnelManager.tunnelState.map { it.isFullyConnected }
        scope.launch {
            combine(enabled, inbox, userScope, connected) { e, i, s, c -> Params(e, i, s, c) }
                .distinctUntilChanged()
                .collectLatest { run(it) }
        }
    }

    /** Runs the next round now. */
    fun kick() {
        kicks.trySend(Unit)
    }

    /** Runs the next round now and lists the inboxes again. */
    fun refresh() {
        refreshInboxes = true
        kick()
    }

    private suspend fun run(p: Params) {
        if (p.scope != session.scope || !p.enabled) {
            session.client?.cancel()
            session = Session(p.scope)
        }
        val s = session
        // A new inbox name needs creating on the server.
        s.inboxReady = false
        s.waitState = ""
        s.waitReady = null
        val stopped = when {
            !p.enabled -> DropPhase.OFF
            p.scope == null -> DropPhase.SIGNED_OUT
            !p.connected -> DropPhase.DISCONNECTED
            else -> null
        }
        if (stopped != null) {
            _state.update { it.copy(phase = stopped, device = p.inbox, inboxes = null, error = null) }
            return
        }
        _state.update { it.copy(device = p.inbox) }
        while (true) {
            round(s, p.inbox, p.scope!!.substringAfter('|'))
            pause(s, p.inbox)
        }
    }

    /** Waits a poll interval, or less if kicked. */
    private suspend fun sleep() {
        withTimeoutOrNull(if (foreground) POLL_MS else BACKGROUND_POLL_MS) { kicks.receive() }
    }

    /**
     * Waits for the next round. With the inbox ready on a server that has `/.wait/`, it holds a
     * wait until a file is ready there (or the hold passes) and leaves the ready files for the
     * round, in the foreground and background alike; otherwise it sleeps a poll interval. A kick
     * ends either at once.
     */
    private suspend fun pause(s: Session, me: String) {
        val client = s.client
        if (client == null || !s.inboxReady || System.currentTimeMillis() < s.noWaitUntil) {
            sleep()
            return
        }
        val outcome = coroutineScope {
            val call = async {
                try {
                    WaitOutcome.Answer(io(s, client) { client.wait(me, s.waitState) })
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    WaitOutcome.Failed(e)
                }
            }
            val kicked = async { kicks.receive() }
            select<WaitOutcome> {
                call.onAwait { kicked.cancel(); it }
                kicked.onAwait { call.cancel(); WaitOutcome.Kicked }
            }
        }
        when (outcome) {
            is WaitOutcome.Answer -> {
                s.waitState = outcome.result.state
                s.waitReady = outcome.result.ready.toSet()
            }
            WaitOutcome.Kicked -> s.waitReady = null
            is WaitOutcome.Failed -> {
                s.waitReady = null
                s.waitState = ""
                val e = outcome.error
                when {
                    e is DropClient.NoWaitException -> {
                        Log.i(TAG, "Drop: ${client.base} has no /.wait/; polling")
                        s.noWaitUntil = System.currentTimeMillis() + REDISCOVER_MS
                    }
                    e is DropClient.StatusException && e.code == 404 -> s.inboxReady = false
                    // Unreachable or failing: the next round reports it. Don't spin.
                    else -> sleep()
                }
            }
        }
    }

    private suspend fun round(s: Session, me: String, orgId: String) {
        val now = System.currentTimeMillis()
        val fg = foreground
        // In the background, an org without Drop is asked about rarely.
        val due = when {
            s.base != null -> REDISCOVER_MS
            fg -> RETRY_MISSING_MS
            else -> BACKGROUND_RETRY_MISSING_MS
        }
        if (s.discoveredAt == 0L || now - s.discoveredAt > due) {
            if (s.base == null) _state.update { it.copy(phase = DropPhase.SEARCHING) }
            try {
                val base = discover(orgId)
                s.discoveredAt = now
                if (base != s.base) {
                    Log.i(TAG, "Drop server: ${base ?: "none"}")
                    s.client?.cancel()
                    s.base = base
                    s.client = base?.let { DropClient(it) }
                    s.inboxReady = false
                    s.inboxesAt = 0
                    s.skip.clear()
                    _state.update { it.copy(inboxes = null) }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Try again in half a minute, or a few minutes in the background.
                s.discoveredAt = now - due + if (fg) 30_000 else BACKGROUND_RETRY_MS
                if (s.base == null) {
                    note(s, "Can't look for the drop resource: ${e.message ?: e.javaClass.simpleName}")
                    return
                }
            }
        }
        val client = s.client
        if (client == null) {
            _state.update { it.copy(phase = DropPhase.NOT_FOUND, inboxes = null, error = null) }
            return
        }
        // Filled as files are saved, and announced even when the round is canceled midway (the
        // IO child has finished by then), so a saved file is never fetched again unrecorded.
        val arrived = ArrayList<DropClient.Arrival>()
        try {
            if (!s.inboxReady) {
                io(s, client) { client.makeInbox(me) }
                s.inboxReady = true
            }
            // A wait answer named the complete files; without one, the upload list decides.
            val ready = s.waitReady
            s.waitReady = null
            val result = try {
                io(s, client) {
                    client.collect(me, sink, skip = { it.key in s.skip }, ready = ready) { a ->
                        if (a.undeleted) s.skip += a.entry.key
                        arrived += a
                    }
                }
            } catch (e: DropClient.StatusException) {
                if (e.code == 404) s.inboxReady = false // the inbox is gone; create it again
                throw e
            }
            // A corrupt copy fails the same way each round; leave it until it changes.
            for ((e, x) in result.errors) if (x is DropClient.HashMismatchException) s.skip += e.key

            val listDue = refreshInboxes || _state.value.inboxes == null || (fg && now - s.inboxesAt > INBOXES_MS)
            if (listDue) {
                refreshInboxes = false
                val all = io(s, client) { client.inboxes() }
                s.inboxesAt = now
                _state.update { it.copy(inboxes = all.filter { name -> name != me }) }
            }
            _state.update { it.copy(phase = DropPhase.READY) }
            note(s, result.errors.firstOrNull()?.let { (e, x) -> "${e.name}: ${x.message}" })
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            _state.update { it.copy(phase = DropPhase.READY) }
            note(s, describe(e))
            if (e !is DropClient.StatusException && fg) {
                // Unreachable: the resource may have moved, so look again soon.
                s.discoveredAt = minOf(s.discoveredAt, now - REDISCOVER_MS + 30_000)
            }
        } finally {
            if (arrived.isNotEmpty()) received(arrived)
        }
    }

    /** Runs a blocking call on the IO pool, ending it when the loop is canceled. */
    private suspend fun <T> io(s: Session, client: DropClient, block: () -> T): T = coroutineScope {
        val call = async(Dispatchers.IO) { block() }
        try {
            call.await()
        } catch (e: CancellationException) {
            client.cancel()
            // A canceled client refuses later calls.
            if (s.client === client) s.client = DropClient(client.base)
            throw e
        }
    }

    private fun note(s: Session, error: String?) {
        // Polling repeats a failure every few seconds; log each distinct one once.
        if (error != null && error != s.lastError) Log.w(TAG, "Drop: $error")
        s.lastError = error
        _state.update { it.copy(error = error) }
    }

    private fun describe(e: Exception): String = when (e) {
        is DropClient.StatusException -> "The drop server answered HTTP ${e.code}"
        is UnknownHostException -> {
            val dns = tunnelManager.tunnelState.value.strictPrivateDnsServer
            if (dns != null) "Can't find the drop server: Private DNS ($dns) bypasses the tunnel's DNS"
            else "Can't find the drop server"
        }
        else -> e.message ?: e.javaClass.simpleName
    }

    private suspend fun discover(orgId: String): String? {
        val resp = apiClient.listLauncherPrivateResources(orgId, RESOURCE_NAME, 1, 25)
        return resp.resources.firstNotNullOfOrNull { baseFromResource(it) }
    }

    // Received files

    private fun received(arrivals: List<DropClient.Arrival>) {
        val items = arrivals.map { DropReceived(it.name, it.location, it.time) }
        synchronized(historyLock) {
            val history = (items.reversed() + _state.value.received).take(HISTORY_KEEP)
            prefs.edit().putString(KEY_HISTORY, json.encodeToString(ListSerializer(DropReceived.serializer()), history)).apply()
            _state.update { it.copy(received = history) }
        }
        val title = if (items.size == 1) "Received a file" else "Received ${items.size} files"
        val text = items.joinToString(", ") { it.name }
        notify(title, text, if (items.size == 1) openIntent(items[0]) else screenIntent())
    }

    private fun loadHistory(): List<DropReceived> = runCatching {
        prefs.getString(KEY_HISTORY, null)?.let {
            json.decodeFromString(ListSerializer(DropReceived.serializer()), it)
        }
    }.getOrNull() ?: emptyList()

    fun clearHistory() {
        synchronized(historyLock) {
            prefs.edit().remove(KEY_HISTORY).apply()
            _state.update { it.copy(received = emptyList()) }
        }
    }

    private val historyLock = Any()

    /** An intent that opens a received file in another app. */
    fun openIntent(item: DropReceived): Intent {
        val uri = if (item.location.startsWith("content:")) {
            Uri.parse(item.location)
        } else {
            FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", File(item.location))
        }
        val ext = item.name.substringAfterLast('.', "").lowercase()
        val type = context.contentResolver.getType(uri)
            ?: MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)
            ?: "*/*"
        return Intent(Intent.ACTION_VIEW).setDataAndType(uri, type)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
    }

    /** Where received files go, for the screen. */
    val saveFolderName: String
        get() = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) "Downloads" else legacyDir().path

    private fun legacyDir(): File =
        context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: File(context.filesDir, "Drop")

    private fun screenIntent() = Intent(context, DropActivity::class.java)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)

    // Sending

    /**
     * Sends files to another device's inbox in the background and closes their streams. False
     * when Drop isn't available, and nothing is sent.
     */
    fun send(files: List<DropOutgoing>, to: String): Boolean {
        val base = session.base
        if (base == null || _state.value.phase != DropPhase.READY || files.isEmpty()) {
            files.forEach { runCatching { it.stream.close() } }
            return false
        }
        scope.launch(Dispatchers.IO) {
            val client = DropClient(base)
            val sent = ArrayList<String>()
            val failed = ArrayList<Pair<String, Exception>>()
            for (f in files) {
                val id = sendIds.incrementAndGet()
                _state.update { it.copy(sending = it.sending + DropSending(id, f.name, to, 0, f.size)) }
                var shownAt = 0L
                try {
                    client.send(to, f.name, f.size, { f.stream }) { bytes ->
                        val t = System.nanoTime()
                        if (t - shownAt > 250_000_000) {
                            shownAt = t
                            _state.update { st ->
                                st.copy(sending = st.sending.map { if (it.id == id) it.copy(sent = bytes) else it })
                            }
                        }
                    }
                    sent += f.name
                } catch (e: Exception) {
                    Log.w(TAG, "Drop: sending ${f.name} to $to: ${e.message}")
                    failed += f.name to e
                } finally {
                    runCatching { f.stream.close() }
                    _state.update { st -> st.copy(sending = st.sending.filter { it.id != id }) }
                }
            }
            if (failed.isEmpty()) {
                val what = if (sent.size == 1) sent[0] else "${sent.size} files"
                notify("Sent to $to", what, screenIntent())
            } else {
                val (name, e) = failed[0]
                val what = if (failed.size == 1) name else "${failed.size} of ${files.size} files"
                notify("Couldn't send $what to $to", describe(e), screenIntent())
            }
        }
        return true
    }

    // Notifications

    private fun notify(title: String, text: String, intent: Intent) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            context.getSystemService(NotificationManager::class.java)?.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "Drop", NotificationManager.IMPORTANCE_DEFAULT).apply {
                    description = "Files received and sent with Drop"
                }
            )
        }
        val id = notificationIds.getAndIncrement()
        val pending = PendingIntent.getActivity(
            context, id, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val n = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_drop)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setContentIntent(pending)
            .setAutoCancel(true)
            .build()
        try {
            NotificationManagerCompat.from(context).notify(id, n)
        } catch (e: SecurityException) {
            Log.w(TAG, "Drop: can't post a notification", e)
        }
    }

    // Settings

    /** The inbox name from the device name, used when none is set. */
    fun defaultInbox(): String {
        val name = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N_MR1) {
            Settings.Global.getString(context.contentResolver, Settings.Global.DEVICE_NAME)
        } else {
            null
        }
        // A name with no usable characters ("Телефон") falls back to the model, not "device",
        // which phones would share.
        return DropNames.inboxName(name ?: "").ifEmpty { DropNames.defaultInbox(Build.MODEL) }
    }

    private fun myInbox(): String =
        DropNames.inboxName(prefs.getString(KEY_INBOX, null) ?: "").ifEmpty { defaultInbox() }

    companion object {
        private const val TAG = "Drop"
        const val KEY_ENABLED = "dropEnabled"
        const val KEY_INBOX = "dropInbox"
        private const val KEY_HISTORY = "dropReceived"
        private const val CHANNEL_ID = "drop"
        private const val NOTIFICATION_BASE = 7_000

        /** The private resource Drop looks for, matched case-insensitively. */
        const val RESOURCE_NAME = "drop"

        private const val POLL_MS = 3_000L
        private const val BACKGROUND_POLL_MS = 30_000L
        private const val INBOXES_MS = 60_000L
        private const val REDISCOVER_MS = 10 * 60_000L
        private const val RETRY_MISSING_MS = 2 * 60_000L
        private const val BACKGROUND_RETRY_MISSING_MS = 30 * 60_000L
        private const val BACKGROUND_RETRY_MS = 5 * 60_000L
        private const val HISTORY_KEEP = 20

        /** The server address of an enabled private resource named "drop", else null. */
        fun baseFromResource(r: LauncherResource): String? {
            if (!r.isPrivate || !r.enabled || !r.name.trim().equals(RESOURCE_NAME, ignoreCase = true)) return null
            var raw = r.browserUrl
            if (raw == null && r.mode == "http") {
                // Older servers give HTTP resources only their domain.
                val host = r.accessCopyValue.trim()
                if (host.isNotEmpty() && host.none { it == '/' || it == ' ' }) raw = "https://$host"
            }
            val u = runCatching { URI(raw ?: return null) }.getOrNull() ?: return null
            val scheme = u.scheme?.lowercase()
            if (u.host.isNullOrEmpty() || (scheme != "http" && scheme != "https")) return null
            val port = if (u.port >= 0) ":${u.port}" else ""
            return "$scheme://${u.host}$port${u.rawPath ?: ""}".trimEnd('/')
        }
    }
}
