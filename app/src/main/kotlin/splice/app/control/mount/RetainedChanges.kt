package splice.app.control.mount

import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import splice.http.JsonReply
import java.util.UUID

// why: a long retention change must outlive the short HTTP request watching it.
private const val RETAINED_CHANGE_WAIT_MS = 5000L

// why: keep recently completed answers for a reader that reconnects, without retaining a history of requests.
private const val RECENT_CHANGES = 16

/** A single admitted deletion or history-window save. */
internal fun interface RetainedMutation {
    operator fun invoke(): JsonReply
}

/** A fresh inventory read, separate from following an existing deletion receipt. */
internal fun interface RetainedInventory {
    operator fun invoke(): JsonReply
}

/** Mount-local operations. Only the original request enters the file lane. A GET with the receipt can
 * wait again for the same outcome, even after later appends have changed what a new delete would take. */
internal class RetainedChanges(private val io: CoroutineDispatcher) {
    private data class Change(
        val target: String,
        val request: String?,
        val result: Deferred<JsonReply>,
        val id: String = UUID.randomUUID().toString(),
    )

    private val changes = LinkedHashMap<String, Change>()

    @Synchronized
    private fun begin(scope: CoroutineScope, target: String, request: String?, run: RetainedMutation): Change {
        val prior = changes.values.firstOrNull { it.target == target && !it.result.isCompleted }
        if (prior != null) return prior
        val finished = changes.values.filter { it.result.isCompleted }
        finished.dropLast(RECENT_CHANGES - 1).forEach { changes.remove(it.id) }
        val next = Change(target, request, scope.async { runInterruptible(io) { run() } })
        changes[next.id] = next
        return next
    }

    suspend fun change(call: ApplicationCall, target: String, request: String? = null, run: RetainedMutation) {
        val change = begin(call.application, target, request, run)
        if (change.request == request) {
            val receipt = call.request.headers["Prefer"] == "respond-async"
            (if (receipt) pending(change) else answer(change)).send(call)
        } else {
            // History and whole-turn deletion share files. A new cutoff needs a new inventory and confirmation.
            val conflict = buildJsonObject {
                put("deletion", change.id)
                put("progress", "${change.target}?deletion=${change.id}")
                put("error", "Another change is updating these records. Confirm the refreshed inventory afterward.")
            }
            JsonReply(HttpStatusCode.Conflict, conflict.toString()).send(call)
        }
    }

    suspend fun read(call: ApplicationCall, target: String, inventory: RetainedInventory) {
        val id = call.request.queryParameters["deletion"]
        val reply = if (id == null) {
            withContext(io) { inventory() }
        } else {
            val change = synchronized(this) { changes[id]?.takeIf { it.target == target } }
            if (change != null) {
                answer(change)
            } else {
                JsonReply(
                    HttpStatusCode.Gone,
                    """{"error":"Receipt expired. Outcome unknown. A plain GET shows the current inventory."}""",
                )
            }
        }
        reply.send(call)
    }

    private suspend fun answer(change: Change): JsonReply =
        withTimeoutOrNull(RETAINED_CHANGE_WAIT_MS) { change.result.await() } ?: pending(change)

    private fun pending(change: Change): JsonReply = JsonReply(
        HttpStatusCode.Accepted,
        buildJsonObject {
            put("deletion", change.id)
            put("progress", "${change.target}?deletion=${change.id}")
            put("state", "accepted")
        }.toString(),
    )
}
