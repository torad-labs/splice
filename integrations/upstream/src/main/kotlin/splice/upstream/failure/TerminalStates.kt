// NEW: the ONE terminal-outcome precedence for every stream translator:
//   provider-reported failure > finished success > late watchdog fire > unfinished (client-gone / truncated).
// A FINISHED turn beats a late watchdog fire: the poller watches the whole coroutine, which can
// sit on the socket-EOF read AFTER the terminal frame already arrived — preferring the watchdog
// there discards a delivered turn and retries a successful generation, the exact quota waste the
// watchdog exists to prevent. All three dialects carried this chain in a different control
// structure, synced only by "parity" comments (and Passthrough drifted, discarding successful
// kimi turns); the ordering now lives here and translators supply only their states
// (review 2026-07-22).
package splice.upstream.failure

import splice.core.failure.FailureCause
import splice.core.failure.FailureEvidence
import splice.core.failure.Moment
import splice.core.failure.Position
import splice.core.failure.Tear
import splice.core.turn.TurnOutcome
import splice.core.util.Cancellables
import splice.upstream.ClientGone
import splice.upstream.retry.MS_PER_S
import splice.upstream.retry.WatchdogFired
import java.io.IOException
import java.util.concurrent.CancellationException

/**
 * The outcome a dialect returns for a turn that reached its terminal frame — the success branch.
 *
 * Separate from [UnfinishedOutcome] despite the identical `() -> TurnOutcome` shape, and the split
 * is the L3 honesty rule in the type system: this branch is the ONLY one entitled to build a clean
 * success, and the one below is the branch that must not. They were adjacent parameters of the same
 * call with the same type, so transposing them was a two-token edit that compiled — and it would
 * have reported a truncated stream as a completed turn.
 */
public fun interface FinishedOutcome {
    public operator fun invoke(): TurnOutcome
}

/**
 * The outcome a dialect returns when the WATCHDOG ended the turn, given the reason it fired.
 *
 * The parameter is what separates it from its two siblings: the outcome must carry the specific
 * budget that blew (no-first-byte, dead-air, hard cap), because that string is the operator's only
 * account of why a turn stopped.
 */
public fun interface WatchdogOutcome {
    public operator fun invoke(fired: WatchdogFired): TurnOutcome
}

/**
 * The outcome a dialect returns for a turn that ended WITHOUT a terminal frame — client gone, or
 * the upstream stream simply stopped.
 *
 * The last branch of the precedence and the honest-failure one. See [FinishedOutcome] for why these
 * two are not one type.
 */
public fun interface UnfinishedOutcome {
    public operator fun invoke(): TurnOutcome
}

/** The dialect-reported turn states the precedence ranks (grouped: one cohesive argument). */
public data class TerminalStates(
    val providerFailure: TurnOutcome?,
    val finished: Boolean,
    val watchdogFired: WatchdogFired?,
) {
    /** The ONE ordering, unchanged: provider failure > finished > late watchdog > unfinished.
     *  A member of the state bundle it ranks (it was the first parameter) — the receiver is the
     *  only thing that moved. */
    public fun terminalPrecedence(
        onFinished: FinishedOutcome,
        onWatchdog: WatchdogOutcome,
        onUnfinished: UnfinishedOutcome,
    ): TurnOutcome = when {
        providerFailure != null -> providerFailure
        finished -> onFinished()
        watchdogFired != null -> onWatchdog(watchdogFired)
        else -> onUnfinished()
    }
}

/** Read failures are not terminal verdicts. Close the wire before [TerminalStates] ranks the round. */
public object StreamFailures {
    /**
     * Leave pre-content runtime faults to the transport. After output, keep the fault with the round's salvage.
     * Responses can also keep a parsed terminal across cancellation, and settles held output in [cleanup]
     * before deciding whether there is anything to salvage. Cleanup faults are not read faults.
     */
    public inline fun read(
        canSettleCancellation: () -> Boolean,
        canSalvage: () -> Boolean,
        onIo: (IOException) -> Unit,
        cleanup: () -> Unit = {},
        collect: () -> Unit,
    ): RuntimeException? {
        val failure = try {
            Cancellables.runCatchingBestEffort(collect).exceptionOrNull()
        } catch (cancelled: CancellationException) {
            if (!canSettleCancellation()) throw cancelled
            null
        } finally {
            cleanup()
        }
        return when {
            failure == null -> null
            failure is IOException -> {
                onIo(failure)
                null
            }
            failure is RuntimeException && canSalvage() -> failure
            else -> throw failure
        }
    }

    /** Chat and Messages carry the same partial on idle and on EOF. The whole-turn cap forbids continuation. */
    public inline fun stalled(
        fired: WatchdogFired,
        provider: String,
        partialRound: () -> TurnOutcome.PartialRound,
    ): TurnOutcome.Failure {
        val message = when (fired) {
            is WatchdogFired.TotalCap -> fired.retryMessage
            is WatchdogFired.Idle ->
                "$provider: splice idle watchdog fired after ${fired.idleMs / MS_PER_S}s " +
                    "past the ${fired.limitMs / MS_PER_S}s ${fired.tier} tier; retry"
        }
        return TurnOutcome.Failure(
            cause = fired.cause,
            at = Position(Moment.MID_CONTENT, streamBegan = true),
            evidence = FailureEvidence(message),
            partial = if (fired is WatchdogFired.Idle) partialRound() else null,
        )
    }

    /** The protocol-specific terminal that did not arrive. */
    public data class MissingTerminal(val provider: String, val event: String)

    /** Chat buffers arguments until close, so an unparsable buffer can identify a tear even after the flush. */
    public inline fun unfinished(
        clientGone: ClientGone,
        missing: MissingTerminal,
        unexpected: RuntimeException?,
        tornArguments: () -> Boolean = { false },
        partialRound: () -> TurnOutcome.PartialRound,
    ): TurnOutcome {
        if (clientGone()) return TurnOutcome.ClientAbandoned()
        val partial = partialRound()
        return TurnOutcome.Failure(
            cause = if (unexpected != null) {
                FailureCause.Splice.Internal()
            } else {
                FailureCause.Path.Torn(Tear.NO_TERMINAL, toolOpen = partial.toolTearOpen || tornArguments())
            },
            at = Position(Moment.MID_CONTENT, streamBegan = true),
            evidence = FailureEvidence(
                unexpected?.let { unexpectedMessage(missing.provider, it) }
                    ?: "${missing.provider}: stream ended without a ${missing.event} (truncated); retry",
            ),
            partial = partial,
        )
    }

    /** An unrecognised fault is not a diagnosis of upstream truncation. */
    public fun unexpectedMessage(provider: String, error: RuntimeException): String =
        "$provider: upstream stream failed ($error); retry"
}
