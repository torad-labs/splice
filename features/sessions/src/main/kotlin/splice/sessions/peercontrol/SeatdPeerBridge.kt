// Bridge to the local `seatd` CLI (--json mode) for seat discovery, readable peer display names, liveness checks,
// and session inspection/control (`read_peer_session`, `stop_peer_session`, `resume_peer_session`).
// Agent-to-agent messaging NEVER routes through `seatd send-message` / `seatd inbox send` — those stay reserved for
// human / app / voice input, while peer messages travel strictly over Splice's UDS socket system.
package splice.sessions.peercontrol

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import splice.core.json.SpliceJson
import splice.core.perf.OutcomeTag
import splice.core.util.JsonScalars
import splice.sessions.peerhost.SEATD_JSON_FLAG

// why: list/status/screen/stop/resume are local socket calls that finish in milliseconds; cap hung daemons.
private const val SEATD_QUICK_TIMEOUT_MS = 5_000L

private const val SEATD_RESULT_KEY = "result"

private const val UNREADABLE_ANSWER = "seatd's answer could not be read"

public data class SeatdSeat(
    public val seat: String,
    public val pid: Long? = null,
    public val exited: Boolean = false,
    public val workDir: String? = null,
    public val activity: String? = null,
    public val transport: Transport = Transport(),
    public val session: Session = Session(),
) {
    public data class Transport(public val io: String? = null)

    public data class Session(public val hostSession: String? = null, public val launchedAs: String? = null)

    public val io: String? get() = transport.io
    public val hostSession: String? get() = session.hostSession
    public val launchedAs: String? get() = session.launchedAs
    public val isPipe: Boolean get() = io == "pipe"
    public val alive: Boolean get() = !exited
}

internal data class SeatdActionResult(
    public val ok: Boolean,
    public val seat: String,
    public val body: JsonObject?,
    public val error: String?,
)

public class SeatdPeerBridge(
    private val runner: SeatdCommandRunner = ProcessSeatdCommandRunner(),
    /** The daemon's one subscription to seatd's events (SeatdSeatEvents), which answers while it holds the seats. */
    private val events: SeatdHeldSeats = SeatdHeldSeats { null },
) {
    /** Live and recently exited seats, as seatd's events keep them, else from `seatd list`; null when seatd is
     *  unreachable. */
    public suspend fun listSeats(): List<SeatdSeat>? = events.held()?.seats() ?: listed()

    /** The names of the seats that run, as seatd's events keep them, else from `seatd list`; null when seatd is
     *  unreachable. Never lists while the subscription holds them. */
    public suspend fun liveSeatNames(): Set<String>? =
        events.held()?.liveSeatNames() ?: listed()?.filter { it.alive }?.mapTo(HashSet()) { it.seat }

    /** Live and recently exited seats from `seatd list --by none --json`, or null when seatd is unreachable or its answer
     *  is not a whole list of named seats: a seat missing from this list has gone, and its peer is revoked. */
    public suspend fun listed(): List<SeatdSeat>? {
        val exec = runner.run(listOf("list", "--by", "none", SEATD_JSON_FLAG), SEATD_QUICK_TIMEOUT_MS)
        val seats = Wire.okResult(exec)?.get("seats") as? JsonArray ?: return null
        return seats.mapNotNull { Wire.parseSeat(it as? JsonObject) }.takeIf { it.size == seats.size }
    }

    /** Matches a live seat by explicit hint, seat name, session id, launchedAs, or pid / `cc-<pid>`. */
    public suspend fun resolveSeat(
        query: String,
        pid: Long? = null,
        sessionId: String? = null,
        seatHint: String? = null,
    ): SeatdSeat? = listSeats()?.let { matchSeat(it, query, pid, sessionId, seatHint) }

    public fun matchSeat(
        seats: List<SeatdSeat>,
        query: String,
        pid: Long? = null,
        sessionId: String? = null,
        seatHint: String? = null,
    ): SeatdSeat? {
        val live = seats.filter { it.alive }
        return Wire.matchByName(live, query, sessionId, seatHint) ?: Wire.matchByPid(live, query, pid)
    }

    /** Status-only reads omit launch arguments, assistant text and all screen operations. */
    internal suspend fun readSession(
        seatName: String,
        since: String? = null,
        capture: Boolean = false,
        lines: Int? = null,
        statusOnly: Boolean = false,
    ): SeatdActionResult {
        val statusExec = runner.run(listOf("status", seatName, SEATD_JSON_FLAG), SEATD_QUICK_TIMEOUT_MS)
        val statusResult = Wire.okResult(statusExec)
            ?: return SeatdActionResult(false, seatName, null, Wire.failureReason(statusExec))
        if (statusOnly) {
            val body = buildJsonObject {
                put("seat", seatName)
                put("status", JsonObject(statusResult.filterKeys { it == "activity" || it == "process" }))
            }
            return SeatdActionResult(true, seatName, body, null)
        }
        val screenExec = runner.run(Wire.screenArgs(seatName, since, capture, lines), SEATD_QUICK_TIMEOUT_MS)
        return SeatdActionResult(true, seatName, Wire.sessionBody(seatName, statusResult, screenExec, capture), null)
    }

    internal suspend fun stopSeat(seatName: String): SeatdActionResult {
        val exec = runner.run(listOf("stop", seatName, SEATD_JSON_FLAG), SEATD_QUICK_TIMEOUT_MS)
        val result = Wire.okResult(exec)
        return if (result != null) {
            SeatdActionResult(true, seatName, result, null)
        } else {
            SeatdActionResult(false, seatName, null, Wire.failureReason(exec))
        }
    }

    internal suspend fun resumeSeat(seatName: String, session: String? = null): SeatdActionResult {
        val extra = session?.let { listOf("--session", it) }.orEmpty()
        val exec = runner.run(listOf("resume", seatName) + extra + SEATD_JSON_FLAG, SEATD_QUICK_TIMEOUT_MS)
        val result = Wire.okResult(exec)
        return if (result != null) {
            SeatdActionResult(true, seatName, result, null)
        } else {
            SeatdActionResult(false, seatName, null, Wire.failureReason(exec))
        }
    }

    private object Wire {
        private val json = SpliceJson.ignoreUnknown

        /** The result of a command seatd says it did: exit 0 and `"ok": true`, which its CLI gives together. A success
         *  that names no result has an empty one. */
        fun okResult(exec: SeatdExecResult): JsonObject? {
            val env = parseEnvelope(exec)?.takeIf { exec.exitCode == 0 } ?: return null
            if (env[OutcomeTag.OK.wire] != JsonPrimitive(true)) return null
            return (env[SEATD_RESULT_KEY] ?: JsonObject(emptyMap())) as? JsonObject
        }

        fun matchByName(live: List<SeatdSeat>, query: String, sessionId: String?, seatHint: String?): SeatdSeat? =
            live.firstOrNull { seatHint != null && it.seat == seatHint }
                ?: live.firstOrNull { it.seat == query }
                ?: live.firstOrNull { it.hostSession == query }
                ?: live.firstOrNull { sessionId != null && it.hostSession == sessionId }
                ?: live.firstOrNull { it.launchedAs == query }

        fun matchByPid(live: List<SeatdSeat>, query: String, pid: Long?): SeatdSeat? {
            val fromQuery = query.removePrefix("cc-").takeIf { query.startsWith("cc-") }?.toLongOrNull()
                ?: query.toLongOrNull()
            return live.firstOrNull { pid != null && it.pid == pid }
                ?: live.firstOrNull { fromQuery != null && it.pid == fromQuery }
        }

        fun screenArgs(seatName: String, since: String?, capture: Boolean, lines: Int?): List<String> =
            if (capture) {
                val extra = lines?.let { listOf("--lines", it.toString()) }.orEmpty()
                listOf("capture", seatName) + extra + SEATD_JSON_FLAG
            } else {
                val extra = since?.let { listOf("--since", it) }.orEmpty()
                listOf("read-screen", seatName) + extra + SEATD_JSON_FLAG
            }

        fun sessionBody(
            seatName: String,
            statusResult: JsonObject,
            screenExec: SeatdExecResult,
            capture: Boolean,
        ): JsonObject {
            val field = if (capture) "capture" else "screen"
            val screenResult = okResult(screenExec)
            return buildJsonObject {
                put("seat", seatName)
                put("status", statusResult)
                if (screenResult != null) put(field, screenResult) else put("${field}Error", failureReason(screenExec))
            }
        }

        fun parseSeat(obj: JsonObject?): SeatdSeat? {
            val name = PeerReplies.string(obj, "seat") ?: return null
            val exited = (obj?.get("exited") as? JsonPrimitive)?.booleanOrNull ?: false
            return SeatdSeat(
                seat = name,
                pid = JsonScalars.long(obj, "pid"),
                exited = exited,
                workDir = JsonScalars.str(obj, "workDir"),
                activity = JsonScalars.str(obj, "assessedActivity") ?: JsonScalars.str(obj, "activity"),
                transport = SeatdSeat.Transport(io = JsonScalars.str(obj, "io")),
                session = SeatdSeat.Session(
                    hostSession = JsonScalars.str(obj, "hostSession"),
                    launchedAs = JsonScalars.str(obj, "launchedAs"),
                ),
            )
        }

        fun failureReason(exec: SeatdExecResult): String {
            val env = parseEnvelope(exec)
            return JsonScalars.str(env, "reason")
                ?: JsonScalars.str(env, "error")
                ?: exec.stderr.trim().takeIf(String::isNotEmpty)
                ?: if (exec.exitCode == 0) UNREADABLE_ANSWER else "seatd exited with code ${exec.exitCode}"
        }

        private fun parseEnvelope(exec: SeatdExecResult): JsonObject? {
            val line = exec.stdout.lines().lastOrNull { it.trim().startsWith("{") } ?: return null
            return JsonScalars.objectOrNull(json, line)
        }
    }
}
