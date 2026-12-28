package splice.sessions.peercontrol

import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import splice.core.util.HandledFailures
import splice.core.util.JsonScalars
import splice.sessions.peer.store.PeerConfig
import splice.sessions.peer.store.PeerPrincipal
import splice.sessions.peer.store.PeerSnapshot
import java.io.IOException

// why: keep an entire task summary small enough to read alongside other updates in one tool result.
private const val REVISION = "revision"
private const val SUMMARY_BYTES = 1024
private val TASK_NAME = Regex("[A-Za-z0-9][A-Za-z0-9._:/-]{0,127}")
private const val SEND_ALTERNATIVE = "For immediate delivery use send_peer_message or splice peer send."

/** A separate, pull-only path. Ordinary sends never enter this lock or depend on progress storage. */
internal class PeerProgressRoutes(private val parts: PeerParts) {
    private val lock = Mutex()

    suspend fun post(principal: PeerPrincipal, body: JsonObject?): PeerAnswer {
        val to = PeerReplies.string(body, "to")?.trim().orEmpty()
        val update = parseUpdate(body)
        // Seat discovery can suspend. Never hold the journal lock across it or pin a stale caller generation.
        val seats = parts.seatd?.listSeats().orEmpty()
        val records = parts.registry.read()
        return access(principal) { current, caller, log ->
            val snap = parts.directory.routing(current)
            val aliases = snap.peers.values.associateWith { parts.directory.aliases(snap, it, seats, records) }
            val target = snap.peers[to] ?: aliases.keys.singleOrNull {
                it.sessionId == to || to in aliases.getValue(it)
            }
            val permitted = target != null &&
                parts.store.mayReach(caller, target.name, target.sessionId, aliases.getValue(target))
            when {
                target == null -> PeerReplies.unavailable(
                    HttpStatusCode.NotFound,
                    "Choose a local peerId marked quietUpdates in list_peers. $SEND_ALTERNATIVE",
                )
                !permitted -> PeerReplies.refuse(
                    HttpStatusCode.Forbidden,
                    "the target is outside this peer's sendTo",
                )
                update == null -> PeerReplies.refuse(
                    HttpStatusCode.BadRequest,
                    "Use a task ID, a nonnegative revision and a summary up to $SUMMARY_BYTES bytes. $SEND_ALTERNATIVE",
                )
                else -> save(log, caller, target, update)
            }
        }
    }

    private fun parseUpdate(body: JsonObject?): Update? {
        val task = PeerReplies.string(body, "task")
        val revision = JsonScalars.long(body, REVISION)
        val text = PeerReplies.string(body, "text")
        if (task == null || !task.matches(TASK_NAME)) return null
        if (revision == null || revision < 0) return null
        if (text.isNullOrBlank() || text.toByteArray().size > SUMMARY_BYTES) return null
        return Update(task, revision, text)
    }

    suspend fun read(principal: PeerPrincipal, task: String?): PeerAnswer = access(principal) { _, caller, log ->
        val groups = records(log, caller).filter { task == null || JsonScalars.str(it, "task") == task }
            .groupBy { it["fromSession"] to it["task"] }
        val entries = groups.values.map { group ->
            val newest = group.maxBy { JsonScalars.long(it, REVISION) ?: -1L }
            buildJsonObject {
                newest.filterKeys { it != "toSession" }.forEach { (key, value) -> put(key, value) }
                put("updates", group.distinctBy { it[REVISION] }.size)
            }
        }.sortedByDescending { JsonScalars.long(it, "at") }
        PeerReplies.ok(HttpStatusCode.OK, buildJsonObject { put("updates", JsonArray(entries)) })
    }

    private data class Update(val task: String, val revision: Long, val text: String)

    private fun save(log: PeerProgress, from: PeerConfig, to: PeerConfig, update: Update): PeerAnswer {
        val last = records(log, to).filter {
            JsonScalars.str(it, "fromSession") == from.sessionId && JsonScalars.str(it, "task") == update.task
        }.maxByOrNull { JsonScalars.long(it, REVISION) ?: -1L }
        val revision = JsonScalars.long(last, REVISION) ?: -1L
        val status = when {
            revision > update.revision -> "superseded"
            revision == update.revision && JsonScalars.str(last, "text") == update.text -> "duplicate"
            revision == update.revision -> return PeerReplies.refuse(
                HttpStatusCode.Conflict,
                "Use a higher revision for changed progress. $SEND_ALTERNATIVE",
            )
            else -> {
                log.record(to.name, entry(from, to, update))
                "recorded"
            }
        }
        return PeerReplies.ok(
            HttpStatusCode.OK,
            buildJsonObject {
                put("status", status)
                put("to", to.name)
                put("task", update.task)
                put(REVISION, maxOf(revision, update.revision))
                put("woke", false)
            },
        )
    }

    private fun entry(from: PeerConfig, to: PeerConfig, update: Update): JsonObject = buildJsonObject {
        put("from", from.name)
        put("fromSession", from.sessionId)
        put("toSession", to.sessionId)
        put("at", System.currentTimeMillis())
        put("task", update.task)
        put(REVISION, update.revision)
        put("text", update.text)
    }

    private fun records(log: PeerProgress, owner: PeerConfig): List<JsonObject> =
        log.records(owner.name).filter { JsonScalars.str(it, "toSession") == owner.sessionId }

    private fun interface ProgressOperation {
        fun apply(snap: PeerSnapshot, caller: PeerConfig, log: PeerProgress): PeerAnswer
    }

    private suspend fun access(
        principal: PeerPrincipal,
        operation: ProgressOperation,
    ): PeerAnswer = lock.withLock {
        val snap = parts.store.snapshot
        val caller = snap.resolve(principal)
        val log = parts.mail?.progress
        when {
            caller == null -> PeerReplies.refuse(HttpStatusCode.Unauthorized, "unauthorized")
            log == null -> PeerReplies.unavailable(
                HttpStatusCode.ServiceUnavailable,
                "$PEER_MAIL_UNWIRED. $SEND_ALTERNATIVE",
            )
            else -> try {
                operation.apply(snap, caller, log)
            } catch (failure: IOException) {
                HandledFailures.record("peer_progress.storage", failure)
                PeerReplies.unavailable(HttpStatusCode.ServiceUnavailable, "Progress storage failed. $SEND_ALTERNATIVE")
            }
        }
    }
}
