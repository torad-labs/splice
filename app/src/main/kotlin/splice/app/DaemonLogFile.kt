package splice.app

import splice.core.util.Cancellables
import splice.core.util.HandledFailures
import splice.core.util.LogSink
import splice.core.util.SafeFailureText
import splice.storage.io.FileTightening
import splice.storage.io.JsonlSink
import splice.storage.io.SecureFile
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.StandardOpenOption.APPEND
import java.nio.file.StandardOpenOption.CREATE

/** daemon.log and its one roll-over. Only the file lane's worker thread calls [append], so [writer] and [written]
 *  need no lock. Oct 13: the file is held owner-only (0600) each time it is opened, at start and after a roll, so a
 *  log's safety no longer hangs on its folder alone; the roll keeps that mode. */
internal class DaemonLogFile(private val file: Path, private val rolled: Path, private val maxBytes: Long) {
    private var writer: java.io.Writer? = null

    /** The opening of every line this writer writes: the millisecond stamp, then a tag. */
    private val recordLine = Regex("^\\[\\d{4}-\\d{2}-\\d{2} \\d{2}:\\d{2}:\\d{2}\\.\\d{3}] \\[")

    // A GENERATION OF ITS OWN (pre-merge review, Oct 13). The doctor's shareable tail trusts a generation only when its
    // first line and every line of its tail open the way this writer's lines do (DoctorLogPayloads): a daemon.log an
    // older release wrote can hold a record that spans lines. So a daemon.log that does not open and end that way is
    // rolled before this writer's first line, which keeps the escaped records apart from anything that was not.
    init {
        Cancellables.runCatchingCancellable { if (mixed()) Files.move(file, rolled, REPLACE_EXISTING) }
            .onFailure { System.err.print("[daemon-log] older log not rolled (${SafeFailureText.render(it)})\n") }
    }

    private var written: Long = Cancellables
        .runCatchingCancellable { if (Files.exists(file)) Files.size(file) else 0L }
        .onFailure {
            System.err.print("[daemon-log] size probe failed (${SafeFailureText.render(it)}); starting at 0\n")
        }
        .getOrDefault(0L)

    /** Whether daemon.log holds a line this writer would not write, at its opening or in the tail the doctor reads. */
    private fun mixed(): Boolean {
        if (!Files.isRegularFile(file) || Files.size(file) == 0L) return false
        val head = Files.newInputStream(file).use { String(it.readNBytes(LOG_HEAD_BYTES), Charsets.UTF_8) }
        val tail = JsonlSink.readTail(file, LOG_TRUSTED_TAIL_BYTES)
        return !recordLine.containsMatchIn(head) || tail.any { it.isNotBlank() && !recordLine.containsMatchIn(it) }
    }

    /** A log that cannot be made owner-only is still written, and stderr says who can read it. */
    private fun opened(): java.io.Writer {
        val opened = Files.newBufferedWriter(file, CREATE, APPEND)
        val held = SecureFile.ownerOnlyFile(file)
        if (held is FileTightening.Open) {
            System.err.print("[daemon-log] WARNING: $file stays open to other local users: ${held.why}\n")
        }
        return opened
    }

    /** True when [line] reached daemon.log; a line it refused still goes to stderr, the one lane left for it. */
    fun append(line: String, echo: Boolean): Boolean {
        if (echo) System.err.print(line)
        val outcome = Cancellables.runCatchingCancellable {
            if (written >= maxBytes) {
                writer?.close()
                Files.move(file, rolled, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
                writer = null
                written = 0L
            }
            val w = writer ?: opened().also { writer = it }
            w.write(line)
            w.flush()
            written += line.toByteArray(Charsets.UTF_8).size
        }.onFailure { failure ->
            val stderrSink = LogSink { System.err.print("$it\n") }
            HandledFailures.recordResult(
                Cancellables.runCatchingCancellable { writer?.close() },
                "daemon_log.close_failed_writer",
                stderrSink,
            )
            writer = null
            // SH-14: a failed rotate used to leave `written` >= the cap forever — every later
            // line re-entered the rotate branch, threw BEFORE reaching newBufferedWriter, and
            // daemon.log went silent permanently. Reconcile from disk so the next line
            // self-corrects, and say so on stderr (the one lane still alive here).
            // The rotate failure and the reconciled size are printed together below; this
            // stat's own failure has nowhere further to go than that same line, so it maps to 0.
            written = Cancellables.runCatchingCancellable { if (Files.exists(file)) Files.size(file) else 0L }
                .getOrElse { statFailure ->
                    HandledFailures.record("daemon_log.reconcile_size", statFailure, stderrSink)
                    0L
                }
            System.err.print(
                "[daemon-log] write/rotate failed (${SafeFailureText.render(failure)}); " +
                    "size reconciled to $written\n",
            )
            if (!echo) System.err.print(line)
        }
        return outcome.isSuccess
    }
}

// One rolled generation at 64MB caps daemon.log disk at ~128MB — plenty of tail history, bounded.
internal const val MAX_LOG_BYTES = 64L * 1024 * 1024

// why: a line's stamp and tag fit in 64 bytes, all the opening check reads.
private const val LOG_HEAD_BYTES = 64

// why: the doctor's log tail reads the last MiB of each generation (DoctorReportTail's LOG_TAIL_BYTES), so the writer
// checks the same window it will be judged by.
private const val LOG_TRUSTED_TAIL_BYTES = 1 shl 20
