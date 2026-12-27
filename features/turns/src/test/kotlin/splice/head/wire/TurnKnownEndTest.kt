// The IN-BAND TYPE RULE, pinned as a table.
//
// The rule lives in ClientWire (core/failure) since failure-handling slice 1, which folded SseEmitter's
// PreContentWireType into the one place the client's answer is chosen, and this pins every row of it, because the
// interesting content of the rule is not what it remaps but what it REFUSES to: before any content the failures a
// re-send can heal read as the one type the client re-sends, everything a re-send cannot heal reads as the in-band
// class it stops on, and after content every type is left alone.
//
// Failure-handling slice 4 chose those types by family instead of by permanence (final-design.md section 11): on a
// committed 200 with nothing shown, R reads overloaded_error and every permanent ending reads invalid_request_error,
// which the record shows 2.1.310 prints and does not re-send (inband-signed-notice). Only the client's own forwarded
// login keeps authentication_error. Each cell asks with a leaf of that family; ClientWireRecordTest walks every leaf
// and position against the record.
//
// The E2E half of this row lives next door: RetryAlwaysArmedTest's sweep drives a live
// api_error-in-200 path and asserts the body the CLIENT receives, and HeadServerFailureBranchTest
// asserts the same path's message and perf row are unchanged by the relabel.
package splice.head.wire

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import splice.core.failure.ClientWire
import splice.core.failure.FailureCause
import splice.core.failure.Lift
import splice.core.failure.LiftSource
import splice.core.failure.LoginOwner
import splice.core.failure.Moment
import splice.core.failure.Position
import splice.core.turn.ErrorType
import java.time.Instant

class TurnKnownEndTest {

    /** The type the client reads for [cause] while nothing has reached it yet, the 200 already committed. */
    private fun beforeContent(cause: FailureCause): ErrorType =
        ClientWire.answer(cause, Position(Moment.COMMITTED, streamBegan = true)).type

    /** The type the client reads for [cause] once content has reached it. */
    private fun afterContent(cause: FailureCause): ErrorType =
        ClientWire.answer(cause, Position(Moment.MID_CONTENT, streamBegan = true)).type

    private val apiError = FailureCause.Provider.Unrecognized(clientError = false)

    @Test
    fun `the endings only a person can act on stop the turn in band`() {
        // A retry of identical bytes cannot change any of these, so relabelling would be a lie that spends the
        // client's retry budget on a wall. Slice 4: they read the in-band class the client stops on, and the person
        // reads splice's line, which says what to do. The client's own login keeps authentication_error, the one
        // type that reaches its sign-in.
        assertEquals(ErrorType.INVALID_REQUEST, beforeContent(FailureCause.Provider.Rejected(staleReasoning = false)))
        assertEquals(ErrorType.INVALID_REQUEST, beforeContent(FailureCause.Provider.AuthRejected(LoginOwner.SPLICE)))
        assertEquals(ErrorType.AUTHENTICATION, beforeContent(FailureCause.Provider.AuthRejected(LoginOwner.CLIENT)))
    }

    @Test
    fun `a stated rate limit is retryable in band even when the classifier called it non-transient`() {
        // THE MEASURED TRAP, and the reason this cell exists at all: the shared classifier, until
        // failure-handling slice 3 read each head's replies with its own reader, marked a 429
        // (and V4-73's 403 spend-limit) transient = FALSE, because `transient` gates RE-ANCHORING —
        // whether re-POSTing the identical full context is worth it — which is a different question
        // from whether the client should re-send. A quota window is a condition that CHANGES WITH
        // TIME, which is the one thing a permanent failure cannot be, so rate limit wins the
        // argument and the type still moves. The first draft of V4-81's plumbing tested permanence
        // as "!transient" and would have silently reverted V4-71 on every rate-limited turn;
        // RetryAlwaysArmedTest's sweep is what catches that, and this cell says why. The leaf
        // carries that permanence itself now, so the cell asks with it and checks it is there.
        val statedRateLimit = FailureCause.Provider.Limited(
            Lift.At(Instant.parse("2026-10-27T12:00:00Z"), firm = true, source = LiftSource.RETRY_AFTER),
            window = null,
        )
        assertTrue(statedRateLimit.permanent)
        assertEquals(ErrorType.OVERLOADED, beforeContent(statedRateLimit))
    }

    @Test
    fun `permanence changes nothing once content has reached the client`() {
        // The two gates are independent and BOTH must pass before the type moves: content already
        // delivered excludes the remap on its own, so permanence is not what is protecting the
        // after-content case — worth pinning, because a reader could otherwise take the new
        // parameter as the reason.
        assertEquals(ErrorType.API_ERROR, afterContent(FailureCause.Provider.Unrecognized(clientError = true)))
        assertEquals(ErrorType.API_ERROR, afterContent(apiError))
    }
}
