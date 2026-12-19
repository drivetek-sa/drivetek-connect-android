package sa.drivetek.connect.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DeviceAuthPollTest {
    @Test
    fun readsTheCodeStateFromTheWrapper() {
        val body = """{"data":{"verified":false},"success":true,"error":false,"message":"Code not found","status":200}"""
        assertEquals("Code not found", devicePollMessage(body))
        assertNull(devicePollMessage("""{"data":{"verified":false}}"""))
        assertNull(devicePollMessage("not json"))
    }

    @Test
    fun waitingCodeKeepsPolling() {
        assertEquals(DevicePollOutcome.PENDING, devicePollOutcome("Code not yet verified", false))
        assertEquals(DevicePollOutcome.PENDING, devicePollOutcome(null, false))
    }

    @Test
    fun expiredStops() {
        assertEquals(DevicePollOutcome.EXPIRED, devicePollOutcome("Code expired", true))
    }

    @Test
    fun networkAndServerTroubleAreRetried() {
        assertTrue(isTransientPollError(APIError.NetworkError(java.net.UnknownHostException("connect.aloqaili.xyz"))))
        assertTrue(isTransientPollError(APIError.NetworkError(java.net.SocketTimeoutException())))
        assertTrue(isTransientPollError(APIError.DecodingError(IllegalArgumentException("<html>"))))
        assertTrue(isTransientPollError(APIError.InvalidResponse))
        for (status in listOf(408, 429, 500, 502, 503, 504)) {
            assertTrue("HTTP $status", isTransientPollError(APIError.HttpError(status, null)))
        }
    }

    @Test
    fun theServersRefusalStops() {
        assertFalse(isTransientPollError(APIError.HttpError(401, "The login that approved this device is no longer valid")))
        assertFalse(isTransientPollError(APIError.HttpError(400, null)))
        assertFalse(isTransientPollError(APIError.HttpError(404, null)))
        assertFalse(isTransientPollError(IllegalStateException()))
    }

    @Test
    fun retriesBackOffToFiveSeconds() {
        assertEquals(listOf(1000L, 1000L, 2000L, 4000L, 5000L, 5000L), (0..5).map { pollRetryDelayMs(it) })
        assertEquals(5000L, pollRetryDelayMs(100))
    }

    @Test
    fun goneAfterWaitingMeansClaimed() {
        // Before the app has seen the code waiting, "not found" can be a replica behind.
        assertEquals(DevicePollOutcome.UNKNOWN, devicePollOutcome("Code not found", false))
        assertEquals(DevicePollOutcome.CLAIMED, devicePollOutcome("Code not found", true))
    }
}
