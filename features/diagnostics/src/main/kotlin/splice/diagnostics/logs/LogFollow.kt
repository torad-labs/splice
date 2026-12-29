// NEW: where `splice logs --follow` stands in daemon.log. It prints every complete line once, across a roll
// (daemon.log -> daemon.log.1) and across a time it may not read the file.
package splice.diagnostics.logs

import splice.core.terminal.TerminalOutput
import splice.core.util.Cancellables
import splice.core.util.HandledFailures
import splice.core.util.SafeFailureText
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.NoSuchFileException
import java.nio.file.Path

/** Follows [logFile] through [source], which keeps a provider's filter on every read, and prints to [output]. */
internal class LogFollow(
    private val logFile: Path,
    private val source: LogFileSource,
    private val output: TerminalOutput,
) {
    /** The end of the last line printed, in the file it was read from; null while nothing was read. */
    private var at: Position? = null

    /** What keeps the log from being read, said once until it passes (DR-68). */
    private var failing: Failing? = null

    private data class Position(val offset: Long, val file: String?)

    private enum class Failing { LOOK, READ }

    private sealed class Look {
        data class Seen(val file: String?, val size: Long) : Look()

        /** Before the first turn, or between the two steps of a roll. */
        data object Absent : Look()

        class Denied(val why: String) : Look()
    }

    /** Prints the last [tail] lines. The text and the place it ends come from one read, so a line still being written
     *  is neither cut nor skipped (DR-135). */
    fun start(tail: Int) {
        val look = look()
        val read = source.tailAt(tail)
        show(read.text)
        when {
            read.failed == null -> at = Position(read.offset, (look as? Look.Seen)?.file)
            look != Look.Absent -> failing = Failing.READ
        }
    }

    /** Prints what came since the last look. */
    fun poll() {
        when (val look = look()) {
            Look.Absent -> failing = null
            is Look.Denied -> warn(Failing.LOOK, look.why)
            is Look.Seen -> {
                if (failing == Failing.LOOK) failing = null
                advance(look)
            }
        }
    }

    /** A different file, or one shorter than what was read, is a roll: what was read says nothing of it. */
    private fun advance(seen: Look.Seen) {
        val from = at?.takeIf { it.file == seen.file && it.offset <= seen.size }
        if (from == null) {
            val tail = source.tailAt(FOLLOW_TAIL)
            took(tail.text, tail.failed, Position(tail.offset, seen.file))
        } else if (from.offset < seen.size) {
            // Exactly the new complete lines (DR-100): a tail here would repeat lines, or drop those of a long burst.
            val delta = source.readFrom(from.offset)
            took(delta.text, delta.failed, from.copy(offset = from.offset + delta.consumed))
        }
    }

    private fun took(text: String, failed: String?, next: Position) {
        if (failed != null) return warn(Failing.READ, failed)
        show(text)
        at = next
        failing = null
    }

    private fun show(text: String) {
        if (text.isNotEmpty()) output.line(text)
    }

    private fun warn(what: Failing, why: String) {
        if (failing == null) output.line("splice: $logFile unreadable ($why), still polling")
        failing = what
    }

    private fun look(): Look =
        Cancellables.runCatchingCancellable<Look> {
            // Both from one look, so the size is that file's.
            val file = Files.readAttributes(logFile, "$FILE_KEY,$FILE_SIZE")
            Look.Seen(file[FILE_KEY]?.toString(), file.getValue(FILE_SIZE).toString().toLong())
        }.getOrElse { failure ->
            if (failure is NoSuchFileException && !Files.exists(logFile, NOFOLLOW_LINKS)) {
                Look.Absent
            } else {
                HandledFailures.record("log_follow.look", failure)
                Look.Denied(SafeFailureText.render(failure))
            }
        }
}

// why: how much of a new log is shown when the follow lands on it: enough to see what it opened with.
private const val FOLLOW_TAIL = 20
private const val FILE_KEY = "fileKey"
private const val FILE_SIZE = "size"
