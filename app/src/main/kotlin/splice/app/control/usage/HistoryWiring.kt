// NEW: Oct 10, 2026 — Settings > Your data's one history window, wired: the two calls the row
// makes, the scan cache they share, where a chosen window is persisted, and every other store the
// same save has to trim.
//
// When a person says yes to "Delete 25,877 turns", everything history
// covers is gone at that moment — the request records, the hourly spending totals, and the message
// edges — trimmed at the same delete_before_epoch_ms by the same PUT. The stores take the new
// window live, with no restart, because someone who chose "Today only" for privacy and still saw
// last week's spend on Usage has been told something false.
package splice.app.control.usage

import io.ktor.http.HttpStatusCode
import io.ktor.server.request.receiveText
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.put
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
import splice.app.control.LiveBooks
import splice.app.control.UsageMountPorts
import splice.app.control.kept.CodeModeKept
import splice.app.control.kept.CodeModeLiveStores
import splice.app.control.kept.CompactionSummariesKept
import splice.app.control.kept.StoreKeptRoutes
import splice.app.control.kept.TranscriptCopiesKept
import splice.app.control.mount.ControlGuard
import splice.app.control.mount.KeptHistoryStores
import splice.app.control.mount.RetainedChanges
import splice.codemode.bridge.state.kept.CodeModeKeptStore
import splice.core.config.Knob
import splice.core.util.Cancellables
import splice.core.util.SafeFailureText
import splice.head.perf.HistoryDays
import splice.head.perf.HistoryRoutes
import splice.head.perf.HistoryStores
import splice.head.perf.HistoryWindowStore
import splice.head.perf.SessionTotals
import splice.head.perf.TurnKeptRoutes
import splice.head.usage.EconomicsStore
import splice.http.JsonReply
import splice.sessions.activity.SparedEdges
import splice.storage.config.ConfigService
import splice.usage.sources.EconomicsStoreSource

private const val HISTORY_PATH = "/api/history"

/** Settings > Your data's history row: what is held, what a shorter window would delete, and the
 *  save that deletes exactly that. */
internal class HistoryWiring(
    private val ports: UsageMountPorts,
    private val config: ConfigService,
    private val guard: ControlGuard,
    private val fileIo: CoroutineDispatcher,
    /** Read at every save, never captured: the stores the turns are WRITTEN into, a head's or a gateway
     *  provider's, not new ones over the same files, because the save has to trim the instances serving
     *  the console or the next read is served the old buckets. Read live so a head that joined after this
     *  mounted is trimmed too. */
    private val books: LiveBooks,
) {
    // The scan cache lives here, across calls; the routes are built per call like every other
    // console port, so a port wired after mount is still read.
    private val inventory = HistoryDays()
    private val changes = RetainedChanges(fileIo)

    private val window = HistoryWindowStore { text ->
        val written = config.patch(mapOf(Knob.HISTORY_RETENTION_DAYS.key to text))
        written.rejected.values.firstOrNull() ?: written.notPersisted
    }

    // Everything else the window covers, cut at the same moment as the records. EVERY store is tried, whatever an
    // earlier one did, and the FIRST that could not be cut is named: a save that did not do all of what it said has
    // to say so rather than report a clean "Applied", and one store's failure leaves no later store untrimmed.
    private val stores = HistoryStores { momentMs ->
        listOfNotNull(hours(momentMs), sessions(momentMs), edges(momentMs), kept()?.trimBefore(momentMs)).firstOrNull()
    }

    /** Every live store of session totals, by the key its file is named with. */
    private fun liveTotals(): Map<String, SessionTotals> = books.all().mapNotNull { (key, book) ->
        book.perf?.sessionTotals?.let { key to it }
    }.toMap()

    private fun kept(): KeptHistoryStores? = ports.turnStatistics?.let { KeptHistoryStores(it, liveCodeMode) }

    /** Open Code Mode repositories by head key, read at each census, cut, or clear. */
    private val liveCodeMode = object : CodeModeLiveStores {
        override fun open(): Map<String, CodeModeKeptStore> =
            ports.turns.codeMode?.keptStores().orEmpty()
    }

    private fun economics(): List<EconomicsStore> =
        books.all().values.mapNotNull { (it.sources.economics as? EconomicsStoreSource)?.store }

    /** Every book's hourly spending totals trimmed, naming the first one that could not be. */
    private fun hours(momentMs: Long): String? = economics().mapNotNull { store ->
        Cancellables.runCatchingCancellable { store.trimBefore(momentMs) }.exceptionOrNull()?.let {
            "the spending totals: ${SafeFailureText.render(it)}"
        }
    }.firstOrNull()

    /** What each finished session cost. A session whose last activity is
     *  before the cut loses its total, and one working inside the window keeps it, because that is
     *  live work. Resumability is not the test: nearly every session is resumable while its
     *  transcript exists, so that exception would keep months of spend after "Today only". */
    private fun sessions(momentMs: Long): String? = liveTotals().values
        .mapNotNull { store ->
            Cancellables.runCatchingCancellable { store.trimBefore(momentMs) }.exceptionOrNull()?.let {
                "what each session cost: ${SafeFailureText.render(it)}"
            }
        }.firstOrNull()

    /** The message edges, which are the record of who a person messaged, minus the ones an active
     *  team still needs. An install with no activity stores has none. */
    private fun edges(momentMs: Long): String? {
        val store = ports.activity?.edges ?: return null
        return Cancellables.runCatchingCancellable { store.trimBefore(momentMs, spared()) }
            .exceptionOrNull()?.let { "the message edges: ${SafeFailureText.render(it)}" }
    }

    /** The sessions bound to a team that is still going: their edges are the record of a
     *  conversation still happening, so a cut leaves them where they are. */
    private fun spared(): SparedEdges {
        val live = ports.teams?.teams().orEmpty()
            .filterNot { it.archived }
            .flatMapTo(HashSet()) { team -> team.slots.mapNotNull { it.session } }
        return SparedEdges { edge -> edge.from in live || edge.toSession in live }
    }

    fun register(route: Route) {
        route.get(HISTORY_PATH) {
            guard.guarded(call) {
                val days = call.request.queryParameters["days"]
                changes.read(call, HISTORY_PATH) { routes().read(config.getConfig().historyWindow, days) }
            }
        }
        route.put(HISTORY_PATH) {
            guard.guarded(call) {
                val asked = call.receiveText()
                changes.change(call, HISTORY_PATH, asked) { routes().save(asked) }
            }
        }
        route.delete("/api/kept/turns") {
            guard.guarded(call) {
                changes.change(call, HISTORY_PATH) {
                    TurnKeptRoutes(ports.turnStatistics, liveTotals()).delete()
                }
            }
        }
        route.get("/api/kept/stores") {
            guard.guarded(call) { withContext(fileIo) { storeRoutes()?.kept() ?: unwired }.send(call) }
        }
        route.delete("/api/kept/stores/{name}") {
            guard.guarded(call) {
                val name = call.parameters["name"].orEmpty()
                withContext(fileIo) { storeRoutes()?.delete(name) ?: unwired }.send(call)
            }
        }
    }

    /** The three stores no count reached before: the transcript copies, the parked compaction summaries and code mode
     *  work, each cleared by its own call. */
    private fun storeRoutes() = ports.turnStatistics?.let { state ->
        StoreKeptRoutes(
            mapOf(
                "transcript_copies" to TranscriptCopiesKept(state),
                "compaction_summaries" to CompactionSummariesKept(state),
                "code_mode" to CodeModeKept(state, liveCodeMode),
            ),
        )
    }

    private val unwired = JsonReply(HttpStatusCode.ServiceUnavailable, """{"error":"the state paths are not wired"}""")

    private fun routes() = HistoryRoutes(ports.turnStatistics, window, stores, inventory = inventory)
}
