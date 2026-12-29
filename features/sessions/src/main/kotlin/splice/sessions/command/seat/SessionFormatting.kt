// NEW: parses seatd JSON payloads and renders plain-text and JSON output for `splice session`.
package splice.sessions.command.seat

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import splice.accounts.availability.AccountAvailabilityJson
import splice.accounts.availability.AvailabilityReport
import splice.accounts.availability.AvailabilitySummaryText
import splice.core.util.JsonScalars
import splice.core.util.LocalTimeText

internal data class SessionSummary(
    val seat: String,
    val status: String,
    val workDir: String?,
    val model: String?,
    val pid: Long?,
)

internal data class SessionMeta(
    val seat: String,
    val status: String,
    val pid: Long?,
    val exited: Boolean,
    val workDir: String?,
    val model: String?,
)

internal data class SessionReadSnapshot(
    val meta: SessionMeta,
    val hash: String?,
    val unchanged: Boolean,
    val mode: String,
    val screen: String?,
)

internal object SessionFormatting {

    /** The seats a `list` answer names, or null when it is not a whole list of named seats. */
    fun parseList(result: JsonObject?): List<SessionSummary>? {
        val array = result?.get("seats") as? JsonArray ?: return null
        val rows = array.mapNotNull { entry -> (entry as? JsonObject)?.let(::parseSeatRow) }
        return rows.takeIf { it.size == array.size }
    }

    fun parseMeta(name: String, statusResult: JsonObject?): SessionMeta {
        val process = statusResult?.get("process") as? JsonObject
        val declaration = statusResult?.get("declaration") as? JsonObject
        val activity = statusResult?.get("activity") as? JsonObject
        val launch = statusResult?.get("launch") as? JsonObject
        val exited = boolOf(process, "hasExited") ?: false
        val state = if (exited) {
            STATUS_EXITED
        } else {
            JsonScalars.str(activity, "state") ?: STATUS_RUNNING
        }
        val workDir = JsonScalars.str(declaration, KEY_WORK_DIR) ?: JsonScalars.str(launch, KEY_WORK_DIR)
        return SessionMeta(
            seat = JsonScalars.str(statusResult, "seat") ?: name,
            status = state,
            pid = JsonScalars.long(process, "pid"),
            exited = exited,
            workDir = workDir,
            model = JsonScalars.str(declaration, KEY_MODEL),
        )
    }

    fun parseRead(
        name: String,
        statusResult: JsonObject?,
        screenResult: JsonObject?,
        capture: Boolean,
    ): SessionReadSnapshot {
        val meta = parseMeta(name, statusResult)
        val statusScreen = statusResult?.get(KEY_SCREEN) as? JsonObject
        val hash = JsonScalars.str(screenResult, "hash") ?: JsonScalars.str(statusScreen, "hash")
        val unchanged = !capture && (boolOf(screenResult, KEY_UNCHANGED) == true)
        val text = if (capture) {
            JsonScalars.str(screenResult, "text")
        } else {
            JsonScalars.str(screenResult, "frame")
        }
        return SessionReadSnapshot(
            meta = meta,
            hash = hash,
            unchanged = unchanged,
            mode = if (capture) MODE_CAPTURE else MODE_SCREEN,
            screen = text,
        )
    }

    fun formatListJson(
        sessions: List<SessionSummary>,
        availability: AvailabilityReport? = null,
    ): String = buildJsonObject {
        put("ok", true)
        putJsonArray("sessions") {
            sessions.forEach { row ->
                add(
                    buildJsonObject {
                        put("seat", row.seat)
                        put(KEY_STATUS, row.status)
                        row.workDir?.let { put(KEY_WORK_DIR, it) }
                        row.model?.let { put(KEY_MODEL, it) }
                        row.pid?.let { put("pid", it) }
                    },
                )
            }
        }
        availability?.let { put("availability", AccountAvailabilityJson.encode(it)) }
    }.toString()

    fun formatListText(
        sessions: List<SessionSummary>,
        availability: AvailabilityReport? = null,
        times: LocalTimeText = LocalTimeText(),
    ): List<String> {
        val footer = availability?.let { AvailabilitySummaryText(times).footerLine(it) }
        val base = if (sessions.isEmpty()) {
            listOf("no active sessions")
        } else {
            val seatW = maxOf("SEAT".length, sessions.maxOf { it.seat.length })
            val statusW = maxOf("STATUS".length, sessions.maxOf { it.status.length })
            val pidW = maxOf("PID".length, sessions.maxOf { (it.pid?.toString() ?: "-").length })
            val modelW = maxOf("MODEL".length, sessions.maxOf { (it.model ?: "-").length })
            val header = listOf(
                "SEAT".padEnd(seatW),
                "STATUS".padEnd(statusW),
                "PID".padEnd(pidW),
                "MODEL".padEnd(modelW),
                "WORKDIR",
            ).joinToString("  ")
            val rows = sessions.map { row ->
                listOf(
                    row.seat.padEnd(seatW),
                    row.status.padEnd(statusW),
                    (row.pid?.toString() ?: "-").padEnd(pidW),
                    (row.model ?: "-").padEnd(modelW),
                    row.workDir ?: "-",
                ).joinToString("  ")
            }
            listOf(header) + rows
        }
        return if (footer != null) base + listOf("", footer) else base
    }

    fun formatReadJson(snapshot: SessionReadSnapshot): String = buildJsonObject {
        put("ok", true)
        put("seat", snapshot.meta.seat)
        put(KEY_STATUS, snapshot.meta.status)
        snapshot.meta.pid?.let { put("pid", it) }
        put(KEY_EXITED, snapshot.meta.exited)
        snapshot.meta.workDir?.let { put(KEY_WORK_DIR, it) }
        snapshot.meta.model?.let { put(KEY_MODEL, it) }
        snapshot.hash?.let { put("hash", it) }
        put(KEY_UNCHANGED, snapshot.unchanged)
        put("mode", snapshot.mode)
        snapshot.screen?.let { put(KEY_SCREEN, it) }
    }.toString()

    fun formatReadHeader(snapshot: SessionReadSnapshot): String = buildList {
        add("seat=${snapshot.meta.seat}")
        add("status=${snapshot.meta.status}")
        snapshot.meta.pid?.let { add("pid=$it") }
        snapshot.hash?.let { add("hash=$it") }
        snapshot.meta.model?.let { add("model=$it") }
        snapshot.meta.workDir?.let { add("workDir=$it") }
    }.joinToString(" ")

    fun formatStopJson(seat: String, peer: PeerBridgeOutcome): String = buildJsonObject {
        put("ok", true)
        put("seat", seat)
        put("stopped", true)
        put("peerRevoked", peer is PeerBridgeOutcome.Ok)
        if (peer is PeerBridgeOutcome.Skipped) put("peerWarning", peer.reason)
    }.toString()

    fun formatResumeJson(
        seat: String,
        result: JsonObject?,
        peer: PeerLookupOutcome,
    ): String = buildJsonObject {
        put("ok", true)
        put("seat", seat)
        put("resumed", true)
        JsonScalars.long(result, "pid")?.let { put("pid", it) }
        JsonScalars.str(result, "sessionId")?.let { put("sessionId", it) }
        JsonScalars.str(result, KEY_WORK_DIR)?.let { put(KEY_WORK_DIR, it) }
        put("peerAttached", peer is PeerLookupOutcome.Attached)
        if (peer is PeerLookupOutcome.Attached) peer.socket?.let { put("peerSocket", it) }
        if (peer is PeerLookupOutcome.Unavailable) put("peerWarning", peer.reason)
    }.toString()

    private fun parseSeatRow(obj: JsonObject): SessionSummary? {
        val seat = JsonScalars.str(obj, "seat") ?: return null
        val exited = boolOf(obj, KEY_EXITED) == true
        val status = if (exited) {
            STATUS_EXITED
        } else {
            JsonScalars.str(obj, "activity")
                ?: JsonScalars.str(obj, "assessedActivity")
                ?: STATUS_RUNNING
        }
        return SessionSummary(
            seat = seat,
            status = status,
            workDir = JsonScalars.str(obj, KEY_WORK_DIR),
            model = JsonScalars.str(obj, KEY_MODEL),
            pid = JsonScalars.long(obj, "pid"),
        )
    }

    private fun boolOf(obj: JsonObject?, key: String): Boolean? =
        (obj?.get(key) as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull
}

private const val KEY_WORK_DIR = "workDir"
private const val KEY_STATUS = "status"
private const val KEY_MODEL = "model"
private const val KEY_EXITED = "exited"
private const val KEY_UNCHANGED = "unchanged"
private const val KEY_SCREEN = "screen"
private const val STATUS_EXITED = "exited"
private const val STATUS_RUNNING = "running"
private const val MODE_CAPTURE = "capture"
private const val MODE_SCREEN = "screen"
