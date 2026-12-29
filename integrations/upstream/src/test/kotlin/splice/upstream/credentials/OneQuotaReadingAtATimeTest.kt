// NEW: an admission takes a login's usage snapshot, and before it publishes it a newer reading arrives and is
// published by its own listener. The older snapshot used to be published and weighed after the newer one, so the
// login's week read used up again and the next look at the same newer reading looked like another early reset: it
// ended a hold the provider had put on the login since, and the turn was sent to the login it had just refused.
// Driven as a turn is: the pool chooses, and the upstream's socket says which login was sent.
package splice.upstream.credentials

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import splice.core.auth.AuthDescription
import splice.core.auth.Credentials
import splice.core.auth.RefreshableAuthProvider
import splice.core.usage.ModelQuota
import splice.core.usage.PlanLimit
import splice.core.usage.QuotaSnapshot
import splice.core.util.ElapsedClock
import splice.core.util.WallClock
import splice.upstream.failure.Replies
import splice.upstream.retry.RateLimitCooldown
import splice.upstream.testing.OpenAiTestReplies
import splice.upstream.transport.PostContext
import splice.upstream.transport.PostRecovery
import splice.upstream.transport.UpstreamClient
import splice.upstream.transport.UpstreamTransport
import splice.upstream.transport.posted
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

private const val AT_S = 1_000L
private const val FABLE = "claude-fable-5-2"
private const val POST_MS = 60_000L
private const val REPLY_BYTES = 64

class OneQuotaReadingAtATimeTest {
    private class Pause {
        val taken = CountDownLatch(1)
        val go = CountDownLatch(1)
    }

    /** A login's usage as its tracker keeps it: the latest reading, whose arrival its listener hears. The next
     *  snapshot after [pauseNext] is taken and then waits, as a thread that lost the processor there does. */
    private class Readings(first: QuotaSnapshot) : AccountQuotaSource {
        private val latest = AtomicReference(first)
        private val pause = AtomicReference<Pause?>(null)
        private val listener = AtomicReference<Runnable?>(null)

        override fun snapshot(): QuotaSnapshot {
            val taken = latest.get()
            pause.getAndSet(null)?.let { pausing ->
                pausing.taken.countDown()
                pausing.go.await()
            }
            return taken
        }

        override fun onRead(listener: Runnable) {
            this.listener.set(listener)
        }

        fun pauseNext(): Pause = Pause().also(pause::set)

        fun record(reading: QuotaSnapshot) {
            latest.set(reading)
            listener.get()?.run()
        }
    }

    private fun fableAt(percent: Double) = QuotaSnapshot(models = listOf(ModelQuota("Fable", percent)))

    private fun login(label: String, readings: AccountQuotaSource) = PoolAccount(
        label = label,
        primary = label == "one",
        auth = object : RefreshableAuthProvider {
            override suspend fun credentials(): Credentials = Credentials.Bearer(label)
            override suspend fun refresh(): Credentials = credentials()
            override suspend fun describe(): AuthDescription = AuthDescription(true, "test")
        },
        quota = readings,
        cooldown = RateLimitCooldown(ElapsedClock { 0L }, wallClock = WallClock { AT_S * 1_000L }),
    )

    /** Anthropic refuses a Fable turn on [login]: that model's week is spent until tomorrow. */
    private fun refuseFable(login: PoolAccount) {
        login.cooldown.planHold.hold(PlanLimit("seven_day_overage_included", AT_S + 86_400L, model = FABLE)) {}
    }

    /** The login a new Fable session's turn is sent on. */
    private fun sentOn(pool: AccountPool, session: String): String {
        val sent = CopyOnWriteArrayList<String>()
        val server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
        server.createContext("/") { exchange ->
            sent += exchange.requestHeaders.getFirst("Authorization").removePrefix("Bearer ")
            exchange.sendResponseHeaders(200, -1)
            exchange.close()
        }
        server.start()
        try {
            val chosen = (pool.select(session, emptySet(), null, FABLE) as Selection.Chosen).account.account
            val context = PostContext(
                url = "http://127.0.0.1:${server.address.port}/v1",
                auth = chosen.auth,
                extraHeaders = { emptyMap() },
                replies = Replies(OpenAiTestReplies),
                recovery = PostRecovery(clientFrameEmitted = { false }),
            )
            val client = UpstreamClient(POST_MS, client = UpstreamTransport().defaultClient(POST_MS))
            val _ = runBlocking { client.posted(context, "{}") { it.bodyTextLimited(REPLY_BYTES) } }
        } finally {
            server.stop(0)
        }
        return sent.single()
    }

    @Test
    fun `a reading taken before a newer one never undoes it, so one early reset ends one hold`() {
        val readings = Readings(fableAt(100.0))
        val one = login("one", readings)
        val pool = AccountPool(listOf(one, login("two", AccountQuotaSource { null })), WallClock { AT_S * 1_000L })
        val resets = CopyOnWriteArrayList<String>()
        pool.joins.whenEarlyReset(EarlyResetHeard { label, ended -> resets += "$label: $ended" })
        refuseFable(one)
        assertEquals("two", sentOn(pool, "held"))

        val pause = readings.pauseNext()
        val admission = thread { pool.select("admitted", emptySet(), null, FABLE) }
        pause.taken.await()
        // The person resets the login at the provider. Its reading is published now, or waits for the older one.
        val arrival = thread { readings.record(fableAt(0.0)) }
        while (arrival.isAlive && arrival.state != Thread.State.BLOCKED) Thread.onSpinWait()
        pause.go.countDown()
        admission.join()
        arrival.join()
        assertEquals(listOf("one: [$FABLE]"), resets.toList(), "the early reset is heard once")

        // The provider refuses the model again before any other reading arrives.
        refuseFable(one)

        assertEquals("two", sentOn(pool, "refused-again"), "the same reading is no second reset")
        assertEquals(listOf("one: [$FABLE]"), resets.toList())
    }
}
