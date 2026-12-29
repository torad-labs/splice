// What the trace tests that read a store in a second, smaller JVM share: how that JVM is launched, and the turns the
// store holds.
package splice.head.trace

import org.junit.jupiter.api.Assertions.assertTrue
import splice.core.turn.ReasoningDisplay
import splice.core.turn.TurnMeta
import splice.core.turn.TurnReasoning
import splice.core.turn.TurnRoute
import splice.core.turn.TurnScope
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit

// why: far past what a reader needs, so one that never answers fails by name instead of holding the suite.
private const val PROBE_SECONDS = 120L

/** A claudex turn, as the stores these tests build hold them. */
internal fun claudexMeta() = TurnMeta(
    compact = false,
    reasoning = TurnReasoning(
        showReasoning = ReasoningDisplay.TEXT,
        effort = "medium",
        summary = null,
        budgetTokens = null,
    ),
    route = TurnRoute(
        stream = true,
        originalModel = "gpt-6-sol",
        upstreamModel = "gpt-6-sol",
        clientMaxTokens = 8000,
    ),
    scope = TurnScope(sessionId = "0f0eef86-f7d8-4170-a758-8b5ec461e250"),
)

/** Runs the main of [probe] over [traceDir] in a JVM of its own with the heap option [heap], its output kept under
 *  [tmp]: its exit, stdout and stderr. */
internal fun runHeapProbe(probe: Class<*>, heap: String, tmp: Path, traceDir: Path): Triple<Int, List<String>, String> {
    val stdout = tmp.resolve("probe.stdout")
    val stderr = tmp.resolve("probe.stderr")
    val process = ProcessBuilder(
        ProcessHandle.current().info().command().orElse("java"),
        heap,
        "-cp",
        System.getProperty("java.class.path"),
        probe.name,
        traceDir.toString(),
    ).redirectOutput(stdout.toFile()).redirectError(stderr.toFile()).start()
    try {
        assertTrue(process.waitFor(PROBE_SECONDS, TimeUnit.SECONDS), "the probe did not answer in $PROBE_SECONDS s")
    } finally {
        // A reader that never answers is not left running past its verdict.
        process.destroyForcibly()
    }
    return Triple(process.exitValue(), Files.readAllLines(stdout), Files.readString(stderr))
}
