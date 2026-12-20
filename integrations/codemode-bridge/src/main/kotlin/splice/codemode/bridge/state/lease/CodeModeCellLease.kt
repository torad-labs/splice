// NEW: parked-cell lease policy owns session-liveness evidence and its monotonic clock.
package splice.codemode.bridge.state.lease

import splice.codemode.bridge.CodeModeBridgeConfig
import splice.core.util.ElapsedClock
import java.util.concurrent.TimeUnit

/** Positive process-liveness evidence for a session. Null means unknown, including headless clients;
 *  absence from the interactive registry is never evidence that a session died. */
public fun interface CodeModeSessionAlive {
    public operator fun invoke(sessionId: String): Boolean?

    /** Evidence tied to the processes present at handoff, never to a later use of the same session id. */
    public fun owner(sessionId: String): CodeModeOwnerExit? = null
}

public fun interface CodeModeOwnerExit {
    public fun confirmed(): Boolean
}

/** Whether a live session sits at its prompt with no turn in flight, as Claude Code's own status says. Its client
 *  cannot be running the tool calls a parked cell waits on, so the cell's quiet is no longer evidence of work. */
public fun interface CodeModeSessionIdle {
    public operator fun invoke(sessionId: String): Boolean
}

/** How a parked cell is kept alive: session-liveness evidence and the monotonic clock its lease runs on. */
public data class CodeModeCellLease(
    /** Ranks parked cells for a full pool: ended, witnessed-exited, unknown, a live session's subagent, then live. */
    val sessionAlive: CodeModeSessionAlive = CodeModeSessionAlive { null },
    /** Only non-native parked cells use the unknown lease for a live client idle at its prompt. */
    val sessionIdle: CodeModeSessionIdle = CodeModeSessionIdle { false },
    /** Monotonic lease time; persisted timestamps continue to use [CodeModeBridgeConfig.clock]. */
    val clock: ElapsedClock = ElapsedClock { TimeUnit.NANOSECONDS.toMillis(System.nanoTime()) },
)
