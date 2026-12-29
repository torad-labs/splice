// The openrouter head's turns as the daemon's own TraceStore writes them, for tests that read the trace back.
package splice.head.trace

import org.junit.jupiter.api.Assertions.assertTrue
import splice.core.perf.PerfSnapshot
import splice.core.turn.ReasoningDisplay
import splice.core.turn.TurnMeta
import splice.core.turn.TurnReasoning
import splice.core.turn.TurnRoute
import splice.core.turn.TurnScope
import splice.core.util.WallClock
import splice.head.syntheticTraceStore
import splice.head.syntheticWireRequest
import splice.head.wire.ClientInbound
import splice.head.wire.TurnIdMint
import splice.head.wire.TurnTrace
import splice.storage.ActivityDays
import splice.storage.io.AsyncFileIo
import splice.upstream.sse.WireAttempt
import splice.upstream.sse.WireResponse
import java.nio.file.Path

private const val HEAD = "openrouter"
private const val DAY_ONE = 1_789_725_600_000L // 2026-09-18T10:00Z
private const val SECOND = 1_000L

/** A turn of the openrouter head in [session]. */
internal fun openRouterMeta(session: String) = TurnMeta(
    compact = false,
    reasoning = TurnReasoning(
        showReasoning = ReasoningDisplay.TEXT,
        effort = "medium",
        summary = null,
        budgetTokens = null,
    ),
    route = TurnRoute(
        stream = true,
        originalModel = "claude-openrouter--m1",
        upstreamModel = "m1",
        clientMaxTokens = 8000,
    ),
    scope = TurnScope(sessionId = session),
)

/** Writes turns under [dir] with the ids a test names, each upstream send carrying the body [sent]. The clock starts at
 *  2026-09-18T10:00Z and moves a second before every send and ending. */
internal class TraceTurnWriter(dir: Path, private val sent: String = "{}") {
    /** What the next record is stamped with; a test sets it to start another day. */
    var now = DAY_ONE

    private val ids = ArrayDeque<String>()
    private val store = syntheticTraceStore(
        ActivityDays(dir, HEAD, 30, WallClock { now }, true),
        HEAD,
        maxBodyChars = 1 shl 20,
        now = WallClock { now },
        ids = TurnIdMint { ids.removeFirst() },
    )

    /** Begins the turn [id], which stays open until its [Turn.end]. */
    fun turn(id: String): Turn {
        ids += id
        val inbound = ClientInbound("POST", "/v1/messages", emptyMap(), """{"turn":"$id"}""")
        return Turn(store.begin(openRouterMeta("alpha-session"), inbound))
    }

    /** A turn that made [sends] upstream sends and ended. */
    fun done(id: String, sends: Int = 1) {
        val turn = turn(id)
        (1..sends).forEach { turn.send(it) }
        turn.end()
    }

    /** Returns once every record written so far is on disk. */
    fun drained() = assertTrue(AsyncFileIo.drain(), "the file lane drained")

    inner class Turn(private val trace: TurnTrace) {
        /** The [n]th upstream send of this turn, a second after the last record. */
        fun send(n: Int = 1) {
            now += SECOND
            val request = syntheticWireRequest("https://openrouter.ai/api/v1", sent)
            trace.attempted(WireAttempt(n, request, WireResponse(200, emptyMap(), null), null, 40))
        }

        fun end() {
            now += SECOND
            trace.finish("ok", PerfSnapshot(mapOf("total" to 120L), emptyMap()))
        }
    }
}
