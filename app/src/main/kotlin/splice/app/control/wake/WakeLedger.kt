package splice.app.control.wake

import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import splice.core.json.SpliceJson
import splice.core.util.JsonScalars
import splice.core.util.JsonWire
import splice.storage.io.JsonlSink
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap

internal const val SESSION_WAKES_FILE = "session-wakes.jsonl"

// why: JsonlSink's one older generation, which holds the newest line of a session quiet since before the roll.
private const val ROLLED_SUFFIX = ".1"

/** What became of one stop. */
internal enum class WakeAction(val wire: String) {
    WOULD_WAKE("would-wake"),
    SENDING("sending"),
    WOKEN("woken"),
    UNREACHABLE("could-not-be-woken"),
    LEFT_ALONE("left-alone"),
}

/** One stop splice acted on: whose, when it stopped, and what was done when. */
internal data class WakeLine(
    val session: String,
    val head: String,
    val stoppedAtMs: Long,
    val midWork: Boolean,
    val atMs: Long,
    val action: WakeAction,
    val note: String,
) {
    /** Sent for this very stop, with no word of what became of it: it may have arrived, or never left. */
    fun unanswered(stoppedAtMs: Long): Boolean =
        action == WakeAction.SENDING && this.stoppedAtMs == stoppedAtMs
}

/** The stops already acted on, kept on disk so a daemon restart never wakes a session twice for one stop. All of it is
 *  read at start: a session's newest line may be older than thousands of other sessions' lines. Only the wake queue's
 *  one coroutine adds lines. */
internal class WakeLedger(private val file: Path) {
    private val newest = ConcurrentHashMap<String, WakeLine>()

    init {
        listOf(file.resolveSibling("${file.fileName}$ROLLED_SUFFIX"), file).filter { Files.isRegularFile(it) }
            .forEach { kept ->
                Files.newInputStream(kept).bufferedReader().useLines { lines ->
                    lines.forEach { read(it)?.let(::hold) }
                }
            }
    }

    fun last(session: String): WakeLine? = newest[session]

    /** On disk before it counts, so a wake is never sent without its line. */
    fun add(line: WakeLine) {
        val row = buildJsonObject {
            put("at", line.atMs)
            put("session", line.session)
            put("head", line.head)
            put("stopped_at", line.stoppedAtMs)
            put("mid_work", line.midWork)
            put("action", line.action.wire)
            put("note", line.note)
        }
        JsonlSink.appendLine(file, JsonWire.string(row))
        hold(line)
    }

    private fun hold(line: WakeLine) {
        newest[line.session] = line
    }

    private fun read(text: String): WakeLine? {
        val row = JsonScalars.objectOrNull(SpliceJson.ignoreUnknown, text)
        val action = JsonScalars.str(row, "action")?.let { wire -> WakeAction.entries.find { it.wire == wire } }
        val session = JsonScalars.str(row, "session")
        if (action == null || session == null) return null
        return WakeLine(
            session = session,
            head = JsonScalars.str(row, "head").orEmpty(),
            stoppedAtMs = JsonScalars.long(row, "stopped_at") ?: 0L,
            midWork = (row?.get("mid_work") as? JsonPrimitive)?.booleanOrNull == true,
            atMs = JsonScalars.long(row, "at") ?: 0L,
            action = action,
            note = JsonScalars.str(row, "note").orEmpty(),
        )
    }
}
