package splice.server.signin

import io.ktor.http.HttpHeaders
import io.ktor.server.application.ApplicationCall
import io.ktor.server.plugins.origin
import splice.core.wire.HttpStatus
import splice.http.RefusalVoice
import splice.server.caller.ClientAddresses
import splice.server.profile.MinuteStarts
import java.time.Clock
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/** Browser and CLI code exchanges share the same per-client rate budget. */
internal class SigninAttempts(private val addresses: ClientAddresses, private val clock: Clock) {
    private val tries = ConcurrentHashMap<String, MinuteStarts>()
    private val forgotAt = AtomicLong(Long.MIN_VALUE / 2)

    fun address(call: ApplicationCall): String {
        val forwarded = call.request.headers.getAll(HttpHeaders.XForwardedFor)?.joinToString(",")
        return addresses.of(call.request.origin.remoteAddress, forwarded)
    }

    suspend fun admit(call: ApplicationCall, address: String, cap: Int, voice: RefusalVoice): Boolean {
        val wait = waitFor(address, cap) ?: return true
        call.response.headers.append(HttpHeaders.RetryAfter, wait.toString())
        val why = "too many sign-ins from this address (rate_per_minute = $cap); try again in $wait s"
        voice.refuse(call, HttpStatus.TOO_MANY_REQUESTS, why)
        return false
    }

    private fun waitFor(address: String, cap: Int): Long? {
        if (cap <= 0) return null
        val now = clock.millis()
        forgetIdle(now)
        var wait: Long? = null
        // One address's count is read and added to as one step of the map, so no other step can forget it between.
        tries.compute(address) { _, had ->
            val starts = had ?: MinuteStarts()
            wait = starts.waitFor(cap.toLong(), now)
            if (wait == null) starts.add(now)
            starts
        }
        return wait
    }

    /** Forgets each address with no try in the last minute, once the map is past its size and at most once a minute:
     *  a try is counted for a minute, so a sooner pass would find the same ones still counted. */
    private fun forgetIdle(now: Long) {
        val last = forgotAt.get()
        val due = tries.size > MAX_TRACKED_ADDRESSES && now - last >= FORGET_EVERY_MS
        if (!due || !forgotAt.compareAndSet(last, now)) return
        for (address in tries.keys) {
            tries.computeIfPresent(address) { _, starts -> starts.takeIf { it.count(now) > 0L } }
        }
    }
}

// Forget idle entries once the map grows past an ordinary team's client population.
private const val MAX_TRACKED_ADDRESSES = 4_096

// why: a try stays counted for a minute, so that is how often a pass over the map can find any to forget.
private const val FORGET_EVERY_MS = 60_000L
