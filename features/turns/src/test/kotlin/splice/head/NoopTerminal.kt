package splice.head

import splice.core.failure.FailureCause
import splice.core.turn.Usage
import splice.head.wire.TurnTerminal
import splice.upstream.sse.WireSink

/** A terminal that starts, ends and fails in silence, over a recording of its own: for a round whose verdict is under
 *  test, not what its client reads. */
internal class NoopTerminal : TurnTerminal, WireSink by RecordingSink2() {
    override val hasEnded: Boolean = false

    override suspend fun ensureStarted() = Unit
    override suspend fun emitTerminal(hasToolUse: Boolean, incomplete: Boolean, usage: Usage) = Unit
    override suspend fun emitError(cause: FailureCause) = Unit
    override fun abandon() = Unit
}
