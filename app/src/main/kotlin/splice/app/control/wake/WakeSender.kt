package splice.app.control.wake

import kotlinx.serialization.json.JsonObject
import splice.core.json.SpliceJson
import splice.core.util.JsonScalars
import splice.sessions.peercontrol.SeatdCommandRunner
import splice.sessions.peercontrol.SeatdExecResult

// why: both calls are answered by the local seatd in milliseconds; a busy disk has been seen to take several seconds.
private const val SEATD_TIMEOUT_MS = 20_000L
private const val JSON_FLAG = "--json"

/** seatd's two definite answers that it cannot write to a session: no seat holds it, or its seat has no inbox. */
private val NO_WAY_IN = setOf("session-not-held", "no-inbox")

/** Whether a session can be written to. */
internal sealed class Seat {
    data class Found(val name: String) : Seat()

    /** seatd answered, and it has no way into this session. */
    data class None(val reason: String) : Seat()

    /** seatd did not answer, which says nothing about the session. */
    data class Unknown(val reason: String) : Seat()
}

/** The way a wake reaches a session. */
internal interface WakeSender {
    suspend fun seat(session: String): Seat

    /** Sends [text] once under [key]; null when it was taken, else why not. */
    suspend fun send(seat: String, key: String, text: String): String?
}

/** Wakes through seatd's turn inbox, which holds a message while a draft or a dialog is open and starts a turn with
 *  it otherwise. `--program` says no person wrote it; the key makes a repeated send the same message. */
internal class SeatdWakeSender(private val runner: SeatdCommandRunner) : WakeSender {
    override suspend fun seat(session: String): Seat {
        val exec = runner.run(listOf(JSON_FLAG, "resolve", "--session", session), SEATD_TIMEOUT_MS)
        val answer = answer(exec) ?: return Seat.Unknown(reason(exec, null))
        val name = JsonScalars.str(answer["result"] as? JsonObject, "seat")
        val refused = JsonScalars.str(answer["result"] as? JsonObject, "refused")
        return when {
            exec.exitCode == 0 && name != null -> Seat.Found(name)
            refused in NO_WAY_IN -> Seat.None(reason(exec, answer))
            else -> Seat.Unknown(reason(exec, answer))
        }
    }

    override suspend fun send(seat: String, key: String, text: String): String? {
        val args = listOf(JSON_FLAG, "inbox", "send", seat, "--id", key, "--from", "splice", "--program", text)
        val exec = runner.run(args, SEATD_TIMEOUT_MS)
        return if (exec.exitCode == 0) null else reason(exec, answer(exec))
    }

    private fun answer(exec: SeatdExecResult): JsonObject? =
        exec.stdout.lines().lastOrNull { it.trim().startsWith("{") }
            ?.let { JsonScalars.objectOrNull(SpliceJson.ignoreUnknown, it) }

    private fun reason(exec: SeatdExecResult, answer: JsonObject?): String =
        JsonScalars.str(answer, "reason") ?: JsonScalars.str(answer, "error")
            ?: exec.stderr.trim().ifEmpty { "seatd exited with code ${exec.exitCode}" }
}
