// NEW: V4-127, FEATURES.md §6 — GET /api/perf/turns?head=&n=&since=, the console's per-turn view.
//
// WHY THIS IS NOT /api/perf WITH A FLAG. That route answers "where did the latency go" by folding a
// tail into per-stage percentiles, and to do it it reads `tailNumeric` — a projection that keeps only
// the values which parse as Long. Every string-and-flag fact the writer stamped on the row (which
// model, which session, which account, whether the cache was cold, whether the turn compacted) is
// dropped by that projection BEFORE any consumer sees it. The console's turn list is made of exactly
// those facts, so it needs the rows, not a summary of their numbers: this route reads the file source
// directly and reports each row whole.
//
// THE PAYLOAD SAYS WHAT IT IS NOT SHOWING. Two numbers ride beside the rows and neither is
// decoration: `count` is the rows of the window the filters match (V4-444, [TurnsFilter]; with no
// filter, the window's own size), and `truncated` is whether the newest-n clamp cut anything. A
// payload carrying only the rows cannot distinguish "the head was idle" from "the newest n were all
// that fit", and the console would draw the second as the first. The reader's own `read_error`
// rides through for the same reason the summary carries it: a generation that could not be read is
// missing rows, and a page rendered clean over a holed file is the defect the coverage note exists
// to break.
//
// BOTH LOOKUPS ARE THE SUMMARY'S, NOT COPIES. The default window is `PerfWindow.H24.ms` — the same
// 24h `/api/perf/summary` answers an absent window with — and the default/clamp bounds match the tail
// this family already clamps, so the two routes cannot disagree about what "the last 24 hours" means.
package splice.usage.perf

import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.respondText
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import splice.core.util.WallClock
import splice.usage.USAGE_READ_PENDING_HEADER
import splice.usage.UsageHead
import splice.usage.UsageHeadLookup
import splice.usage.UsageReadPreparation
import splice.usage.perf.query.PerfQueryHttp

/** Answered for a head whose owner never wired a perf row source. NOT an empty `rows` array: an empty
 *  list says "this head served no turns", which is a confident false negative about a head that is
 *  serving them right now — the same harm the 400-not-404 rule below prevents, and the same discipline
 *  the doctor route carries for its unwired port. */
private const val UNWIRED_TURNS =
    "the daemon wired no perf row source for this head; /api/perf/turns cannot report its turns"

public class PerfRoutes(
    private val heads: UsageHeadLookup,
    /** Read per request rather than captured: an absent `since` is resolved against NOW, and a
     *  console that has been polling for hours must not keep asking about the hour it started in. */
    private val clock: WallClock = WallClock(System::currentTimeMillis),
    /** Optional cold-read preparation supplied by the application; null keeps synchronous reads. */
    private val preparation: UsageReadPreparation? = null,
    /** Which project each request's session belongs to, taken once per request. */
    private val projects: RequestProjects = RequestProjects { NoProjectTags },
    /** How each head's recorded account values read (labels only, Oct 12). The default leaves every value as recorded. */
    private val accounts: RecordedAccounts = RecordedAccounts { HeadAccountNames { null } },
) {
    private val parser = PerfRequestParser(clock)
    private val reducer = PerfWindowReducer(heads)

    public suspend fun turns(call: ApplicationCall) {
        if (!PerfQueryHttp.refusedLegacy(call, "rows")) {
            legacyTurns(call)
        }
    }

    private suspend fun legacyTurns(call: ApplicationCall) {
        val name = call.request.queryParameters["head"].orEmpty()
        val matches = if (name.isBlank()) emptyList() else heads.byName(name).ifEmpty { heads.unlisted(name) }
        if (matches.isEmpty()) {
            // 400 naming the head, never 404 — the console reads 404 on this path as route-not-built,
            // which is the same rule /api/compaction/instructions answers to, for the same console.
            refuse(call, "unknown head: $name", HttpStatusCode.BadRequest)
            return
        }

        val tags = RequestedTags(projects)
        val asked = when (val parsed = parser.parseTurns(call.request.queryParameters, tags)) {
            is PerfTurnsAskResult.Parsed -> parsed.window
            is PerfTurnsAskResult.Refused -> {
                refuse(call, parsed.message, HttpStatusCode.BadRequest)
                return
            }
        }

        val wired = matches.filter { it.sinks.perfRows != null }
        if (wired.isEmpty()) {
            refuse(call, UNWIRED_TURNS, HttpStatusCode.ServiceUnavailable)
            return
        }
        // a head still preparing answers pending, decided first: its reply reads no row, so it asks neither the roster
        // nor the session registry (a pending reply that built both waited 27 s in the startup scan)
        val pending = preparation?.takeIf { call.request.headers[USAGE_READ_PENDING_HEADER] == "1" }
            ?.requestsPending(wired, asked.since).orEmpty()
        val read = wired.filter { it.key !in pending }
        // taken here, outside every head's row lock, rather than by the first row that asks
        if (read.isNotEmpty()) {
            tags.take()
            asked.takeProjects()
        }
        // read before the body is built: naming a login asks the roster, which suspends
        val names = read.associate { it.key to accounts.forHead(it.key) }

        call.respondText(
            buildJsonObject {
                putJsonArray("heads") {
                    matches.forEach { head -> add(headEntry(head, asked, pending, names)) }
                }
            }.toString(),
            ContentType.Application.Json,
        )
    }

    private fun headEntry(
        head: UsageHead,
        asked: AskedWindow,
        pending: Set<String>,
        names: Map<String, HeadAccountNames>,
    ): JsonObject {
        val source = head.sinks.perfRows
        // A head that cannot answer is still LISTED, with its reason in place of its
        // rows: dropping it would leave a shared wrapper command reporting one head's
        // turns as if they were both, and the rows carry their own head key precisely
        // so that the multi-match case never conflates two heads' traffic.
        return when {
            source == null -> buildJsonObject {
                put("key", head.key)
                put("error", UNWIRED_TURNS)
            }
            head.key in pending -> buildJsonObject {
                put("key", head.key)
                put("read_pending", true)
                putJsonArray("rows") { }
            }
            else -> reducer.reduce(head, source, asked, names.getValue(head.key))
        }
    }

    /** What a reply of `in_tokens` and `out_tokens` on `head` costs: the decision a recorded request gets. */
    public suspend fun price(call: ApplicationCall) {
        val query = call.request.queryParameters
        val name = query["head"].orEmpty()
        val head = heads.byName(name).firstOrNull { it.key == name }
        val tokensIn = query["in_tokens"]?.toLongOrNull()
        val tokensOut = query["out_tokens"]?.toLongOrNull()
        when {
            head == null -> refuse(call, "unknown head: $name", HttpStatusCode.BadRequest)
            tokensIn == null || tokensOut == null ->
                refuse(call, "in_tokens and out_tokens are both required numbers", HttpStatusCode.BadRequest)
            else -> {
                val reply = RepliedTokens(query["model"], query["account"], tokensIn, tokensOut)
                val priced = ReplyPrice(heads).json(head, reply, clock())
                call.respondText(priced.toString(), ContentType.Application.Json)
            }
        }
    }

    private suspend fun refuse(call: ApplicationCall, message: String, status: HttpStatusCode) {
        call.respondText(
            buildJsonObject { put("error", message) }.toString(),
            ContentType.Application.Json,
            status,
        )
    }
}
