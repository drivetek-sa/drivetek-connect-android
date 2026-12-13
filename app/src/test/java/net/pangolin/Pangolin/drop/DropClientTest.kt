package net.pangolin.Pangolin.drop

import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.internal.http.toHttpDateString
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.security.MessageDigest
import java.util.Date

/** A dufs stand-in with the behavior the client relies on, and switches to make it fail. */
class FakeDufs {
    class Stored(var data: ByteArray, var mtime: Long)

    val dirs = sortedSetOf<String>()
    val files = sortedMapOf<String, Stored>() // "inbox/name"
    var busyText: (() -> String)? = { "${System.currentTimeMillis()}\n" }
    var corrupt = false
    var failMove = false
    var failDelete = false

    /** The server clock's offset from this one, for its Date header. */
    var skewMs = 0L

    /** Serve `/.wait/` like drop-wait (answering at once); [waitOpen] lists uploads in progress. */
    var wait = false
    val waitOpen = mutableSetOf<String>()

    private val server = MockWebServer().apply {
        dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = synchronized(this@FakeDufs) {
                handle(request)
            }
        }
        start()
    }
    val url: String = server.url("/").toString().trimEnd('/')

    fun stop() = server.close()

    fun put(inbox: String, name: String, data: ByteArray, mtime: Long = System.currentTimeMillis() - 60_000) {
        dirs += inbox
        files["$inbox/$name"] = Stored(data, mtime)
    }

    private fun reply(code: Int, body: ByteArray? = null): MockResponse {
        val b = MockResponse.Builder().code(code)
            .addHeader("Date", Date(System.currentTimeMillis() + skewMs).toHttpDateString())
        if (body != null) b.body(Buffer().write(body))
        return b.build()
    }

    private fun handle(req: RecordedRequest): MockResponse {
        val path = req.url.pathSegments.joinToString("/")
        val query = req.url.encodedQuery
        val body = req.body?.toByteArray() ?: ByteArray(0)
        return when (req.method) {
            "GET" -> when {
                path.startsWith(".wait/") -> {
                    val inbox = path.removePrefix(".wait/")
                    if (!wait) return reply(404)
                    val ready = files.keys.filter { it.substringBefore('/') == inbox && !it.substringAfter('/').startsWith(".") && it !in waitOpen }
                        .map { it.substringAfter('/') }
                    val b = MockResponse.Builder().addHeader("X-Drop-Wait", "1")
                    if (inbox !in dirs) return b.code(404).build()
                    val json = ready.joinToString(",") { "\"$it\"" }
                    b.code(200).body("""{"state":"${ready.joinToString("|")}","time":0,"ready":[$json]}""").build()
                }
                path == ".status/busy" -> busyText?.let { reply(200, it().toByteArray()) } ?: reply(404)
                query == "json" && (path.isEmpty() || path.endsWith("/")) -> {
                    val inbox = path.trimEnd('/')
                    val entries = if (inbox.isEmpty()) {
                        dirs.map { """{"name":"$it","path_type":"Dir","mtime":0,"size":0}""" }
                    } else if (inbox in dirs) {
                        files.filterKeys { it.substringBefore('/') == inbox }.map { (k, v) ->
                            """{"name":"${k.substringAfter('/')}","path_type":"File","mtime":${v.mtime},"size":${v.data.size}}"""
                        }
                    } else {
                        return reply(404)
                    }
                    reply(200, """{"paths":[${entries.joinToString(",")}]}""".toByteArray())
                }
                else -> {
                    val f = files[path] ?: return reply(404)
                    if (query == "hash") reply(200, sha256(if (corrupt) f.data + 1 else f.data).toByteArray())
                    else reply(200, f.data)
                }
            }
            "HEAD" -> reply(if (path in files || path.trimEnd('/') in dirs) 200 else 404)
            "PUT" -> {
                files[path] = Stored(body, System.currentTimeMillis())
                reply(201)
            }
            "MOVE" -> {
                val dest = req.headers["Destination"]!!.toHttpUrl().pathSegments.joinToString("/")
                val f = files[path]
                when {
                    f == null -> reply(404)
                    failMove -> reply(500)
                    else -> {
                        files.remove(path)
                        files[dest] = f // dufs 0.47 ignores Overwrite: F
                        reply(201)
                    }
                }
            }
            "DELETE" -> when {
                failDelete -> reply(500)
                files.remove(path) != null -> reply(200)
                else -> reply(404)
            }
            "MKCOL" -> if (path in dirs) reply(405) else {
                dirs += path
                reply(201)
            }
            else -> reply(405)
        }
    }
}

fun sha256(b: ByteArray): String =
    MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }

class DropClientTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var dufs: FakeDufs
    private lateinit var client: DropClient

    @Before
    fun setUp() {
        dufs = FakeDufs()
        client = DropClient(dufs.url + "/")
    }

    @After
    fun tearDown() = dufs.stop()

    private fun sendBytes(inbox: String, name: String, data: ByteArray) =
        client.send(inbox, name, data.size.toLong(), { data.inputStream() })

    @Test
    fun urlEscapesEachPart() {
        assertEquals("${dufs.url}/a%20b/x%2Fy%23%3F", client.url("a b", "x/y#?").toString())
        assertEquals("http://h/sub/i/f", DropClient("http://h/sub/").url("i", "f").toString())
    }

    @Test
    fun inboxesAndMakeInbox() {
        dufs.dirs += setOf("s24", ".status", "astra")
        assertEquals(listOf("astra", "s24"), client.inboxes())
        client.makeInbox("luna")
        client.makeInbox("luna") // 405 for one that exists is fine
        assertTrue("luna" in dufs.dirs)
    }

    @Test
    fun sendNeverOverwrites() {
        dufs.dirs += "s24"
        var last = 0L
        assertEquals("a.txt", client.send("s24", "a.txt", 3, { "one".byteInputStream() }) { last = it })
        assertEquals(3, last)
        assertEquals("a (2).txt", sendBytes("s24", "a.txt", "two".toByteArray()))
        assertEquals("env", sendBytes("s24", ".env", "x".toByteArray()))
        assertEquals("one", String(dufs.files["s24/a.txt"]!!.data))
        assertEquals("two", String(dufs.files["s24/a (2).txt"]!!.data))
        assertEquals(setOf("s24/a.txt", "s24/a (2).txt", "s24/env"), dufs.files.keys)
    }

    @Test
    fun sendCleansNames() {
        dufs.dirs += "s24"
        // A "/" would make the server put the file in a folder receivers never list.
        assertEquals("a_b.txt", sendBytes("s24", "a/b.txt", "x".toByteArray()))
        assertEquals("c_d", sendBytes("s24", "..c\\d", "x".toByteArray()))
        assertEquals(setOf("s24/a_b.txt", "s24/c_d"), dufs.files.keys)
    }

    @Test
    fun arrivalsAreReportedAsTheyAreSaved() {
        val dir = tmp.newFolder("in")
        dufs.put("luna", "a", "1".toByteArray())
        dufs.put("luna", "b", "2".toByteArray())
        val heard = mutableListOf<String>()
        val r = client.collect("luna", FileSink(dir, nio = true), onArrival = { heard += it.name })
        assertEquals(2, r.arrivals.size)
        assertEquals(listOf("a", "b"), heard)
        heard.clear()
        dufs.put("luna", "c", "3".toByteArray())
        client.collect("luna", FileSink(dir, nio = true), onArrival = { heard += it.name })
        assertEquals(listOf("c"), heard)
    }

    @Test
    fun waitNamesTheCompleteFiles() {
        dufs.put("luna", "done.txt", "a".toByteArray())
        dufs.put("luna", "half.bin", "b".toByteArray())
        dufs.put("luna", ".x.part", "c".toByteArray())
        assertTrue(runCatching { client.wait("luna", "") }.exceptionOrNull() is DropClient.NoWaitException)
        dufs.wait = true
        dufs.waitOpen += "luna/half.bin"
        val r = client.wait("luna", "")
        assertEquals(listOf("done.txt"), r.ready)
        assertEquals("done.txt", r.state)
        val missing = runCatching { client.wait("gone", "") }.exceptionOrNull()
        assertTrue(missing is DropClient.StatusException && missing.code == 404)
    }

    @Test
    fun collectReadyTakesNamedFilesAtOnce() {
        val dir = tmp.newFolder("in")
        val now = System.currentTimeMillis()
        // Written this instant: too recent for the upload list's margin, but named ready.
        dufs.put("luna", "just-now.mp4", "video".toByteArray(), mtime = now)
        dufs.put("luna", "not-named.bin", "x".toByteArray())
        dufs.busyText = { "$now\n" }
        val r = client.collect("luna", FileSink(dir, nio = true), ready = setOf("just-now.mp4", "missing"))
        assertTrue(r.errors.toString(), r.errors.isEmpty())
        assertEquals(listOf("just-now.mp4"), r.arrivals.map { it.name })
        assertEquals("video", File(dir, "just-now.mp4").readText())
        assertEquals(setOf("luna/not-named.bin"), dufs.files.keys)
        assertTrue(client.collect("luna", FileSink(dir, nio = true), ready = emptySet()).arrivals.isEmpty())
    }

    @Test
    fun canceledClientRefusesCalls() {
        dufs.dirs += "luna"
        client.cancel()
        assertTrue(runCatching { client.files("luna") }.isFailure)
    }

    @Test
    fun sendWithUnknownSize() {
        dufs.dirs += "s24"
        assertEquals("b", client.send("s24", "b", -1, { "chunked".byteInputStream() }))
        assertEquals("chunked", String(dufs.files["s24/b"]!!.data))
    }

    @Test
    fun failedMoveRemovesThePart() {
        dufs.dirs += "s24"
        dufs.failMove = true
        val r = runCatching { sendBytes("s24", "a.txt", "x".toByteArray()) }
        assertTrue(r.exceptionOrNull() is DropClient.StatusException)
        assertTrue(dufs.files.isEmpty())
    }

    @Test
    fun collectSavesChecksAndDeletes() {
        val dir = tmp.newFolder("in")
        File(dir, "a.txt").writeText("old")
        dufs.put("luna", "a.txt", "hello".toByteArray())
        dufs.put("luna", "a:b|c", "x".toByteArray())
        val r = client.collect("luna", FileSink(dir, nio = true))
        assertTrue(r.errors.toString(), r.errors.isEmpty())
        assertEquals(setOf("a (2).txt", "a_b_c"), r.arrivals.map { it.name }.toSet())
        assertEquals("hello", File(dir, "a (2).txt").readText())
        assertEquals("old", File(dir, "a.txt").readText())
        assertTrue(dufs.files.isEmpty())
        assertEquals(setOf("a.txt", "a (2).txt", "a_b_c"), dir.list()!!.toSet()) // no temporaries left
    }

    @Test
    fun collectWithoutHardLinks() {
        val dir = tmp.newFolder("in")
        File(dir, "a").writeText("old")
        dufs.put("luna", "a", "new".toByteArray())
        val r = client.collect("luna", FileSink(dir, nio = false))
        assertEquals(listOf("a (2)"), r.arrivals.map { it.name })
        assertEquals(setOf("a", "a (2)"), dir.list()!!.toSet())
    }

    @Test
    fun collectLeavesFilesStillUploading() {
        val dir = tmp.newFolder("in")
        val now = System.currentTimeMillis()
        dufs.put("luna", "open", "x".toByteArray(), mtime = now - 5_000)
        dufs.put("luna", "recent", "x".toByteArray(), mtime = now + 10_000)
        dufs.busyText = { "$now\nluna/open\n" }
        assertTrue(client.collect("luna", FileSink(dir, nio = true)).arrivals.isEmpty())

        // Without the upload list, a file waits until unchanged for SETTLE_MS.
        dufs.busyText = null
        dufs.put("luna", "settled", "x".toByteArray(), mtime = now - DropClient.SETTLE_MS - 5_000)
        assertEquals(listOf("settled"), client.collect("luna", FileSink(dir, nio = true)).arrivals.map { it.name })
        assertEquals(setOf("luna/open", "luna/recent"), dufs.files.keys)
    }

    @Test
    fun hashMismatchStaysOnServer() {
        val dir = tmp.newFolder("in")
        dufs.put("luna", "a", "data".toByteArray())
        dufs.corrupt = true
        val r = client.collect("luna", FileSink(dir, nio = true))
        assertTrue(r.arrivals.isEmpty())
        assertTrue(r.errors.single().second is DropClient.HashMismatchException)
        assertTrue("luna/a" in dufs.files)
        assertEquals(0, dir.list()!!.size)
    }

    @Test
    fun undeletedFileIsReported() {
        val dir = tmp.newFolder("in")
        dufs.put("luna", "a", "data".toByteArray())
        dufs.failDelete = true
        val r = client.collect("luna", FileSink(dir, nio = true))
        val a = r.arrivals.single()
        assertTrue(a.undeleted)
        assertTrue(r.errors.single().second is DropClient.NotDeletedException)
        // The caller skips it by key next time instead of downloading it again.
        val skip = setOf(a.entry.key)
        assertTrue(client.collect("luna", FileSink(dir, nio = true), skip = { it.key in skip }).arrivals.isEmpty())
        assertEquals(1, dir.list()!!.size)
    }

    @Test
    fun missingInboxIs404() {
        val r = runCatching { client.files("nobody") }
        assertEquals(404, (r.exceptionOrNull() as DropClient.StatusException).code)
    }

    @Test
    fun readyRules() {
        val e = DropClient.Entry("f", "File", mtime = 10_000, size = 1)
        val busy = DropClient.Busy(20_000, setOf("luna/g"))
        assertTrue(DropClient.ready(e, "luna", busy, 21_000))
        assertFalse(DropClient.ready(e.copy(name = "g"), "luna", busy, 21_000))
        assertFalse(DropClient.ready(e.copy(mtime = 19_800), "luna", busy, 21_000))
        // A stale list falls back to the settle time.
        assertFalse(DropClient.ready(e.copy(mtime = 45_000), "luna", busy, 20_000 + DropClient.BUSY_STALE_MS))
        assertTrue(DropClient.ready(e, "luna", null, 10_000 + DropClient.SETTLE_MS))
    }

    @Test
    fun parseBusy() {
        val b = DropClient.parseBusy("123\r\nluna/a b\r\n\r\n")
        assertEquals(123, b.timeMs)
        assertEquals(setOf("luna/a b"), b.open)
        assertTrue(runCatching { DropClient.parseBusy("x\n") }.isFailure)
    }

    @Test
    fun serverClockFromDateHeader() {
        dufs.dirs += "luna"
        assertTrue(Math.abs(client.serverNowMs() - System.currentTimeMillis()) < 1_000)
        dufs.skewMs = -3_600_000
        client.files("luna")
        assertTrue(Math.abs(client.serverNowMs() - (System.currentTimeMillis() - 3_600_000)) < 2_000)
    }

    // Readiness goes by the server's clock: a phone an hour fast still waits for the upload.
    @Test
    fun collectUsesServerClock() {
        val dir = tmp.newFolder("in")
        dufs.skewMs = -3_600_000
        dufs.busyText = null
        dufs.put("luna", "new", "x".toByteArray(), mtime = System.currentTimeMillis() - 3_600_000 - 5_000)
        assertTrue(client.collect("luna", FileSink(dir, nio = true)).arrivals.isEmpty())
    }
}

class DropNamesTest {
    @Test
    fun inboxName() {
        assertEquals("pixel-8-pro", DropNames.inboxName(" Pixel 8 Pro "))
        assertEquals("s24", DropNames.inboxName("..S24!"))
        assertEquals("device", DropNames.defaultInbox("هاتف"))
        assertEquals("", DropNames.inboxName("Телефон"))
        assertEquals(63, DropNames.inboxName("a".repeat(100)).length)
    }

    @Test
    fun safeFileName() {
        assertEquals("_etc_passwd", DropNames.safeFileName("../etc/passwd"))
        assertEquals("bashrc", DropNames.safeFileName(".bashrc"))
        assertEquals("_con.txt", DropNames.safeFileName("con.txt"))
        assertEquals("file", DropNames.safeFileName("..."))
        assertEquals("a_b", DropNames.safeFileName("a\u0001b"))
        val long = DropNames.safeFileName("é".repeat(300) + ".pdf")
        assertTrue(long.toByteArray().size <= 200)
        assertTrue(long.endsWith(".pdf"))
    }

    @Test
    fun outgoingName() {
        assertEquals("env", DropNames.outgoingName(".env"))
        assertEquals("a_b_c", DropNames.outgoingName("a/b\\c"))
        assertEquals("file", DropNames.outgoingName("..."))
    }

    @Test
    fun truncateKeepsSurrogatePairs() {
        val s = DropNames.truncate("😀".repeat(10), 10)
        assertEquals("😀😀", s)
    }

    @Test
    fun freeName() {
        val taken = setOf("a.txt", "a (2).txt", ".bashrc")
        assertEquals("a (3).txt", DropNames.freeName("a.txt") { it in taken })
        assertEquals(".bashrc (2)", DropNames.freeName(".bashrc") { it in taken })
        assertEquals("b", DropNames.freeName("b") { it in taken })
    }
}
