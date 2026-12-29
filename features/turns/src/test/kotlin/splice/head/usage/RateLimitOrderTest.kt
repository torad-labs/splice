// Splice keeps the newest rate-limit reading its turns were answered with. Two turns can be answered at once, and the
// older answer was kept out only while the newer one still waited for its write: when the newer one was already on disk,
// the older one was written over it, and the tokens shown as left were from the answer before.
package splice.head.usage

import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.util.WallClock
import splice.head.headDeps
import splice.head.scripted.reply
import splice.head.withBookedHead
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.time.Duration.Companion.milliseconds

/** A clock that never shows one time twice, and that stops the first reader after [arm] once it has read its time. */
private class StoppingClock : WallClock {
    private val now = AtomicLong(System.currentTimeMillis())
    private val armed = AtomicBoolean(false)
    val reached = CountDownLatch(1)
    val release = CountDownLatch(1)

    fun arm() = armed.set(true)

    override fun invoke(): Long {
        val read = now.incrementAndGet()
        if (armed.getAndSet(false)) {
            reached.countDown()
            release.await()
        }
        return read
    }
}

class RateLimitOrderTest {
    @Test
    fun `an older answer's limits do not replace newer ones that are already on disk`(
        @TempDir tmp: Path,
    ) = runBlocking {
        val clock = StoppingClock()
        val usageFile = tmp.resolve("usage.json")
        val rateFile = tmp.resolve("ratelimit.json")
        val store = UsageStore(usageFile, rateFile, clock)
        val answer = { left: String ->
            reply {
                header("x-ratelimit-limit-tokens", "5000")
                header("x-ratelimit-remaining-tokens", left)
                responsesAnswer("Done.")
            }
        }
        val deps = headDeps(tmp)

        withBookedHead(deps.copy(stores = deps.stores.copy(usageStore = store))) {
            provider.script(answer("900"), answer("800"))
            clock.arm()
            // Its answer is dated and then goes no further, while the next turn is answered and written.
            val older = async { turn() }
            try {
                provider.awaitRequests(1)
                while (clock.reached.count > 0) delay(10.milliseconds)
                turn()
                store.flushNow()
                assertTrue("800" in Files.readString(rateFile), Files.readString(rateFile))
            } finally {
                clock.release.countDown()
            }
            older.await()
        }

        assertEquals(800L, UsageStore(usageFile, rateFile).readRateLimit()?.remainingTokens)
    }
}
