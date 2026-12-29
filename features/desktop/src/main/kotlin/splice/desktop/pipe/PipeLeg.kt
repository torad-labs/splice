// NEW: desktop-antigravity (docs/specs/desktop-antigravity.md, decision 5). One program a Code tab session runs on
// while the pipe holds it: Claude Code, or `seatd-pipe --agy` for an Antigravity model. The pipe writes Desktop's
// lines to its standard input; its standard output and error are Desktop's own, given to it unread. Like a `claude`,
// it keeps `<config>/sessions/<pid>.json` while it runs, which says the session id a switch hands to the next program.
package splice.desktop.pipe

import kotlinx.coroutines.future.await
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import splice.core.util.HandledFailures
import splice.core.util.JsonScalars
import splice.desktop.acp.PeerTransfer
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path

/** The running [process], whose session record is kept under [sessions]. */
public class PipeLeg(
    private val process: Process,
    private val sessions: Path,
    public val transfer: PeerTransfer = PeerTransfer(sessions),
) {
    /** Only this still-live program or its own wrapper child can claim a peer handover. */
    public fun owns(pid: Long?): Boolean = process.isAlive && pid != null &&
        (process.pid() == pid || process.toHandle().descendants().anyMatch { it.pid() == pid })

    public val alive: Boolean get() = process.isAlive

    private val input = process.outputStream.bufferedWriter(StandardCharsets.UTF_8)

    /** Writes Desktop's [line] to the program; false once the program no longer reads. */
    public fun send(line: String): Boolean = try {
        input.write(line)
        input.write(LINE_END)
        input.flush()
        true
    } catch (failure: IOException) {
        HandledFailures.record("desktop.pipe_leg.send", failure)
        false
    }

    /** Closes the program's standard input, which ends a stream-json session once its turn is done. */
    public fun endInput() {
        try {
            input.close()
        } catch (failure: IOException) {
            // Already gone: nothing is left to tell it.
            HandledFailures.record("desktop.pipe_leg.end_input", failure)
        }
    }

    /** Waits for the program to end; its exit code. */
    public suspend fun ended(): Int = process.onExit().await().exitValue()

    /** Ends the program for a switch: its input closed, then stopped when it is still running after [graceMs], then
     *  killed after as long again, with whatever it started that is still there; its exit code. */
    public suspend fun stop(graceMs: Long): Int {
        endInput()
        val finished = withTimeoutOrNull(graceMs) { ended() }
        if (finished != null) return finished
        // What the program started (agy, its MCP servers) is taken before the program, which would leave it orphaned.
        val started = process.toHandle().descendants().toList()
        started.forEach(ProcessHandle::destroy)
        process.destroy()
        val stopped = withTimeoutOrNull(graceMs) { ended().also { started.forEach { it.onExit().await() } } }
        if (stopped != null) return stopped
        started.forEach(ProcessHandle::destroyForcibly)
        process.destroyForcibly()
        return ended()
    }

    /** Kills the program, for a pipe that is itself being stopped. */
    public fun destroy() {
        if (!process.isAlive) return
        process.toHandle().descendants().forEach(ProcessHandle::destroy)
        process.destroy()
    }

    /** The session id the program's record says, read from its own process or one it started (a wrapper's
     *  `claude`); null while there is no record. */
    public fun sessionId(): String? {
        val pids = listOf(process.pid()) + process.toHandle().descendants().map(ProcessHandle::pid).toList()
        return pids.firstNotNullOfOrNull { pid -> recorded(sessions.resolve("$pid.json")) }
    }

    private fun recorded(file: Path): String? {
        if (!Files.isRegularFile(file)) return null
        val text = try {
            Files.readString(file)
        } catch (failure: IOException) {
            HandledFailures.record("desktop.pipe_leg.read_session_record", failure)
            return null
        }
        val record = JsonScalars.objectOrNull(Json, text)
        return JsonScalars.str(record, CLAUDE_SESSION_ID_KEY)?.takeIf(String::isNotBlank)
    }
}

private const val LINE_END = "\n"

/** The field of Claude Code's session record that names the session. */
private const val CLAUDE_SESSION_ID_KEY = "sessionId"
