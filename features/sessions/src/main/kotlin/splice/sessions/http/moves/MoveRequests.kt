package splice.sessions.http.moves

import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CompletableDeferred
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import splice.core.util.JsonScalars
import splice.http.JsonReply
import splice.sessions.http.Refusal
import splice.sessions.http.Refusals
import splice.sessions.registry.SessionProcess
import splice.sessions.registry.SessionRecord
import java.util.concurrent.ConcurrentHashMap

/** The same identity as SessionProcess.sameAs. A follow-up must never target a reused pid. */
internal object MoveIdentity {
    fun owner(process: SessionProcess?): String? = process?.let { "${it.pid}:${it.startedAt}:${it.procStart}" }

    fun turnAt(record: SessionRecord?, acts: Long): String? = record?.let {
        "${owner(it.process)}:$acts:${it.status.updatedAt ?: it.process.updatedAt}"
    }

    fun changed(): JsonReply = Refusals.reply(
        HttpStatusCode.Conflict,
        "The session's client changed. Check the new session before applying this destination.",
        Refusal.PANE_TAKEN,
    )
}

/** A follow-up carries only the consent that was given. Waiting never carries stop or clear. */
internal data class MoveRequest(
    val wanted: MovePlanner.Wanted,
    val owner: String? = null,
    val stop: Boolean = false,
    val turn: String? = null,
    val clear: Boolean = false,
    val draft: String? = null,
)

/** The single move whose reply is shared by matching callers. */
internal fun interface MoveAttempt {
    suspend operator fun invoke(): JsonReply
}

/** Share the outcome of an identical press. A second destination never interrupts a move in progress. */
internal class MoveRequests {
    private data class Flight(
        val request: MoveRequest,
        val answer: CompletableDeferred<JsonReply> = CompletableDeferred(),
    )

    private val active = ConcurrentHashMap<String, Flight>()
    private val waitingReasons = setOf(
        Refusal.WORKING.key,
        Refusal.FEEDBACK.key,
        Refusal.QUESTION.key,
        Refusal.DRAFT.key,
        Refusal.EXITING.key,
        Refusal.STOPPING.key,
    )

    fun read(body: JsonObject, target: MovePlanner.Wanted): MoveRequest {
        // Only omission permits a legacy unbound stop or clear. An empty or invalid supplied
        // value cannot grant consent over whatever turn or draft now happens to be visible.
        val turn = body["stop_turn"]?.let(JsonScalars::strIfString)
        return MoveRequest(
            target,
            owner = body["owner"]?.let(JsonScalars::strIfString),
            stop = body["stop"] == JsonPrimitive(true) || !turn.isNullOrEmpty(),
            turn = turn,
            clear = body["clear"] == JsonPrimitive(true),
            draft = body["draft"]?.let(JsonScalars::strIfString),
        )
    }

    suspend fun once(session: String, request: MoveRequest, run: MoveAttempt): JsonReply {
        val mine = Flight(request)
        val previous = active.putIfAbsent(session, mine)
        if (previous != null) {
            if (previous.request == request) return previous.answer.await()
            return movingAlready()
        }
        try {
            return run().also { mine.answer.complete(it) }
        } finally {
            mine.answer.cancel()
            active.remove(session, mine)
        }
    }

    fun movingAlready(): JsonReply = Refusals.reply(
        HttpStatusCode.Conflict,
        "Another move is in progress. Keep this destination to use after that move, or cancel it.",
        Refusal.MOVING,
    )

    /** A client may retain the destination and re-submit on idle, or explicitly interrupt this turn. */
    fun choices(reply: JsonReply, owner: String?): JsonReply {
        val body = JsonScalars.objectOrNull(Json, reply.body) ?: return reply
        val reason = JsonScalars.str(body, "reason") ?: return reply
        if (reason !in waitingReasons || owner == null) return reply
        return JsonReply(
            reply.status,
            buildJsonObject {
                body.forEach { (key, value) -> put(key, value) }
                put("owner", owner)
                put("when_idle", true)
                if (reason == Refusal.DRAFT.key) put("clear_with", "clear=true and the same draft text")
            }.toString(),
        )
    }
}
