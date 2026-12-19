// NEW: the daemon.log reader behind the dashboard, `splice logs`, and `--follow` (moved out of
// FileSources.kt 2026-09-02, its own responsibility). Bounded tail reads, the head filter, and
// the byte-offset contract the follow loop advances by.
package splice.diagnostics.logs

import splice.core.util.Cancellables
import splice.core.util.HandledFailures
import splice.core.util.SafeFailureText
import splice.storage.io.JsonlSink
import splice.storage.io.TailAt
import java.nio.file.Files
import java.nio.file.Path

public class LogFileSource(
    private val logFile: Path,
    private val headTag: String? = null,
) : HeadLogSource {
    // DR-68 (class law, display flavor): an absent or UNREADABLE log degrades to one explicit
    // in-band line instead of a silently blank dashboard/`splice logs` — the daemon.log itself
    // may be the unreadable file, so the surface IS the returned text.
    override fun tail(lines: Int): String {
        if (lines <= 0) return ""
        return Cancellables.runCatchingCancellable { window(lines).lines.joinToString("\n") }
            .getOrElse { failure -> unreadable(failure) }
    }

    /** [tail]'s lines, cut as the log routes always cut its text: the window's own list on a read, and the in-band
     *  notice split at each line feed with no empty piece. The notice names the log's path, which may hold a line
     *  feed, and sending it as one entry changed both routes' JSON (log-tail-copies review, Oct 25). [tail] keeps
     *  the notice whole, so `splice logs` prints it as before. */
    override fun tailLines(lines: Int): List<String> {
        if (lines <= 0) return emptyList()
        return Cancellables.runCatchingCancellable { window(lines).lines }
            .getOrElse { failure -> unreadable(failure).split("\n").filter { it.isNotEmpty() } }
    }

    /** DR-135: the --follow discontinuity re-baseline — [tail]'s text AND the byte offset the
     *  caller must adopt, from ONE read. followPoll used to print [tail] and then adopt a size
     *  STAT taken BEFORE it, so a torn final line (which [tail] withholds) was skipped unprinted
     *  and a line appended between the stat and the read was printed twice. Offset 0 on failure
     *  re-baselines again next poll rather than advancing over unread bytes. */
    internal fun tailAt(lines: Int): LogRebase =
        Cancellables.runCatchingCancellable {
            val at = window(lines)
            LogRebase(at.lines.joinToString("\n"), at.completeEnd)
        }.getOrElse { failure -> LogRebase(unreadable(failure), 0L) }

    /** DR-68 (class law, display flavor): one explicit in-band line instead of a silently blank
     *  dashboard/`splice logs`. Absence says so too: an empty tail read the
     *  same as a log with no lines for this head, so the console could not tell a fresh install
     *  from a quiet one. */
    private fun unreadable(failure: Throwable): String {
        val genuinelyAbsent = failure is java.nio.file.NoSuchFileException &&
            !Files.exists(logFile, java.nio.file.LinkOption.NOFOLLOW_LINKS)
        return if (genuinelyAbsent) {
            "[logs unavailable: $logFile does not exist yet; the daemon creates it when it starts]"
        } else {
            "[logs unavailable: $logFile unreadable (${SafeFailureText.render(failure)})]"
        }
    }

    /** One definition of the head filter and the line cap, so [tail], [tailLines] and [tailAt] cannot drift: the
     *  newest [keep] of this head's lines in the trailing window, at most LOG_MAX_LINES. The filter and the cap run on
     *  the window's bytes, so a poll decodes only the lines it returns (log-tail-copies, Oct 25). */
    private fun window(keep: Int): TailAt =
        JsonlSink.readTailAt(logFile, LOG_TAIL_BYTES, headTag, keep.coerceAtMost(LOG_MAX_LINES))

    override fun path(): String = logFile.toString()

    /** DR-100: the --follow delta read — complete lines from [fromOffset] to EOF (bounded at
     *  LOG_TAIL_BYTES per call), head-filtered like [tail]. [LogDelta.consumed] is the bytes up
     *  to and including the last newline — a torn final line stays unconsumed so the caller's
     *  baseline never advances past unprinted bytes. Read failures return the quiet zero delta:
     *  the follow loop's own polledSize warning owns the unreadable-episode surface (DR-68). */
    internal fun readFrom(fromOffset: Long): LogDelta =
        Cancellables.runCatchingCancellable { readDelta(fromOffset) }.getOrElse { failure ->
            HandledFailures.record("log_file_source.read_delta", failure)
            LogDelta("", 0L)
        }

    private fun readDelta(fromOffset: Long): LogDelta =
        java.nio.channels.FileChannel.open(logFile, java.nio.file.StandardOpenOption.READ).use { ch ->
            val size = ch.size()
            val end = minOf(size, fromOffset + LOG_TAIL_BYTES)
            val want = (end - fromOffset).toInt()
            if (want <= 0) LogDelta("", 0L) else fromWindow(ch, readBytes(ch, fromOffset, want), fromOffset, end, size)
        }

    /** The window holds a newline: ordinary complete lines. It does not, but ended at EOF: the
     *  ordinary torn tail — wait. It does not and there is MORE FILE past it: the line is longer
     *  than one window and can never complete inside it (DR-138). */
    private fun fromWindow(
        ch: java.nio.channels.FileChannel,
        bytes: ByteArray,
        fromOffset: Long,
        end: Long,
        size: Long,
    ): LogDelta {
        val lastNewline = bytes.indexOfLast { it == NEWLINE_BYTE }
        return when {
            lastNewline >= 0 -> completeLines(bytes, lastNewline)
            end < size -> skipOverlongLine(ch, fromOffset, end, size)
            else -> LogDelta("", 0L)
        }
    }

    /** DR-138 (review 2026-08-31): skip the over-long line WHOLE. The first fix consumed just the
     *  window, which left the next poll starting mid-line and emitting the line's tail as a fake
     *  standalone entry — codex measured `[xxxxxxxxxx, after the giant]`. Consuming through the
     *  line's own newline means no fragment can leak. If the file ends with no newline the line is
     *  still being written: consume nothing and wait, which is exactly what a normal torn tail
     *  does, and the follow resumes whole the moment that newline lands. */
    private fun skipOverlongLine(
        ch: java.nio.channels.FileChannel,
        fromOffset: Long,
        end: Long,
        size: Long,
    ): LogDelta {
        val lineEnd = nextLineEnd(ch, end, size) ?: return LogDelta("", 0L)
        val skipped = lineEnd - fromOffset
        val notice = "[log line exceeds $LOG_TAIL_BYTES bytes; skipped $skipped bytes to keep --follow live]"
        return LogDelta(notice, skipped)
    }

    /** The offset just past the first newline at or after [from], or null if [size] arrives first. */
    private fun nextLineEnd(ch: java.nio.channels.FileChannel, from: Long, size: Long): Long? {
        var pos = from
        while (pos < size) {
            val want = minOf(LOG_TAIL_BYTES.toLong(), size - pos).toInt()
            val idx = readBytes(ch, pos, want).indexOfFirst { it == NEWLINE_BYTE }
            if (idx >= 0) return pos + idx + 1
            pos += want
        }
        return null
    }

    private fun readBytes(ch: java.nio.channels.FileChannel, from: Long, want: Int): ByteArray {
        val buf = java.nio.ByteBuffer.allocate(want)
        ch.position(from)
        var more = true
        while (buf.hasRemaining() && more) {
            more = ch.read(buf) >= 0
        }
        buf.flip()
        return ByteArray(buf.remaining()).also { buf.get(it) }
    }

    /** [lastNewline] is the index of the window's final newline — the caller has already
     *  established there is one. '\n' is unambiguous in UTF-8, so the byte split is safe before
     *  decoding. */
    private fun completeLines(bytes: ByteArray, lastNewline: Int): LogDelta {
        val text = String(bytes, 0, lastNewline, Charsets.UTF_8)
            .lineSequence()
            .filter { headTag == null || headTag in it }
            .joinToString("\n")
        return LogDelta(text, (lastNewline + 1).toLong())
    }
}

/** One --follow delta: the filtered complete lines to print (may be empty when every new line was
 *  another head's) and the raw bytes consumed — the caller advances its baseline by [consumed]. */
internal data class LogDelta(val text: String, val consumed: Long)

/** A --follow re-baseline: the bounded tail to print and the ABSOLUTE offset to adopt (not a
 *  delta — the discontinuity means the old baseline is meaningless). Both from one read. */
internal data class LogRebase(val text: String, val offset: Long)

// LogFileSource's tail bounds. File-scope consts (Kotlin style law, 2026-08-15): a top-level
// `private const val` is the sanctioned home for constants, never a static namespace on the type.
// why: the bytes one tail or follow read takes from the end of daemon.log, its own window rather than the control
// plane's shared ?tail cap: enough for LOG_MAX_LINES lines of ordinary length, so a head-filtered tail still finds its
// lines among every other head's.
internal const val LOG_TAIL_BYTES = 4 * 1024 * 1024

/** The most lines one log read returns; /api/logs clamps its ?tail by this, not by the perf route's cap. */
public const val LOG_MAX_LINES: Int = 10_000
private const val NEWLINE_BYTE = '\n'.code.toByte()
