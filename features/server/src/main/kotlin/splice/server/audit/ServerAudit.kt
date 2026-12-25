// NEW: server mode (docs/specs/server-mode.md, F16). Append-only audit log of every administrative action on the
// server (who created, revoked or changed what, and when), kept at `<state>/server/audit.jsonl` via JsonlSink and
// readable through `/server/api/audit`, `/api/server/audit`, and `splice server audit`. Which service ran a turn for
// whom is one row a turn, so it is kept beside it, in `delegated-turns.jsonl`, where it buries no admin action. Neither
// file is ever rolled.
package splice.server.audit

import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import splice.core.util.HandledFailures
import splice.server.caller.TurnPrincipal
import splice.server.routes.ServerAnswer
import splice.storage.io.JsonlSink
import java.nio.file.Files
import java.nio.file.Path
import java.time.Clock
import java.time.Instant

public class ServerAudit(
    private val file: Path,
    private val io: CoroutineDispatcher,
    private val clock: Clock = Clock.systemUTC(),
) {
    private val delegations = file.resolveSibling(DELEGATED_TURNS_FILE)

    /** Records an action from the local control API; [actor] is its existing operator label. */
    public suspend fun record(
        actor: String,
        action: String,
        target: String,
        details: JsonObject = JsonObject(emptyMap()),
    ) {
        record(AuditActor.Control(actor), action, target, details)
    }

    /** An authenticated route supplies its source explicitly; an actor ID alone never proves a source. */
    internal suspend fun record(
        actor: AuditActor,
        action: String,
        target: String,
        details: JsonObject = JsonObject(emptyMap()),
    ): Unit = append(file, actor, action, target, details)

    private suspend fun append(to: Path, actor: AuditActor, action: String, target: String, details: JsonObject) {
        val row = buildJsonObject {
            put("ts", Instant.ofEpochMilli(clock.millis()).toString())
            put("actor", actor.id)
            put("actor_kind", actor.kind)
            put("action", action)
            put("target", target)
            if (details.isNotEmpty()) put("details", details)
        }
        withContext(io) {
            to.parent?.let(Files::createDirectories)
            JsonlSink.appendLine(to, row.toString(), Long.MAX_VALUE)
        }
    }

    /** A verified delegated principal, recorded before any model work and kept out of usage exports. */
    internal suspend fun delegated(principal: TurnPrincipal.Delegated, turnId: String, command: String) {
        append(
            delegations,
            AuditActor.Service(principal.actor.person),
            "turn.delegate",
            principal.person,
            buildJsonObject {
                put("turn_id", turnId)
                put("key_generation", principal.actor.generation)
                put("command", command)
            },
        )
    }

    /** The newest [tail] administrative actions (clamped to 1..MAX_AUDIT_TAIL), oldest-first within the slice. */
    public suspend fun list(tail: Int = DEFAULT_AUDIT_TAIL): ServerAnswer {
        val count = tail.coerceIn(1, MAX_AUDIT_TAIL)
        val lines = withContext(io) {
            if (!Files.exists(file)) {
                emptyList()
            } else {
                JsonlSink.readTailAt(file, maxBytes = AUDIT_TAIL_WINDOW_BYTES, limit = count).lines
            }
        }
        val entries = buildJsonArray {
            lines.forEach { raw ->
                runCatchingParse(raw)?.let(::add)
            }
        }
        return ServerAnswer.Done(HttpStatusCode.OK, buildJsonObject { put("entries", entries) })
    }

    private fun runCatchingParse(raw: String): JsonObject? = try {
        Json.parseToJsonElement(raw).jsonObject
    } catch (failure: IllegalArgumentException) {
        HandledFailures.record("server_audit.parse_entry", failure)
        null
    }
}

/** Which service ran each delegated turn for whom, beside the audit log. */
internal const val DELEGATED_TURNS_FILE: String = "delegated-turns.jsonl"

internal const val CONTROL_ACTOR: String = "control"

// why: default tail returned by /api/server/audit and /server/api/audit when the caller names no ?tail.
public const val DEFAULT_AUDIT_TAIL: Int = 100

// why: upper bound on one audit tail read so a single HTTP response stays bounded.
private const val MAX_AUDIT_TAIL = 2_000

// why: trailing byte window read from audit.jsonl when listing up to MAX_AUDIT_TAIL entries (~2 KiB per entry max).
private const val AUDIT_TAIL_WINDOW_BYTES = 4 * 1024 * 1024
