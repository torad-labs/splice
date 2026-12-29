// NEW: the stand-in head the control-server tests serve, and the wait for the server that serves it. A route under test
// reads a head's name, its health and its books, so a rig starts from the quiet head here and names only the readings
// its route reads.
package splice.app.control

import kotlinx.coroutines.delay
import splice.core.auth.AuthDescription
import splice.core.auth.AuthProvider
import splice.core.head.GateHealth
import splice.core.head.GateSlot
import splice.core.head.Head
import splice.core.head.HeadHealth
import splice.core.testing.TestPorts
import splice.diagnostics.logs.HeadLogSource
import splice.head.compact.CompactView
import splice.head.compact.HeadCompactSource
import splice.usage.quota.HeadUsageSource
import splice.usage.quota.RateLimitView
import splice.usage.quota.UsageView

private const val BIND_DEADLINE_NANOS = 10_000_000_000L
private const val BIND_POLL_MS = 25L

/** A head that serves nothing: it reports itself [up], and starting or stopping it does nothing. */
internal open class StandInHead(
    override val key: String,
    override val label: String = key,
    private val up: Boolean = true,
) : Head {
    override val port: Int = 0
    override suspend fun start() = Unit
    override suspend fun stop() = Unit
    override fun healthSnapshot(): HeadHealth = HeadHealth(up, up, port, "test")
}

/** The one turn a head's gate holds right now; null is an idle gate. */
internal fun interface GateReading {
    fun inFlight(): GateSlot?
}

/** A stand-in head whose gate holds what [gate] reads, asked at every health read so a test can change it. */
internal class GatedStandInHead(key: String, private val gate: GateReading) : StandInHead(key) {
    override fun healthSnapshot(): HeadHealth {
        val live = listOfNotNull(gate.inFlight())
        return super.healthSnapshot().copy(gate = GateHealth(inflight = live.size, live = live))
    }
}

/** A sign-in that holds no credentials and describes itself as [kind], signed in or not as [present] says. */
internal class NoCredentials(private val kind: String = "test", private val present: Boolean = false) : AuthProvider {
    override suspend fun credentials() = null
    override suspend fun describe() = AuthDescription(present, kind, emptyMap())
}

/** The books of a head that has answered nothing. */
internal fun emptySources(): HeadSources = HeadSources(
    usage = HeadUsageSource { UsageView(0, 0, RateLimitView(null, null, null)) },
    compact = object : HeadCompactSource {
        override fun summary(tailN: Int): CompactView = CompactView(0, emptyMap(), emptyList())
    },
    logs = object : HeadLogSource {
        override fun tail(lines: Int): String = ""
        override fun path(): String = ""
    },
)

/** [head] as the control server manages it. A rig that needs another surface copies the answer with it. */
internal fun managedStandIn(
    head: Head,
    auth: AuthProvider = NoCredentials(),
    sources: HeadSources = emptySources(),
): ManagedHead = ManagedHead(
    head = head,
    auth = auth,
    sources = sources,
    usageWarning = UsageWarningSource { UsageWarning(warnPct = 80, warnTokens5h = 0) },
)

/** Waits until this started server accepts connections on the port it bound. */
internal suspend fun ControlServer.awaitPort() {
    val deadline = System.nanoTime() + BIND_DEADLINE_NANOS
    while (System.nanoTime() < deadline) {
        if (TestPorts.listening(listeningPort)) return
        delay(BIND_POLL_MS)
    }
    error("the control server never bound :$listeningPort")
}
