// NEW: the pages the console's trace view reads one captured request body through, over a trace a store wrote.
package splice.head.trace

import io.ktor.client.request.get
import io.ktor.client.request.parameter
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.Dispatchers
import org.junit.jupiter.api.Assertions.assertTrue
import splice.core.perf.PerfSnapshot
import splice.core.turn.ReasoningDisplay
import splice.core.turn.TurnMeta
import splice.core.turn.TurnReasoning
import splice.core.turn.TurnRoute
import splice.core.turn.TurnScope
import splice.core.util.WallClock
import splice.head.TurnsHead
import splice.head.TurnsHeadLookup
import splice.head.compact.CompactView
import splice.head.compact.HeadCompactSource
import splice.head.syntheticHeapBudget
import splice.head.syntheticTraceStore
import splice.head.wire.ClientInbound
import splice.head.wire.TurnIdMint
import splice.storage.ActivityDays
import splice.storage.io.AsyncFileIo
import java.nio.file.Path

private const val PAGES_HEAD = "openrouter"
private const val PAGES_TURN = "document-turn"

/** Sep 18, 2026, 10:00 UTC. */
private val PAGES_AT = WallClock { 1_789_725_600_000L }

/** One turn saved under [dir], whose request body was [body]. */
internal class TraceDocumentPages(private val dir: Path, body: String) {
    private val meta = TurnMeta(
        compact = false,
        reasoning = TurnReasoning(ReasoningDisplay.TEXT, effort = "medium", summary = null, budgetTokens = null),
        route = TurnRoute(stream = true, originalModel = "m", upstreamModel = "m", clientMaxTokens = 64),
        scope = TurnScope(sessionId = "session"),
    )
    private val noCompaction = object : HeadCompactSource {
        override fun summary(tailN: Int) = CompactView(0, emptyMap(), emptyList())
    }

    init {
        val days = ActivityDays(dir, PAGES_HEAD, 7, PAGES_AT, ownerOnly = true)
        syntheticTraceStore(days, PAGES_HEAD, maxBodyChars = 1 shl 20, now = PAGES_AT, ids = TurnIdMint { PAGES_TURN })
            .begin(meta, ClientInbound("POST", "/v1/messages", emptyMap(), body))
            .finish("ok", PerfSnapshot(emptyMap(), emptyMap()))
        assertTrue(AsyncFileIo.drain())
    }

    /** The status and body of the page at [path] from [offset] on, or from the start. */
    fun page(path: String, offset: String? = null): Pair<HttpStatusCode, String> {
        var answer: Pair<HttpStatusCode, String>? = null
        testApplication {
            val route = TraceRoute(
                TurnsHeadLookup { listOf(TurnsHead(PAGES_HEAD, noCompaction)) },
                TraceDirPort { dir },
                Dispatchers.Unconfined,
                syntheticHeapBudget(),
            )
            routing {
                get("/trace") {
                    val asked = call.request.queryParameters
                    val query = TraceDocumentQuery(PAGES_TURN, "turn", "client", asked["path"], asked["offset"])
                    route.read(PAGES_HEAD, PAGES_TURN, document = query).send(call)
                }
            }
            val response = client.get("/trace") {
                parameter("path", path)
                parameter("offset", offset)
            }
            answer = response.status to response.bodyAsText()
        }
        return checkNotNull(answer)
    }
}
