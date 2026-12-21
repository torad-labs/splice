package splice.app

import splice.core.util.Cancellables
import splice.core.util.HandledFailures
import splice.core.util.LogSink
import splice.core.util.SafeFailureText
import splice.core.util.TopologyRefusal
import splice.core.util.TopologyTypeFailure
import splice.storage.config.StatePaths
import splice.storage.io.SecureFile
import java.nio.file.Files
import java.nio.file.StandardOpenOption.APPEND
import java.nio.file.StandardOpenOption.CREATE
import java.time.LocalDateTime

internal class BootFailureReport {
    /** JW-01: the last-resort boot net. Writes SYNCHRONOUSLY — the async file lane is a daemon
     *  thread that dies with the JVM, and this fires when the JVM is dying. No catch clause on the
     *  boot path itself (an uncaught-exception handler needs none), so the cancellation and
     *  broad-catch walls stay untouched. Covers runtime uncaught throwables on other threads too —
     *  a net, not a boot-only special case.
     *
     *  DR-170: this rendered `e.stackTraceToString()` — the whole throwable, MESSAGE included — to
     *  stderr and appended it to daemon.log, defeating DR-65 on the one path that parses
     *  splice.toml. [Main.runDaemon] installs this handler BEFORE TopologyLoader runs, and a ktoml
     *  decoding failure is a SerializationException, which [runCatchingDaemonBoundary] does not
     *  catch, so it lands here; ktoml quotes the offending line, and DR-92 established that
     *  splice.toml legally carries credential-like values in extra_headers. Doctor (DR-92) and the
     *  CLI verbs (DR-99) already withhold on the same input. The message now goes through the
     *  sanctioned renderer this file already used ten lines above.
     *
     *  The FRAMES are kept deliberately rather than dropped with the message. Withholding both
     *  would leave an operator whose daemon will not start with a single sentence that names
     *  nothing, which is precisely the /dev/null outcome JW-01 exists to end — and a frame is a
     *  class, a method and a line number produced by the VM, never a byte of the file that failed
     *  to parse. Message and frames are separable here, so the law costs no diagnosis.
     *
     *  V4-366: a [TopologyTypeFailure] is the exception to the frames. It is the operator's own
     *  splice.toml line, already reduced to a key, a line number and an expected type by the loader, so
     *  the frames would only bury it (seven of them under one sentence, and no fix). It prints as that
     *  sentence and what to write instead, on one line; no value can be in it because the class holds
     *  A [TopologyRefusal] is the same exception for a whole file: every finding of splice.toml as a key path, a
     *  line and a reason, listed once and never with a value.
     *  none. Handled here rather than caught at the parse: the boot path keeps no catch clause. */
    internal fun bootFailureHandler(statePaths: StatePaths): Thread.UncaughtExceptionHandler =
        Thread.UncaughtExceptionHandler { thread, e ->
            val stamp = "[${logStamp.format(LocalDateTime.now())}] [daemon] "
            val line = when (e) {
                is TopologyTypeFailure -> "$stamp${SafeFailureText.render(e)}. Fix: ${e.fix()}\n"
                is TopologyRefusal -> "$stamp${SafeFailureText.render(e)}\n"
                else -> "${stamp}UNCAUGHT on ${thread.name}: ${SafeFailureText.render(e)}\n" + bootFrames(e)
            }
            System.err.print(line)
            HandledFailures.recordResult(
                Cancellables.runCatchingCancellable {
                    // The crash line is this handler's one job; a logs dir left open was already said at
                    // boot, by persistentLogger's logsDirProblem.
                    val _ = SecureFile.ownerOnlyDirectory(statePaths.logsDir)
                    Files.writeString(statePaths.logsDir.resolve("daemon.log"), line, CREATE, APPEND)
                    val _ = SecureFile.ownerOnlyFile(statePaths.logsDir.resolve("daemon.log"))
                },
                "daemon.boot_failure_log",
                LogSink { System.err.print("$it\n") },
            )
        }

    /** DR-170: the boot trace WITHOUT its message. A StackTraceElement is a declaring class, a
     *  method, a file and a line — all produced by the VM from the loaded class, none of them
     *  content of the file whose parse failed — so the frames carry the whole diagnostic value of
     *  a stack trace and none of its DR-65 hazard. Bounded because an uncaught boot failure can
     *  carry a deep or recursive trace, and this writes synchronously into a rotating log. */
    private fun bootFrames(failure: Throwable): String = buildString {
        val seen = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<Throwable, Boolean>())
        val pending = ArrayDeque<Pair<String, Throwable>>()
        pending.addLast("failure" to failure)
        while (pending.isNotEmpty() && seen.size < BOOT_TRACE_FAILURES) {
            val (relation, current) = pending.removeFirst()
            if (!seen.add(current)) continue
            append("$relation: ${SafeFailureText.render(current)}\n")
            current.stackTrace.take(BOOT_TRACE_FRAMES).forEach { frame -> append("    at $frame\n") }
            current.cause?.let { pending.addLast("caused by" to it) }
            current.suppressed.take(BOOT_TRACE_FAILURES).forEach { pending.addLast("suppressed" to it) }
        }
    }
}

// DR-170: deep enough to name the failing call chain through the daemon's own boot, short enough
// that a recursive trace cannot flood a synchronous write into the log.
private const val BOOT_TRACE_FRAMES = 20

// Eight links cover nested coroutine/transport wrappers while capping a synchronous crash write at 160 frames.
private const val BOOT_TRACE_FAILURES = 8
