// NEW: ChatGPT (Splice). Which model answers a request to title a thread.
//
// The ChatGPT app, and Codex in it, titles a new thread with a request of its own, apart from the thread's turns and
// for a small model it names itself (`gpt-6-luna` on Jan 2, 2027), whatever the thread runs on. Where a provider
// serves that model, the request is answered like any other. Where none does, the gateway answers it with the model
// the thread itself is using, rather than leave every thread of the app titled by its first words.
//
// A title request says what it is in Codex's turn metadata (`turn_trigger: "thread_title"`) and carries no id of the
// thread it titles: it is a thread of its own. What ties the two is the installation that sent both and when each
// began, the title a fraction of a second after the thread's first turn. Their order at the gateway is not theirs to
// keep: the title was seen here more than a second ahead of the turn it titles. So a title waits a bounded moment for
// a turn of its installation that began beside it, and is otherwise answered with the model that installation asked
// for last. With neither, the caller's first listed model answers, which is the one a new thread starts on
// (ResponsesDoor).
//
// Only a title request is answered this way. Every other request for a model nobody serves is refused by name.
package splice.desktop

import io.ktor.http.Headers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import splice.core.util.Cancellables
import splice.core.util.HandledFailures
import splice.core.util.JsonScalars
import splice.core.util.LruSizing
import kotlin.math.abs

/** What Codex's turn metadata says of one request: the [installation] that sent it, when its turn [startedAtMs], and
 *  whether it asks for a thread's [title]. */
internal data class CodexTurn(val installation: String?, val startedAtMs: Long?, val title: Boolean)

internal class CodexTurns {
    /** The metadata of the request with [headers] and [body]: the header Codex sends it in, or the copy in the body's
     *  `client_metadata`. A request with neither, or with one that does not read, is no thread's title. */
    fun of(headers: Headers, body: JsonObject): CodexTurn {
        val text = headers[CODEX_TURN_METADATA]
            ?: JsonScalars.str(body[CODEX_CLIENT_METADATA] as? JsonObject, CODEX_TURN_METADATA)
        val stated = text?.let { raw ->
            Cancellables.runCatchingBestEffort { Json.parseToJsonElement(raw) as? JsonObject }
                .onFailure { HandledFailures.record("gateway.responses.turn_metadata", it) }
                .getOrNull()
        }
        return CodexTurn(
            JsonScalars.str(stated, "installation_id")?.takeIf(String::isNotBlank),
            JsonScalars.str(stated, "turn_started_at_unix_ms")?.toLongOrNull(),
            JsonScalars.str(stated, "turn_trigger") == TITLE_TRIGGER,
        )
    }
}

internal class ThreadTitles(private val waitMs: Long = TITLE_WAIT_MS) {
    private data class Seen(val startedAtMs: Long?, val model: String)

    /** The last turns of each installation, the latest last; the installation quiet longest goes when there are too
     *  many. Several are kept of each, since a thread at work sends a request every few seconds beside a new one. */
    private val turns = object : LinkedHashMap<String, ArrayDeque<Seen>>(
        LruSizing.INITIAL_CAPACITY,
        LruSizing.LOAD_FACTOR,
        true,
    ) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, ArrayDeque<Seen>>): Boolean =
            size > INSTALLATIONS_KEPT
    }

    /** How many turns have been sent on: a title that is waiting for its thread's first turn wakes on each. */
    private val sent = MutableStateFlow(0L)

    /** A request of a thread's own [turn], asking for [model], which the gateway sends on. */
    fun turned(turn: CodexTurn, model: String) {
        val installation = turn.installation ?: return
        synchronized(turns) {
            val kept = turns.getOrPut(installation) { ArrayDeque() }
            kept.removeAll { it.startedAtMs == turn.startedAtMs }
            kept.addLast(Seen(turn.startedAtMs, model))
            while (kept.size > TURNS_KEPT) kept.removeFirst()
        }
        sent.update { it + 1 }
    }

    /** The model the thread [title] is for is using, as that thread asked for it; null when its installation has
     *  sent no turn. Waits up to the bound for the thread's first turn, which can reach the gateway after its title. */
    suspend fun modelOf(title: CodexTurn): String? {
        val installation = title.installation ?: return null
        // Looked at once as things stand, then again each time a turn is sent on, with no clock between.
        val beside = withTimeoutOrNull(waitMs) { sent.mapNotNull { beside(installation, title) }.first() }
        return beside ?: synchronized(turns) { turns[installation]?.lastOrNull()?.model }
    }

    /** The model of the turn of [installation] that began nearest [title], among those that began beside it: a
     *  thread's first turn begins a moment before its title is asked for. */
    private fun beside(installation: String, title: CodexTurn): String? {
        val asked = title.startedAtMs ?: return null
        return synchronized(turns) {
            turns[installation].orEmpty()
                .mapNotNull { seen -> seen.startedAtMs?.let { abs(asked - it) to seen.model } }
                .filter { (apart, _) -> apart <= TITLE_BESIDE_MS }
                .minByOrNull { (apart, _) -> apart }?.second
        }
    }
}

private const val CODEX_TURN_METADATA = "x-codex-turn-metadata"
private const val CODEX_CLIENT_METADATA = "client_metadata"
private const val TITLE_TRIGGER = "thread_title"

// why: the title was seen 1.25 s ahead of the turn it titles on a thread's first request; 5 s covers a slow first
// turn, and only a title whose thread never sends one waits that long.
private const val TITLE_WAIT_MS = 5_000L

// why: the two began 200 ms apart as recorded; 5 s tells a thread's own first turn from an earlier thread's.
private const val TITLE_BESIDE_MS = 5_000L

private const val INSTALLATIONS_KEPT = 256
private const val TURNS_KEPT = 16
