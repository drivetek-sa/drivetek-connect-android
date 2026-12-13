package net.pangolin.Pangolin.drop

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.security.SecureRandom
import kotlin.concurrent.thread

/**
 * Sends a throwaway file to an inbox on a real Drop server and collects it back, touching
 * nothing else there. Runs only with DROP_TEST_URL and DROP_TEST_INBOX set, e.g.
 *
 *     DROP_TEST_URL=https://drop.example.com DROP_TEST_INBOX=luna \
 *         ./gradlew :app:testDebugUnitTest --tests '*DropLiveTest'
 *
 * Use this computer's own inbox: another receiver on it may collect the file first, which the
 * test reports as skipped instead of failing.
 */
class DropLiveTest {
    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun roundTrip() {
        val base = System.getenv("DROP_TEST_URL").orEmpty()
        val inbox = System.getenv("DROP_TEST_INBOX").orEmpty()
        assumeTrue("set DROP_TEST_URL and DROP_TEST_INBOX", base.isNotEmpty() && inbox.isNotEmpty())
        val client = DropClient(base)
        println("inboxes: ${client.inboxes()}")
        client.makeInbox(inbox) // exists already: the server's 405 must count as fine

        val tag = ByteArray(4).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }
        val name = "drivetek-drop-test-android-$tag.txt"
        val content = "Drivetek Connect Drop test (Android) ${System.currentTimeMillis()}\n".toByteArray()
        val sent = client.send(inbox, name, content.size.toLong(), { content.inputStream() })
        println("sent $sent")
        try {
            assertFalse(client.exists(inbox, "$sent.missing"))
            val dir = tmp.newFolder()
            val deadline = System.currentTimeMillis() + 20_000
            while (System.currentTimeMillis() < deadline) {
                val r = client.collect(inbox, FileSink(dir, nio = true), skip = { it.name != sent })
                assertEquals(emptyList<Any>(), r.errors)
                if (r.arrivals.size == 1) {
                    assertEquals(String(content), File(r.arrivals[0].location).readText())
                    assertFalse("still on the server after collecting", client.exists(inbox, sent))
                    println("collected ${r.arrivals[0].name} intact and removed it from the server")
                    return
                }
                assumeTrue("another receiver collected $sent first", client.exists(inbox, sent))
                Thread.sleep(500)
            }
            throw AssertionError("$sent was never ready to collect")
        } finally {
            runCatching { client.delete(inbox, sent) }
        }
    }

    /** Times a send through `/.wait/`: how soon after the send returns the file is saved. */
    @Test
    fun waitTiming() {
        val base = System.getenv("DROP_TEST_URL").orEmpty()
        val inbox = System.getenv("DROP_TEST_INBOX").orEmpty()
        assumeTrue("set DROP_TEST_URL and DROP_TEST_INBOX", base.isNotEmpty() && inbox.isNotEmpty())
        val client = DropClient(base)
        client.makeInbox(inbox)
        val first = client.wait(inbox, "", 0)
        val content = ByteArray(20 shl 20).also { SecureRandom().nextBytes(it) }
        var answer: DropClient.WaitResult? = null
        var answeredAt = 0L
        val waiter = thread { answer = client.wait(inbox, first.state); answeredAt = System.nanoTime() }
        Thread.sleep(300)
        val start = System.nanoTime()
        val sent = client.send(inbox, "drivetek-wait-test-android.bin", content.size.toLong(), { content.inputStream() })
        val sentAt = System.nanoTime()
        try {
            waiter.join()
            val r = client.collect(inbox, FileSink(tmp.newFolder(), nio = true), skip = { it.name != sent }, ready = answer!!.ready.toSet())
            assertEquals(emptyList<Any>(), r.errors)
            assertEquals(1, r.arrivals.size)
            assertEquals(content.size.toLong(), File(r.arrivals[0].location).length())
            val ms = { t: Long -> (t - sentAt) / 1_000_000 }
            println("20 MB: send took ${(sentAt - start) / 1_000_000} ms; wait answered ${ms(answeredAt)} ms after it returned; saved ${ms(System.nanoTime())} ms after it returned")
        } finally {
            runCatching { client.delete(inbox, sent) }
        }
    }
}
