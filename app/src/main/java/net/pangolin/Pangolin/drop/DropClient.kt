package net.pangolin.Pangolin.drop

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.Call
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.Response
import okio.BufferedSink
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Collections
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

/**
 * A Drop server: dufs serving one inbox folder per device, published as an org's private
 * Pangolin resource named "drop". A device sends a file to another device's inbox, and each
 * device collects its own inbox. The protocol matches pgdrop and the desktop and Apple apps, so
 * they all interoperate:
 *
 * - list: `GET /<inbox>/?json` (dufs JSON); the inboxes are the folders of `/`.
 * - send: PUT to a hidden `.part` of its own, then MOVE it to a free name (never overwrite).
 * - receive: see [collect]; [wait] tells when there is something to collect.
 *
 * The server has no login of its own: only connected Pangolin clients reach it. Every call
 * blocks; run them off the main thread. [cancel] ends the calls in flight.
 */
class DropClient(base: String, http: OkHttpClient = defaultHttp) {
    val base: String = base.trimEnd('/')
    private val baseUrl: HttpUrl = this.base.toHttpUrl()
    private val http = http
    private val hashHttp = http.newBuilder().readTimeout(HASH_TIMEOUT_MIN, TimeUnit.MINUTES).build()
    private val waitHttp = http.newBuilder().readTimeout(WAIT_HOLD_S + 20L, TimeUnit.SECONDS).build()
    private val calls = Collections.synchronizedSet(HashSet<Call>())

    @Volatile
    private var canceled = false

    // The server's clock as of its last response (its Date header) and when that arrived.
    private val clockLock = Any()
    private var serverDateMs = 0L
    private var serverSeenNanos = 0L

    @Serializable
    data class Entry(
        val name: String,
        @SerialName("path_type") val pathType: String = "",
        /** Last write, in milliseconds since the epoch. */
        val mtime: Long = 0,
        val size: Long = 0,
    ) {
        val isFile: Boolean get() = pathType == "File" || pathType == "SymlinkFile"
        val isDir: Boolean get() = pathType == "Dir" || pathType == "SymlinkDir"

        /** Identifies a listed file by name, size and last write, for skip lists. */
        val key: String get() = "$name|$size|$mtime"
    }

    @Serializable
    private data class Listing(val paths: List<Entry> = emptyList())

    /** The server's answer to [wait]. */
    @Serializable
    data class WaitResult(
        /** Identifies the inbox's contents; pass it to the next [wait]. */
        val state: String,
        /** The inbox's complete files: none is still being uploaded. */
        val ready: List<String> = emptyList(),
    )

    /** The server has no `/.wait/` (a Drop server without drop-wait): poll instead. */
    class NoWaitException : IOException("the drop server has no /.wait/")

    /** A response other than the one a request expects. */
    class StatusException(val method: String, val url: String, val code: Int) :
        IOException("$method $url: HTTP $code")

    /** The server's upload list: its time and the "inbox/name" files it still has open. */
    data class Busy(val timeMs: Long, val open: Set<String>)

    /** A file collected from the inbox. */
    data class Arrival(
        val name: String,
        /** Where it was saved: a content:// URI or a file path. */
        val location: String,
        /** When it arrived, in milliseconds since the epoch. */
        val time: Long,
        /** Saved, but the server copy could not be deleted; [entry] identifies it. */
        val undeleted: Boolean,
        val entry: Entry,
    )

    class CollectResult(val arrivals: List<Arrival>, val errors: List<Pair<Entry, Exception>>)

    /** Where [collect] saves files: a pending file that becomes visible only on [Pending.commit]. */
    fun interface Sink {
        /** Starts saving a file meant to be called [name] (already made safe). */
        fun begin(name: String): Pending
    }

    interface Pending {
        val out: OutputStream

        /** Flushes the contents to disk and makes the file visible; returns its name and where. */
        fun commit(): Pair<String, String>

        /** Removes the half-written file. */
        fun abort()
    }

    /** Ends the calls in flight; later calls fail too. */
    fun cancel() {
        canceled = true
        synchronized(calls) { calls.toList() }.forEach { it.cancel() }
    }

    /** The server's current time, from the Date header of its last response, else this phone's. */
    fun serverNowMs(): Long = synchronized(clockLock) {
        if (serverDateMs == 0L) {
            System.currentTimeMillis()
        } else {
            // Date has whole seconds; assume the middle of that second.
            serverDateMs + 500 + (System.nanoTime() - serverSeenNanos) / 1_000_000
        }
    }

    /** The address of a path below the base, each part one segment. */
    fun url(vararg parts: String): HttpUrl {
        // addPathSegment replaces a trailing empty segment, so "https://h" + "a" is "https://h/a".
        val b = baseUrl.newBuilder()
        parts.forEach { b.addPathSegment(it) }
        return b.build()
    }

    /**
     * Sends a request and runs [block] on the response if its status is 2xx, closing it after.
     * Short requests get [REQUEST_TIMEOUT_S] in all.
     */
    private fun <T> request(
        method: String,
        url: HttpUrl,
        body: RequestBody? = null,
        headers: Map<String, String> = emptyMap(),
        short: Boolean = true,
        client: OkHttpClient = http,
        block: (Response) -> T,
    ): T {
        if (canceled) throw IOException("canceled")
        val req = Request.Builder().url(url).method(method, body)
        headers.forEach { (k, v) -> req.header(k, v) }
        val call = client.newCall(req.build())
        if (short) call.timeout().timeout(REQUEST_TIMEOUT_S, TimeUnit.SECONDS)
        calls.add(call)
        // cancel() may have run between the check above and add(); it missed this call.
        if (canceled) call.cancel()
        try {
            call.execute().use { resp ->
                resp.headers.getDate("Date")?.let { d ->
                    synchronized(clockLock) {
                        serverDateMs = d.time
                        serverSeenNanos = System.nanoTime()
                    }
                }
                if (!resp.isSuccessful) throw StatusException(method, url.toString(), resp.code)
                return block(resp)
            }
        } finally {
            calls.remove(call)
        }
    }

    private fun simple(method: String, url: HttpUrl, headers: Map<String, String> = emptyMap()) {
        request(method, url, headers = headers) { }
    }

    /** Reads at most [max] bytes of a response body as text. */
    private fun Response.text(max: Long): String {
        val src = body.source()
        src.request(max)
        return src.buffer.readUtf8(minOf(src.buffer.size, max))
    }

    /** The entries of a folder: the root with no parts, an inbox with one. */
    fun list(vararg parts: String): List<Entry> {
        val u = url(*parts).newBuilder().addPathSegment("").encodedQuery("json").build()
        return request("GET", u) { resp ->
            if (resp.body.source().request(MAX_LISTING + 1)) throw IOException("listing $u too large")
            json.decodeFromString(Listing.serializer(), resp.body.source().buffer.readUtf8()).paths
        }
    }

    /** The inbox names, sorted. */
    fun inboxes(): List<String> =
        list().filter { it.isDir && !it.name.startsWith(".") }.map { it.name }.sorted()

    /** The files waiting in an inbox, without upload temporaries. */
    fun files(inbox: String): List<Entry> =
        list(inbox).filter { it.isFile && !it.name.startsWith(".") }

    /** Creates an inbox. One that already exists is not an error. */
    fun makeInbox(inbox: String) {
        try {
            simple("MKCOL", url(inbox))
        } catch (e: StatusException) {
            // dufs answers 405 or 409 for a path that exists; check it's a folder.
            if (e.code != 405 && e.code != 409) throw e
            try {
                list(inbox)
            } catch (_: IOException) {
                throw e
            }
        }
    }

    /** Whether a file is in an inbox. */
    fun exists(inbox: String, name: String): Boolean = try {
        simple("HEAD", url(inbox, name))
        true
    } catch (e: StatusException) {
        if (e.code == 404) false else throw e
    }

    /** Removes a file from an inbox. */
    fun delete(inbox: String, name: String) = simple("DELETE", url(inbox, name))

    /**
     * Puts a file into an inbox without overwriting anything there, and returns the name it got.
     * The upload goes to a hidden `.part` of its own that is renamed into place once complete,
     * so a receiver never sees half a file. The server hides names starting with a dot, so those
     * are sent without it (".env" arrives as "env"). [size] is -1 when unknown. [progress] gets
     * the bytes sent so far.
     */
    fun send(
        inbox: String,
        name: String,
        size: Long,
        open: () -> InputStream,
        progress: (Long) -> Unit = {},
    ): String {
        val remote = DropNames.outgoingName(name)
        val tag = ByteArray(6).also { random.nextBytes(it) }.joinToString("") { "%02x".format(it) }
        val part = ".$remote.$tag.part"
        val body = object : RequestBody() {
            override fun contentType(): MediaType? = null
            override fun contentLength(): Long = size
            override fun isOneShot(): Boolean = true
            override fun writeTo(sink: BufferedSink) {
                open().use { input ->
                    val buf = ByteArray(64 * 1024)
                    var sent = 0L
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        sink.write(buf, 0, n)
                        sent += n
                        progress(sent)
                    }
                }
            }
        }
        request("PUT", url(inbox, part), body = body, short = false) { }

        // Pick the name only now, just before the move, so two sends of one name clash only if
        // both move within the same moment. Overwrite: F asks the server to refuse a taken name
        // (412, then the next free name is tried); dufs 0.47 ignores it.
        try {
            repeat(5) {
                val free = DropNames.freeName(remote) { exists(inbox, it) }
                try {
                    simple("MOVE", url(inbox, part), mapOf("Destination" to url(inbox, free).toString(), "Overwrite" to "F"))
                    return free
                } catch (e: StatusException) {
                    if (e.code != 412) throw e
                }
            }
            throw IOException("no free name for $remote in $inbox")
        } catch (e: Exception) {
            runCatching { delete(inbox, part) }
            throw e
        }
    }

    /** The server's SHA-256 of a file, as lowercase hex. */
    fun hash(inbox: String, name: String): String {
        // Not a short request: the server reads the whole file first.
        val u = url(inbox, name).newBuilder().encodedQuery("hash").build()
        return request("GET", u, short = false, client = hashHttp) { it.text(1024).trim().lowercase() }
    }

    /**
     * Asks the server to answer the moment [inbox] differs from [state]: at once when [state]
     * is "" or out of date, otherwise when a file finishes uploading or is removed, or after
     * [holdS] seconds. A missing inbox is a 404 [StatusException]; a server without the
     * endpoint throws [NoWaitException].
     */
    fun wait(inbox: String, state: String, holdS: Int = WAIT_HOLD_S): WaitResult {
        if (canceled) throw IOException("canceled")
        val u = baseUrl.newBuilder().addPathSegment(".wait").addPathSegment(inbox)
            .addQueryParameter("state", state).addQueryParameter("hold", holdS.toString()).build()
        val call = waitHttp.newCall(Request.Builder().url(u).get().build())
        call.timeout().timeout(holdS + REQUEST_TIMEOUT_S, TimeUnit.SECONDS)
        calls.add(call)
        if (canceled) call.cancel()
        try {
            call.execute().use { resp ->
                // drop-wait marks every answer; anything else (dufs's 404, a proxy's page)
                // comes from a server without it.
                if (resp.header("X-Drop-Wait") == null) throw NoWaitException()
                if (!resp.isSuccessful) throw StatusException("GET", u.toString(), resp.code)
                return json.decodeFromString(WaitResult.serializer(), resp.text(4L shl 20))
            }
        } finally {
            calls.remove(call)
        }
    }

    /** Reads the upload list. A missing or malformed one is an error. */
    fun busy(): Busy {
        return request("GET", url(".status", "busy")) { parseBusy(it.text(1L shl 20)) }
    }

    /**
     * Moves the complete files waiting in [inbox] to [sink]: each is downloaded to a pending
     * file, checked against the server's SHA-256, committed and only then deleted from the
     * server. A file that fails stays on the server for the next round; its error is returned
     * along with what did arrive. [skip] leaves out files it returns true for. [onArrival] hears
     * of each file as soon as it's saved, so a caller canceled midway still knows what arrived.
     * [ready], when given, names the complete files (from a [wait] answer): those are collected
     * at once, without the upload list or its margin, and no others.
     */
    fun collect(
        inbox: String,
        sink: Sink,
        skip: (Entry) -> Boolean = { false },
        ready: Set<String>? = null,
        onArrival: (Arrival) -> Unit = {},
    ): CollectResult {
        if (ready != null && ready.isEmpty()) return CollectResult(emptyList(), emptyList())
        val files = files(inbox)
        if (files.isEmpty()) return CollectResult(emptyList(), emptyList())
        val isReady: (Entry) -> Boolean = if (ready != null) {
            { it.name in ready }
        } else {
            val busy = try {
                busy()
            } catch (_: IOException) {
                null
            }
            val nowMs = serverNowMs()
            ({ Companion.ready(it, inbox, busy, nowMs) })
        }
        val got = ArrayList<Arrival>()
        val errors = ArrayList<Pair<Entry, Exception>>()
        for (e in files) {
            if (skip(e) || !isReady(e)) continue
            try {
                val (saved, location) = collectOne(inbox, e.name, sink)
                val deleteError = try {
                    delete(inbox, e.name)
                    null
                } catch (d: StatusException) {
                    if (d.code == 404) null else d // a 404: another receiver took it first
                } catch (d: IOException) {
                    d
                }
                val arrival = Arrival(saved, location, System.currentTimeMillis(), deleteError != null, e)
                got += arrival
                onArrival(arrival)
                if (deleteError != null) {
                    errors += e to NotDeletedException(deleteError)
                }
            } catch (x: Exception) {
                if (canceled) throw x
                errors += e to x
            }
        }
        return CollectResult(got, errors)
    }

    class HashMismatchException : IOException("download does not match the server's SHA-256; left on the server")
    class NotDeletedException(cause: Exception) :
        IOException("saved, but the server copy could not be deleted: ${cause.message}", cause)

    private fun collectOne(inbox: String, name: String, sink: Sink): Pair<String, String> {
        // The server reads the whole file to answer ?hash, so ask while the download runs
        // instead of before it: a large file arrives in about the time of the slower of the two.
        val hashed = AtomicReference<Result<String>>()
        val hasher = thread(name = "drop-hash", isDaemon = true) {
            hashed.set(
                try {
                    Result.success(hash(inbox, name))
                } catch (e: Exception) {
                    Result.failure(e)
                },
            )
        }
        val pending = sink.begin(DropNames.safeFileName(name))
        var committed = false
        try {
            val digest = MessageDigest.getInstance("SHA-256")
            // The client's read timeout ends a download that stalls.
            request("GET", url(inbox, name), short = false) { resp ->
                resp.body.byteStream().use { input ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        digest.update(buf, 0, n)
                        pending.out.write(buf, 0, n)
                    }
                }
            }
            val got = digest.digest().joinToString("") { "%02x".format(it) }
            hasher.join()
            val want = hashed.get().getOrThrow()
            if (got != want) throw HashMismatchException()
            val result = pending.commit()
            committed = true
            return result
        } finally {
            if (!committed) runCatching { pending.abort() }
        }
    }

    companion object {
        /** How long a file must be unchanged before it is collected without the upload list. */
        const val SETTLE_MS = 30_000L

        /** The age past which the upload list is not trusted. */
        const val BUSY_STALE_MS = 30_000L

        /** A file last written this close to the list's time may still be closing. */
        private const val BUSY_MARGIN_MS = 500L

        /** Bounds every request that doesn't move a file's contents. */
        private const val REQUEST_TIMEOUT_S = 20L

        /** Ends a transfer that moves nothing for this long. */
        const val STALL_TIMEOUT_S = 120L

        /** How long the server holds a [wait] when nothing changes (it allows up to 55 s). */
        const val WAIT_HOLD_S = 25

        /** Bounds `?hash`: the server reads the whole file first. */
        private const val HASH_TIMEOUT_MIN = 15L

        private const val MAX_LISTING = 16L shl 20

        private val json = Json { ignoreUnknownKeys = true }
        private val random = SecureRandom()

        val defaultHttp: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .fastFallback(true)
                .connectTimeout(20, TimeUnit.SECONDS)
                .readTimeout(STALL_TIMEOUT_S, TimeUnit.SECONDS)
                .writeTimeout(STALL_TIMEOUT_S, TimeUnit.SECONDS)
                .build()
        }

        /** Parses an upload list: the server time in milliseconds, then one "inbox/name" per line. */
        fun parseBusy(text: String): Busy {
            val lines = text.replace("\r\n", "\n").split("\n")
            val t = lines[0].trim().toLongOrNull() ?: throw IOException("upload list: bad time \"${lines[0]}\"")
            return Busy(t, lines.drop(1).filter { it.isNotEmpty() }.toSet())
        }

        /**
         * Whether a file listed in [inbox] is completely uploaded. The server rewrites its upload
         * list every second; a file it doesn't list as open, last written before the list's
         * time, is complete. Without a fresh list, a file counts as complete once nobody has
         * written to it for [SETTLE_MS]. [nowMs] is the server's time, as mtimes are.
         */
        fun ready(e: Entry, inbox: String, busy: Busy?, nowMs: Long): Boolean {
            if (busy != null && nowMs - busy.timeMs < BUSY_STALE_MS) {
                return "$inbox/${e.name}" !in busy.open && e.mtime < busy.timeMs - BUSY_MARGIN_MS
            }
            return nowMs - e.mtime >= SETTLE_MS
        }
    }
}
