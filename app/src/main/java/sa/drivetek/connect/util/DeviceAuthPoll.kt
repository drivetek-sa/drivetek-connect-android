package sa.drivetek.connect.util

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/** What an unverified answer to GET /auth/device-web-auth/poll/:code means. */
enum class DevicePollOutcome { PENDING, EXPIRED, CLAIMED, UNKNOWN }

/**
 * The server deletes a code when a poll exchanges it for a session, and otherwise only after it
 * expires. So "Code not found" before expiry means another poller took the session, once this
 * app has seen the code waiting. Before that it can be a read replica that hasn't caught up with
 * the new code.
 */
fun devicePollOutcome(message: String?, seenPending: Boolean): DevicePollOutcome {
    val m = message.orEmpty()
    return when {
        m.contains("expired") -> DevicePollOutcome.EXPIRED
        m.contains("not found") -> if (seenPending) DevicePollOutcome.CLAIMED else DevicePollOutcome.UNKNOWN
        else -> DevicePollOutcome.PENDING
    }
}

/**
 * The code's state ("Code not yet verified", "Code expired", "Code not found"). The server puts
 * it in the response wrapper's message, not in data, so the data class never sees it.
 */
fun devicePollMessage(body: String): String? = runCatching {
    val message = (Json.parseToJsonElement(body) as? JsonObject)?.get("message")
    (message as? JsonPrimitive)?.contentOrNull
}.getOrNull()

/**
 * Whether a failed poll is worth trying again: the network dropped or timed out, a captive portal
 * or proxy answered with something that isn't the API, or the server is busy or restarting. Any
 * other HTTP error is the server's answer for this code (a 401 means the login that approved it is
 * no longer valid, and the server has deleted it), so polling again can't help.
 */
fun isTransientPollError(e: Throwable): Boolean = when (e) {
    is APIError.NetworkError, is APIError.InvalidResponse, is APIError.DecodingError -> true
    is APIError.HttpError -> e.status == 408 || e.status == 429 || e.status >= 500
    else -> false
}

/** The wait before the next poll after [failures] failed polls in a row: 1 s, 2 s, 4 s, then 5 s. */
fun pollRetryDelayMs(failures: Int): Long =
    if (failures <= 1) 1000L else minOf(1000L shl minOf(failures - 1, 3), 5000L)

const val DEVICE_CODE_CLAIMED_MESSAGE =
    "Another device used this sign-in code before this app could. If you approved it, someone " +
        "else may be signed in to your account: changing your password signs out every other " +
        "session. Then try again."
