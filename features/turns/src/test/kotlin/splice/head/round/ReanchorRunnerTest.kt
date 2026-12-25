// Walls for the round runners (design of 2026-07-24 + code-review fix round): a spliced turn is
// ONE coherent Anthropic message — single message_start, monotonic block indices, exactly ONE
// terminal; budget exhaustion ends in the honest error AFTER the appended blocks; gone clients
// never continue (DR-7 REVERSED the watchdog half of that pair — an idle fire reaps a ROUND now,
// and a stalled round is the case most worth continuing); the finish outcome carries the WHOLE
// turn's facts (cross-round
// merge — a round-2 empty completion must not read as an empty model); fold-eligible turns retry
// failed rounds via trigger-B with never-forwarded prose stripped from the salvage.
package splice.head.round

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import splice.core.failure.FailureCause
import splice.core.failure.FailureEvidence
import splice.core.failure.Moment
import splice.core.failure.Position
import splice.core.failure.Stall
import splice.core.perf.TurnPerf
import splice.core.turn.RoundHandoffs
import splice.core.turn.RoundText
import splice.core.turn.ToolSearchCall
import splice.core.turn.ToolSearchCallId
import splice.core.turn.TurnOutcome
import splice.core.turn.Usage
import splice.head.testVoice
import splice.head.wire.SseEmitterFactory
import splice.head.wire.StreamWiring
import splice.upstream.FoldPolicy
import splice.upstream.ReanchorPolicy
import splice.upstream.RoundInterceptor
import splice.upstream.RoundResult
import splice.upstream.ToolSearchPolicy
import splice.upstream.TurnWaits
import splice.upstream.sse.WireSink
import splice.upstream.transport.StreamTornBeforeClient
import java.io.IOException

private fun continuationBody() = buildJsonObject { }

// A search-carrying Success — usage/text default to a no-op round so tests opt into only what
// they need (the ReanchorRunnerTest / FoldRunnerReanchorTest precedent's retryableFailure()).
private fun searchSuccess(
    outputTokens: Long = 0,
    bodyText: String = "",
    thinkingText: String = "",
    emittedText: Boolean = false,
    hasToolUse: Boolean = false,
) = TurnOutcome.Success(
    hasToolUse = hasToolUse,
    incomplete = false,
    usage = Usage(outputTokens = outputTokens),
    text = RoundText(thinkingText = thinkingText, bodyText = bodyText, emittedText = emittedText),
    handoffs = RoundHandoffs(
        toolSearches = listOf(ToolSearchCall(ToolSearchCallId("ts_1"), "q", null, buildJsonObject { })),
    ),
)

private class Harness {
    val frames = mutableListOf<String>()
    val emitter = SseEmitterFactory().create(
        write = { frames.add(it) },
        model = "m",
        usagePayload = { buildJsonObject { } },
        streaming = StreamWiring(messageId = "msg_test"),
        voice = testVoice,
    )
    var finished: TurnOutcome? = null
    val absorbed = mutableListOf<TurnOutcome.Failure>()
    val searchRounds = mutableListOf<Int>()

    fun signals(watchdog: Boolean = false, gone: Boolean = false) = RunnerSignals(
        watchdogFired = { watchdog },
        clientGone = { gone },
        onRoundFailure = { absorbed.add(it) },
        onSearchRound = { searchRounds.add(it) },
    )

    suspend fun finish(outcome: TurnOutcome) {
        finished = outcome
        when (outcome) {
            is TurnOutcome.Success -> emitter.emitTerminal(outcome.hasToolUse, outcome.incomplete, outcome.usage)
            is TurnOutcome.Failure -> emitter.emitError(outcome.cause)
            is TurnOutcome.ClientAbandoned -> emitter.abandon()
        }
    }

    fun count(event: String) = frames.count { it.startsWith("event: $event\n") }
}

private fun retryableFailure(
    outputTokens: Long = 0,
    bodyText: String = "partial",
    thinkingText: String = "",
    // V4-76: the tool shape of the cut. hasToolUse with toolTearOpen FALSE means the tool block's
    // content_block_stop already reached the client (PartialRound's own contract); toolTearOpen
    // means the client holds half a tool call nothing can complete.
    hasToolUse: Boolean = false,
    toolTearOpen: Boolean = false,
) = TurnOutcome.Failure(
    cause = FailureCause.Path.Stalled(Stall.IDLE),
    at = Position(Moment.MID_CONTENT, streamBegan = true),
    evidence = FailureEvidence("mid-stream death"),
    partial = TurnOutcome.PartialRound(
        text = RoundText(thinkingText = thinkingText, bodyText = bodyText, emittedText = bodyText.isNotEmpty()),
        hasToolUse = hasToolUse,
        toolTearOpen = toolTearOpen,
        usage = Usage(outputTokens = outputTokens),
    ),
)

class ReanchorRunnerTest {

    @Test
    fun `continuation splices one coherent message with a single clean terminal`() = runTest {
        val h = Harness()
        val rounds = ArrayDeque<suspend () -> TurnOutcome>()
        rounds.add {
            val i = h.emitter.openText()
            h.emitter.textDelta(i, "part one")
            h.emitter.closeBlock(i)
            retryableFailure(outputTokens = 7)
        }
        rounds.add {
            val i = h.emitter.openText()
            h.emitter.textDelta(i, " part two")
            h.emitter.closeBlock(i)
            TurnOutcome.Success(hasToolUse = false, incomplete = false, usage = Usage(outputTokens = 5))
        }
        ReanchorRunner(
            steps = testRoundSteps(),
            key = "t",
            log = { },
            postRound = { RoundResult.Outcome(rounds.removeFirst().invoke()) },
            finish = { h.finish(it) },
            signals = h.signals(),
        ).run(continuationBody(), ReanchorPolicy { continuationBody() })

        assertEquals(1, h.count("message_start"), "exactly one message_start across rounds")
        assertEquals(1, h.count("message_stop"), "exactly one clean terminal")
        assertEquals(0, h.count("error"), "no error frame on a recovered turn")
        assertTrue(h.frames.any { it.contains("\"index\":1") }, "continuation appends a NEW block index")
        val success = h.finished as TurnOutcome.Success
        assertEquals(12, success.usage.outputTokens, "salvaged 7 + final 5")
        assertEquals(1, h.absorbed.size, "the absorbed round failure reached the health hook")
    }

    @Test
    fun `the merged outcome carries the whole turn - a round-2 empty completion is not an empty model`() = runTest {
        val h = Harness()
        val rounds = ArrayDeque<suspend () -> TurnOutcome>()
        rounds.add {
            retryableFailure(outputTokens = 9, bodyText = "the full answer", thinkingText = "the reasoning")
        }
        rounds.add {
            // lost-terminal recovery: the model correctly adds nothing on the continuation
            TurnOutcome.Success(hasToolUse = false, incomplete = false, usage = Usage(outputTokens = 1))
        }
        ReanchorRunner(
            steps = testRoundSteps(),
            key = "t",
            log = { },
            postRound = { RoundResult.Outcome(rounds.removeFirst().invoke()) },
            finish = { h.finish(it) },
            signals = h.signals(),
        ).run(continuationBody(), ReanchorPolicy { continuationBody() })

        val success = h.finished as TurnOutcome.Success
        assertTrue(success.text.emittedText, "round-1's forwarded text must count for the honesty gate")
        assertEquals("the reasoning", success.text.thinkingText, "round-1 reasoning must reach the mirror")
        assertEquals("the full answer", success.text.bodyText)
        assertEquals(10, success.usage.outputTokens)
    }

    @Test
    fun `budget exhaustion surfaces the honest error after the appended blocks`() = runTest {
        val h = Harness()
        var posts = 0
        var asks = 0
        ReanchorRunner(
            steps = testRoundSteps(),
            key = "t",
            log = { },
            postRound = {
                posts++
                val i = h.emitter.openText()
                h.emitter.textDelta(i, "chunk $posts")
                h.emitter.closeBlock(i)
                RoundResult.Outcome(retryableFailure())
            },
            finish = { h.finish(it) },
            signals = h.signals(),
        ).run(
            continuationBody(),
            ReanchorPolicy { round ->
                asks++
                if (round.attempt < 2) continuationBody() else null
            },
        )

        assertEquals(3, posts, "two continuations spent, third failure surfaces")
        assertEquals(3, asks)
        assertEquals(1, h.count("error"), "the honest error terminal")
        assertEquals(0, h.count("message_stop"), "never a fabricated clean stop")
        assertTrue(h.finished is TurnOutcome.Failure)
    }

    // DR-7 REVERSES this arm. It used to assert the controller is never consulted after a watchdog
    // fire — true of a watchdog that cancelled the whole turn, false of one that reaps a single
    // round. A stalled round is the case most worth continuing: the client is still listening and
    // the round left real reasoning behind. The bound is the engine's stream-recovery budget on the turn's
    // ledger; this fixture's rule stops at two so the test reads three asks.
    @Test
    fun `an idle watchdog fire continues - the round is reaped, not the turn`() = runTest {
        val h = Harness()
        var asks = 0
        ReanchorRunner(
            steps = testRoundSteps(),
            key = "t",
            log = { },
            postRound = { RoundResult.Outcome(retryableFailure()) },
            finish = { h.finish(it) },
            signals = h.signals(watchdog = true),
        ).run(
            continuationBody(),
            ReanchorPolicy { round ->
                asks++
                if (round.attempt < 2) continuationBody() else null
            },
        )
        assertEquals(3, asks, "the controller is consulted despite the watchdog fire")
        assertEquals(1, h.count("error"), "the turn still ends on ONE honest terminal")
        assertEquals(0, h.count("message_stop"), "never a fabricated clean stop")
    }

    @Test
    fun `a gone client never continues - no zombie re-POSTs`() = runTest {
        val h = Harness()
        var asks = 0
        ReanchorRunner(
            steps = testRoundSteps(),
            key = "t",
            log = { },
            postRound = { RoundResult.Outcome(retryableFailure()) },
            finish = { h.finish(it) },
            signals = h.signals(gone = true),
        ).run(
            continuationBody(),
            ReanchorPolicy {
                asks++
                continuationBody()
            },
        )
        assertEquals(0, asks, "the controller is never consulted for a gone client")
        assertEquals(1, h.count("error"), "the turn still finishes with the honest error")
    }

    // ── V4-76: a cut AFTER a completed tool call must end CLEAN, not as a finalize-only error ──
    //
    // The measured operator symptom: once any content block has reached the client, Claude Code
    // 2.1.257 never retries — it finalizes the partial and prints "Connection lost mid-response".
    // No continuation is possible for this shape (a prefill cannot resume past a tool call whose
    // result the model has not seen), so the ending has to be ours: the tool block COMPLETED, the
    // client can simply run it, and the model continues next turn from the tool result.
    @Test
    fun `a cut after a COMPLETED tool call ends clean at tool_use`() = runTest {
        val h = Harness()
        val rounds = ArrayDeque<suspend () -> TurnOutcome>()
        rounds.add {
            val i = h.emitter.openTool("toolu_1", "Bash")
            h.emitter.inputJsonDelta(i, "{\"command\":\"ls\"}")
            h.emitter.closeBlock(i) // the block CLOSED: content_block_stop already reached the client
            retryableFailure(outputTokens = 9, hasToolUse = true)
        }
        ReanchorRunner(
            steps = testRoundSteps(),
            key = "t",
            log = { },
            postRound = { RoundResult.Outcome(rounds.removeFirst().invoke()) },
            finish = { h.finish(it) },
            signals = h.signals(),
        ).run(continuationBody(), ReanchorPolicy { null }) // NO continuation is available

        val success = h.finished as TurnOutcome.Success
        assertTrue(success.hasToolUse, "the salvaged turn carries the completed tool call")
        assertTrue(!success.incomplete, "and it is NOT an incomplete turn")
        assertEquals(9, success.usage.outputTokens, "the torn round's usage is still billed")
        assertEquals(0, h.count("error"), "the client must never see an error frame for this shape")
        assertEquals(1, h.count("message_stop"), "and it gets a real terminal")
        assertTrue(
            h.frames.any { it.startsWith("event: message_delta") && it.contains("tool_use") },
            "the terminal names stop_reason tool_use, got: " +
                h.frames.filter { it.startsWith("event: message_delta") },
        )
    }

    @Test
    fun `an OPEN tool tear keeps today's honest error`() = runTest {
        val h = Harness()
        val rounds = ArrayDeque<suspend () -> TurnOutcome>()
        rounds.add {
            val i = h.emitter.openTool("toolu_2", "Bash")
            h.emitter.inputJsonDelta(i, "{\"command\":\"l") // HALF the args JSON: never closed
            retryableFailure(outputTokens = 4, hasToolUse = true, toolTearOpen = true)
        }
        ReanchorRunner(
            steps = testRoundSteps(),
            key = "t",
            log = { },
            postRound = { RoundResult.Outcome(rounds.removeFirst().invoke()) },
            finish = { h.finish(it) },
            signals = h.signals(),
        ).run(continuationBody(), ReanchorPolicy { null })

        assertTrue(
            h.finished is TurnOutcome.Failure,
            "a client holding HALF a tool call cannot be told the turn ended clean",
        )
        assertEquals(1, h.count("error"), "the open tear still surfaces as the honest error")
    }

    @Test
    fun `an ineligible failure surfaces immediately - error, not clean stop`() = runTest {
        val h = Harness()
        ReanchorRunner(
            steps = testRoundSteps(),
            key = "t",
            log = { },
            postRound = { RoundResult.Outcome(retryableFailure()) },
            finish = { h.finish(it) },
            signals = h.signals(),
        ).run(continuationBody(), ReanchorPolicy { null })
        assertEquals(1, h.count("error"))
        assertEquals(0, h.count("message_stop"))
    }
}

class FoldRunnerReanchorTest {

    @Test
    fun `fold trigger-B retries a failed round with never-forwarded prose stripped from the salvage`() = runTest {
        val h = Harness()
        val seenPartialBodies = mutableListOf<String?>()
        val waits = mutableListOf<Long>()
        val rounds = ArrayDeque<suspend () -> TurnOutcome>()
        rounds.add { retryableFailure(outputTokens = 3, bodyText = "buffered never-sent prose") }
        rounds.add {
            TurnOutcome.Success(
                hasToolUse = false,
                incomplete = false,
                usage = Usage(outputTokens = 5),
                text = RoundText(bodyText = "clean full answer", emittedText = true),
            )
        }
        FoldRunner(
            emitter = h.emitter,
            postRound = { _, _ -> RoundResult.Outcome(rounds.removeFirst().invoke()) },
            foldRounds = FoldRounds(
                key = "t",
                log = { },
                reanchor = ReanchorPolicy { round ->
                    seenPartialBodies.add(round.failure.partial?.text?.bodyText)
                    continuationBody()
                },
                signals = h.signals(),
                finish = { h.finish(it) },
                steps = testRoundSteps(TurnWaits { afterMs, _, _ -> waits += afterMs }),
            ),
        ).run(continuationBody()) { null }

        assertEquals(listOf(""), seenPartialBodies, "buffered prose must be stripped before the policy sees it")
        assertEquals(emptyList<Long>(), waits, "sent at once: the engine's step for a stalled round names no wait")
        val success = h.finished as TurnOutcome.Success
        assertEquals("clean full answer", success.text.bodyText, "the merge-side strip must hold too")
        assertEquals(8, success.usage.outputTokens, "failed round's salvaged usage accrues")
        assertEquals(1, h.count("message_stop"))
        assertEquals(1, h.absorbed.size)
    }

    @Test
    fun `a discarded round cannot vouch for text the client never saw`() = runTest {
        // The blocker class (review-pr 2026-07-24): the failed round streamed prose into the
        // BUFFER (emittedText=true) which was discarded; the retry completes with no text. The
        // merged outcome must report emittedText=false so the empty-model honesty gate sees the
        // turn's real emptiness instead of a clean empty end-of-turn.
        val h = Harness()
        val rounds = ArrayDeque<suspend () -> TurnOutcome>()
        rounds.add { retryableFailure(bodyText = "buffered prose") }
        rounds.add {
            TurnOutcome.Success(
                hasToolUse = false,
                incomplete = false,
                usage = Usage(),
                text = RoundText(emittedText = false),
            )
        }
        FoldRunner(
            emitter = h.emitter,
            postRound = { _, _ -> RoundResult.Outcome(rounds.removeFirst().invoke()) },
            foldRounds = FoldRounds(
                steps = testRoundSteps(),
                key = "t",
                log = { },
                reanchor = ReanchorPolicy { continuationBody() },
                signals = h.signals(),
                finish = { h.finish(it) },
            ),
        ).run(continuationBody()) { null }
        val success = h.finished as TurnOutcome.Success
        assertEquals(false, success.text.emittedText, "a discarded buffer must not vouch for emitted text")
        assertEquals("", success.text.bodyText)
    }

    @Test
    fun `salvaged usage rides the failure when the turn ultimately fails`() = runTest {
        val h = Harness()
        var posts = 0
        val waits = mutableListOf<Long>()
        ReanchorRunner(
            key = "t",
            log = { },
            postRound = {
                posts++
                RoundResult.Outcome(retryableFailure(outputTokens = 4))
            },
            finish = { h.finish(it) },
            signals = h.signals(),
            steps = testRoundSteps(TurnWaits { afterMs, _, _ -> waits += afterMs }),
        ).run(
            continuationBody(),
            ReanchorPolicy { round -> if (round.attempt < 2) continuationBody() else null },
        )
        assertEquals(3, posts)
        assertEquals(emptyList<Long>(), waits, "each re-anchor is sent at once: a stalled round's step names no wait")
        val failure = h.finished as TurnOutcome.Failure
        assertEquals(
            12,
            failure.salvagedUsage.outputTokens,
            "two absorbed rounds' tokens carried AND the terminal round's own burn (DR-124)",
        )
    }

    // DR-125: absorbed failures must reach health when the client abandons — pre-fix the hook
    // fired only on ultimate Success, so a degraded provider grinding retries while clients hung
    // up kept head health clean. Fired in the runner, not finishTurn: finishTurn attributes
    // nothing for ClientAbandoned, so this cannot double-count (a Failure final stays
    // finishTurn's, exactly once — HeadServerIntegrationTest).
    @Test
    fun `absorbed failures reach health when the client abandons`() = runTest {
        val h = Harness()
        val rounds = ArrayDeque<suspend () -> TurnOutcome>()
        rounds.add { retryableFailure(outputTokens = 8) }
        rounds.add { TurnOutcome.ClientAbandoned() }
        ReanchorRunner(
            steps = testRoundSteps(),
            key = "t",
            log = { },
            postRound = { RoundResult.Outcome(rounds.removeFirst().invoke()) },
            finish = { h.finish(it) },
            signals = h.signals(),
        ).run(continuationBody(), ReanchorPolicy { continuationBody() })
        assertEquals(1, h.absorbed.size, "the absorbed round failure must reach the health hook")
        val abandoned = h.finished as TurnOutcome.ClientAbandoned
        assertEquals(8, abandoned.salvagedUsage.outputTokens, "absorbed burn must ride the abandonment")
    }

    @Test
    fun `fold trigger-B respects the gone-client gate`() = runTest {
        val h = Harness()
        var asks = 0
        FoldRunner(
            emitter = h.emitter,
            postRound = { _, _ -> RoundResult.Outcome(retryableFailure()) },
            foldRounds = FoldRounds(
                steps = testRoundSteps(),
                key = "t",
                log = { },
                reanchor = ReanchorPolicy {
                    asks++
                    continuationBody()
                },
                signals = h.signals(gone = true),
                finish = { h.finish(it) },
            ),
        ).run(continuationBody()) { null }
        assertEquals(0, asks)
        assertNull(h.finished as? TurnOutcome.Success)
    }

    // DR-89 (runtime sweep): trigger-A — the truncated-reasoning fold on a SUCCESS — was the only
    // round-continuation trigger with no clientGone/watchdogFired gate; its two siblings (the
    // search branch and trigger-B above) both refuse in exactly this state. A client that hung up
    // must not buy more upstream fold rounds: quota burn plus a pinned InflightGate slot for a
    // reader that already left.
    @Test
    fun `a gone client buys no fold continuation`() = runTest {
        val h = Harness()
        var asked = 0
        val fold = FoldPolicy {
            asked++
            continuationBody()
        }
        val rounds = ArrayDeque<suspend (WireSink) -> TurnOutcome>()
        rounds.add { _ ->
            TurnOutcome.Success(hasToolUse = false, incomplete = false, usage = Usage(reasoningTokens = 516))
        }
        rounds.add { _ -> TurnOutcome.Success(hasToolUse = false, incomplete = false, usage = Usage(outputTokens = 1)) }
        FoldRunner(
            emitter = h.emitter,
            postRound = { _, sink -> RoundResult.Outcome(rounds.removeFirst().invoke(sink)) },
            foldRounds = FoldRounds(
                steps = testRoundSteps(completed = cutAtItsBound()),
                key = "t",
                log = { },
                signals = h.signals(gone = true),
                finish = { h.finish(it) },
            ),
        ).run(continuationBody(), fold)
        assertEquals(0, asked, "a gone client must not be asked for more fold rounds")
    }
}

// Search-continuation walls on ReanchorRunner (the search-only path — no ReanchorPolicy at
// all, or a ReanchorPolicy that stays silent because nothing failed).
class ReanchorRunnerSearchTest {

    @Test
    fun `a search round continues once, appends, and the turn emits exactly one terminal`() = runTest {
        val h = Harness()
        val rounds = ArrayDeque<suspend () -> TurnOutcome>()
        rounds.add { searchSuccess() }
        rounds.add {
            TurnOutcome.Success(
                hasToolUse = false,
                incomplete = false,
                usage = Usage(outputTokens = 5),
                text = RoundText(bodyText = "answer", emittedText = true),
            )
        }
        var searchAsks = 0
        val search = ToolSearchPolicy { round ->
            // The runner consults the controller on EVERY Success round (searchContinuation only
            // type/liveness-guards); the "nothing to answer" decision lives inside the real
            // controller (ResponsesToolSearchPolicy.kt). Count only genuine answers, matching this
            // test's intent ("a search round continues ONCE") — review 2026-07-24 round 1.
            if (round.outcome.handoffs.toolSearches.isEmpty()) {
                null
            } else {
                searchAsks++
                continuationBody()
            }
        }
        ReanchorRunner(
            steps = testRoundSteps(),
            key = "t",
            log = { },
            postRound = { RoundResult.Outcome(rounds.removeFirst().invoke()) },
            finish = { h.finish(it) },
            signals = h.signals(),
            toolSearch = search,
        ).run(continuationBody(), reanchor = null)

        assertEquals(1, searchAsks)
        assertEquals(1, h.count("message_stop"), "exactly one clean terminal")
        assertEquals(0, h.count("error"))
        val success = h.finished as TurnOutcome.Success
        assertEquals("answer", success.text.bodyText)
    }

    @Test
    fun `search salvage carries the round's real emitted text truthfully`() = runTest {
        val h = Harness()
        val rounds = ArrayDeque<suspend () -> TurnOutcome>()
        rounds.add {
            searchSuccess(
                bodyText = "partial answer",
                thinkingText = "reasoning so far",
                emittedText = true,
                outputTokens = 3,
            )
        }
        rounds.add { TurnOutcome.Success(hasToolUse = false, incomplete = false, usage = Usage(outputTokens = 2)) }
        val search = ToolSearchPolicy { round ->
            if (round.outcome.handoffs.toolSearches.isEmpty()) null else continuationBody()
        }
        ReanchorRunner(
            steps = testRoundSteps(),
            key = "t",
            log = { },
            postRound = { RoundResult.Outcome(rounds.removeFirst().invoke()) },
            finish = { h.finish(it) },
            signals = h.signals(),
            toolSearch = search,
        ).run(continuationBody(), reanchor = null)

        val success = h.finished as TurnOutcome.Success
        assertTrue(success.text.emittedText, "round-1's real emitted text must count for the honesty gate")
        assertEquals("reasoning so far", success.text.thinkingText)
        assertEquals("partial answer", success.text.bodyText)
        assertEquals(5, success.usage.outputTokens)
    }

    @Test
    fun `hasToolUse in the outcome reaches the controller, which then blocks the continuation`() = runTest {
        val h = Harness()
        var sawHasToolUse = false
        val search = ToolSearchPolicy { round ->
            sawHasToolUse = round.outcome.hasToolUse
            if (round.outcome.hasToolUse) null else continuationBody()
        }
        ReanchorRunner(
            steps = testRoundSteps(),
            key = "t",
            log = { },
            postRound = { RoundResult.Outcome(searchSuccess(hasToolUse = true)) },
            finish = { h.finish(it) },
            signals = h.signals(),
            toolSearch = search,
        ).run(continuationBody(), reanchor = null)
        assertTrue(sawHasToolUse, "the runner must pass the round's real hasToolUse to the controller")
        assertEquals(1, h.count("message_stop"))
    }

    // The veto itself survived DR-7; its REASON did not. This name used to end "its cancellation
    // owns the turn", which described a watchdog that killed the whole turn — an Idle fire now
    // reaps one round and the turn continues. What still holds is narrower: a search asks the model
    // for MORE work on a turn whose budget already blew, so the gate stays. Its sibling arm below
    // (an idle fire continues a FAILURE re-anchor) is the half that changed.
    @Test
    fun `a watchdog fire never continues a search - more work on a spent budget`() = runTest {
        val h = Harness()
        var asks = 0
        val search = ToolSearchPolicy {
            asks++
            continuationBody()
        }
        ReanchorRunner(
            steps = testRoundSteps(),
            key = "t",
            log = { },
            postRound = { RoundResult.Outcome(searchSuccess()) },
            finish = { h.finish(it) },
            signals = h.signals(watchdog = true),
            toolSearch = search,
        ).run(continuationBody(), reanchor = null)
        assertEquals(0, asks, "the controller is never consulted after a watchdog fire")
        assertEquals(1, h.count("message_stop"))
    }

    @Test
    fun `a gone client never continues a search`() = runTest {
        val h = Harness()
        var asks = 0
        val search = ToolSearchPolicy {
            asks++
            continuationBody()
        }
        ReanchorRunner(
            steps = testRoundSteps(),
            key = "t",
            log = { },
            postRound = { RoundResult.Outcome(searchSuccess()) },
            finish = { h.finish(it) },
            signals = h.signals(gone = true),
            toolSearch = search,
        ).run(continuationBody(), reanchor = null)
        assertEquals(0, asks)
        assertEquals(1, h.count("message_stop"))
    }

    @Test
    fun `the search counter is independent of the re-anchor attempt counter`() = runTest {
        val h = Harness()
        val rounds = ArrayDeque<suspend () -> TurnOutcome>()
        rounds.add { retryableFailure(outputTokens = 1) }
        rounds.add { searchSuccess(outputTokens = 1) }
        rounds.add { TurnOutcome.Success(hasToolUse = false, incomplete = false, usage = Usage(outputTokens = 1)) }
        val search = ToolSearchPolicy { round ->
            if (round.outcome.handoffs.toolSearches.isEmpty()) null else continuationBody()
        }
        var reanchorAsks = 0
        ReanchorRunner(
            steps = testRoundSteps(),
            key = "t",
            log = { },
            postRound = { RoundResult.Outcome(rounds.removeFirst().invoke()) },
            finish = { h.finish(it) },
            signals = h.signals(),
            toolSearch = search,
        ).run(
            continuationBody(),
            ReanchorPolicy { round ->
                reanchorAsks++
                if (round.attempt < 1) continuationBody() else null
            },
        )
        assertEquals(1, reanchorAsks, "the re-anchor budget was consulted for its own retryable round only")
        assertEquals(listOf(1), h.searchRounds, "one search round, an independent counter from re-anchor's attempt")
        assertEquals(1, h.count("message_stop"))
    }

    @Test
    fun `reanchor null and a non-null search still runs the loop`() = runTest {
        val h = Harness()
        val rounds = ArrayDeque<suspend () -> TurnOutcome>()
        rounds.add { searchSuccess() }
        rounds.add { TurnOutcome.Success(hasToolUse = false, incomplete = false, usage = Usage(outputTokens = 1)) }
        val search = ToolSearchPolicy { round ->
            if (round.outcome.handoffs.toolSearches.isEmpty()) null else continuationBody()
        }
        ReanchorRunner(
            steps = testRoundSteps(),
            key = "t",
            log = { },
            postRound = { RoundResult.Outcome(rounds.removeFirst().invoke()) },
            finish = { h.finish(it) },
            signals = h.signals(),
            toolSearch = search,
        ).run(continuationBody(), reanchor = null)
        assertEquals(1, h.count("message_stop"))
    }
}

// Search-continuation walls on FoldRunner: buffered rounds strip bodyText/emittedText but keep
// live thinking (the same rule fold's own re-anchor trigger-B applies), and fold-continuation
// (a truncated round) takes precedence over a search on the same round.
class FoldRunnerAbandonTest {

    // DR-125: same wall for the fold loop — trigger-B absorbs the failure; the next round's
    // client hang-up must not erase it from head health.
    @Test
    fun `fold-absorbed failures reach health when the client abandons`() = runTest {
        val h = Harness()
        val rounds = ArrayDeque<suspend () -> TurnOutcome>()
        rounds.add { retryableFailure(outputTokens = 8, bodyText = "") }
        rounds.add { TurnOutcome.ClientAbandoned() }
        FoldRunner(
            emitter = h.emitter,
            postRound = { _, _ -> RoundResult.Outcome(rounds.removeFirst().invoke()) },
            foldRounds = FoldRounds(
                steps = testRoundSteps(),
                key = "t",
                log = { },
                reanchor = ReanchorPolicy { continuationBody() },
                signals = h.signals(),
                finish = { h.finish(it) },
            ),
        ).run(continuationBody()) { null }
        assertEquals(1, h.absorbed.size, "the fold-absorbed failure must reach the health hook")
        val abandoned = h.finished as TurnOutcome.ClientAbandoned
        assertEquals(8, abandoned.salvagedUsage.outputTokens, "fold-absorbed burn must ride the abandonment")
    }
}

class FoldRunnerSearchTest {

    @Test
    fun `a fold-round search continuation discards the buffer and strips only the text signals`() = runTest {
        val h = Harness()
        val rounds = ArrayDeque<suspend (WireSink) -> TurnOutcome>()
        rounds.add { sink ->
            val i = sink.openText()
            sink.textDelta(i, "buffered never-sent prose")
            sink.closeBlock(i)
            searchSuccess(
                bodyText = "buffered never-sent prose",
                thinkingText = "live reasoning",
                emittedText = true,
                outputTokens = 2,
            )
        }
        rounds.add { _ ->
            TurnOutcome.Success(
                hasToolUse = false,
                incomplete = false,
                usage = Usage(outputTokens = 1),
                text = RoundText(bodyText = "final", emittedText = true),
            )
        }
        val search = ToolSearchPolicy { round ->
            if (round.outcome.handoffs.toolSearches.isEmpty()) null else continuationBody()
        }
        FoldRunner(
            emitter = h.emitter,
            postRound = { _, sink -> RoundResult.Outcome(rounds.removeFirst().invoke(sink)) },
            foldRounds = FoldRounds(
                steps = testRoundSteps(),
                key = "t",
                log = { },
                signals = h.signals(),
                toolSearch = search,
                finish = { h.finish(it) },
            ),
        ).run(continuationBody()) { null }

        val success = h.finished as TurnOutcome.Success
        assertEquals("final", success.text.bodyText, "the buffered never-sent prose must not leak into the merge")
        assertEquals("live reasoning", success.text.thinkingText, "live-streamed thinking belongs in the mirror merge")
        assertEquals(1, h.count("message_stop"))
    }

    @Test
    fun `fold-continuation takes precedence over search on a round that is both truncated and searching`() = runTest {
        val h = Harness()
        // A dumb controller that always declines — the point is proving it is never even ASKED
        // about the round that carries a search (round 1); round 2 legitimately has none.
        var consultedForSearchingRound = false
        val search = ToolSearchPolicy { round ->
            if (round.outcome.handoffs.toolSearches.isNotEmpty()) consultedForSearchingRound = true
            null
        }
        val fold = FoldPolicy { continuationBody() }
        val rounds = ArrayDeque<suspend (WireSink) -> TurnOutcome>()
        rounds.add { _ ->
            TurnOutcome.Success(
                hasToolUse = false,
                incomplete = false,
                usage = Usage(reasoningTokens = 516),
                handoffs = RoundHandoffs(
                    toolSearches = listOf(ToolSearchCall(ToolSearchCallId("ts_1"), "q", null, buildJsonObject { })),
                ),
            )
        }
        rounds.add { _ -> TurnOutcome.Success(hasToolUse = false, incomplete = false, usage = Usage(outputTokens = 1)) }
        FoldRunner(
            emitter = h.emitter,
            postRound = { _, sink -> RoundResult.Outcome(rounds.removeFirst().invoke(sink)) },
            foldRounds = FoldRounds(
                steps = testRoundSteps(completed = cutAtItsBound()),
                key = "t",
                log = { },
                signals = h.signals(),
                toolSearch = search,
                finish = { h.finish(it) },
            ),
        ).run(continuationBody(), fold)

        assertEquals(
            false,
            consultedForSearchingRound,
            "fold continuation wins on round 1; the search gate never sees that round's outcome",
        )
        assertEquals(1, h.count("message_stop"))
    }
}

/** DR-130: RoundStrategy's third branch — `finish(postRound(...))`, taken when neither fold nor
 *  re-anchor nor tool-search applies — hands the raw outcome straight to finishTurn, which stamps
 *  only `salvagedUsage`. So the failed round's OWN harvested burn (the DR-124 mechanism) never
 *  reached the usage store or the perf counts on that path. Every compact turn takes it. */
class RoundStrategySingleRoundTest {

    @Test
    fun `the single-round path carries the failed round's own burn`() = runTest {
        val h = Harness()
        RoundStrategy(
            emitter = h.emitter,
            runners = RoundRunners(
                steps = testRoundSteps(),
                key = "t",
                log = { },
                signals = h.signals(),
                finish = { h.finish(it) },
                toolSearch = null,
            ),
            postRoundToSink = { _, _ -> error("the single-round path must not buffer") },
            postRound = { RoundResult.Outcome(retryableFailure(outputTokens = 11)) },
        ).run(continuationBody(), fold = null, reanchor = null)
        val failure = h.finished as TurnOutcome.Failure
        assertEquals(
            11,
            failure.salvagedUsage.outputTokens,
            "a single-round failure's harvested burn must reach finishTurn's stamp (DR-124's mechanism)",
        )
    }
}

/** Blocker #5: code mode invokes the raw round post repeatedly; cancellation must retain only
 *  completed raw rounds, not a final expanded accumulator or an interrupted hidden post. */
class RoundStrategyUsageObservationTest {

    private fun rawRound(toolUse: Boolean, usage: Usage) =
        RoundResult.Outcome(TurnOutcome.Success(hasToolUse = toolUse, incomplete = false, usage = usage))

    @Test
    fun `code mode observes two completed raw rounds but never the cancelled hidden post`() = runTest {
        val h = Harness()
        val observed = mutableListOf<TurnOutcome>()
        val cancellation = kotlinx.coroutines.CancellationException("hidden post cancelled")
        var posts = 0
        val first = Usage(inputTokens = 100, outputTokens = 3, cachedTokens = 10, reasoningTokens = 1)
        val second = Usage(inputTokens = 200, outputTokens = 5, cachedTokens = 20, reasoningTokens = 2)

        val thrown = try {
            RoundStrategy(
                emitter = h.emitter,
                runners = RoundRunners(
                    steps = testRoundSteps(),
                    key = "t",
                    log = { },
                    signals = h.signals(),
                    finish = { h.finish(it) },
                ),
                postRoundToSink = { _, _ -> error("the direct code-mode path must not buffer") },
                postRound = {
                    when (++posts) {
                        1 -> rawRound(toolUse = true, first)
                        2 -> rawRound(toolUse = false, second)
                        else -> throw cancellation
                    }
                },
                interception = RoundInterception(
                    rawRoundObserved = { observed += it },
                    interceptor = RoundInterceptor { _, _, post ->
                        post("completed-1")
                        post("completed-2")
                        post("cancelled-hidden")
                    },
                ),
            ).run(continuationBody(), fold = null, reanchor = null)
            error("the cancelled hidden post must propagate")
        } catch (e: kotlinx.coroutines.CancellationException) {
            e
        }

        assertSame(cancellation, thrown, "the exact cancellation must leave the code-mode driver")
        assertEquals(2, observed.size, "only posts that returned a terminal outcome are known")
        assertEquals(listOf(100L, 200L), observed.map { (it as TurnOutcome.Success).usage.inputTokens })
        assertEquals(listOf(3L, 5L), observed.map { (it as TurnOutcome.Success).usage.outputTokens })
        assertNull(h.finished, "a cancelled hidden post must never manufacture a terminal outcome")
    }

    /** The interceptor's local work (a failed source, a disposed cell) counts on the turn it serves. */
    @Test
    fun `an interceptor's round post carries the turn's perf record`() = runTest {
        val h = Harness()
        val perf = TurnPerf()
        var seen: TurnPerf? = null
        RoundStrategy(
            emitter = h.emitter,
            runners = RoundRunners(
                steps = testRoundSteps(),
                key = "t",
                log = { },
                signals = h.signals(),
                finish = { h.finish(it) },
            ),
            postRoundToSink = { _, _ -> error("the direct code-mode path must not buffer") },
            postRound = { rawRound(toolUse = false, Usage()) },
            interception = RoundInterception(
                interceptor = RoundInterceptor { _, _, post ->
                    seen = post.perf
                    post("round")
                },
            ),
        ).run(continuationBody(), fold = null, reanchor = null, perf)

        assertSame(perf, seen, "the post an interceptor receives must name the turn's perf record")
    }

    @Test
    fun `disabled code mode does not observe ordinary raw posts`() = runTest {
        val h = Harness()
        val observed = mutableListOf<TurnOutcome>()
        RoundStrategy(
            emitter = h.emitter,
            runners = RoundRunners(
                steps = testRoundSteps(),
                key = "t",
                log = { },
                signals = h.signals(),
                finish = { h.finish(it) },
            ),
            postRoundToSink = { _, _ -> error("the direct path must not buffer") },
            postRound = {
                RoundResult.Outcome(
                    TurnOutcome.Success(
                        hasToolUse = false,
                        incomplete = false,
                        usage = Usage(outputTokens = 3),
                    ),
                )
            },
            interception = RoundInterception(rawRoundObserved = { observed += it }),
        ).run(continuationBody(), fold = null, reanchor = null)

        assertTrue(observed.isEmpty(), "ordinary turns must retain their existing accounting path")
        assertTrue(h.finished is TurnOutcome.Success, "the direct path still finishes normally")
    }

    /** The provider billed the round before the refusal, and a turn that ends with no outcome hands finishTurn nothing
     *  to stamp: its tokens reached neither the row, the budget nor the usage store. */
    @Test
    fun `a turn refused after a billed round observes the round before the refusal`() = runTest {
        val h = Harness()
        val observed = mutableListOf<TurnOutcome>()
        val refusal = StreamTornBeforeClient(IOException("refused"))
        val torn = retryableFailure(outputTokens = 7)
        var posts = 0
        val ending = RoundStrategy(
            emitter = h.emitter,
            runners = RoundRunners(
                steps = testRoundSteps(),
                key = "t",
                log = { },
                signals = h.signals(),
                finish = { h.finish(it) },
            ),
            postRoundToSink = { _, _ -> error("the direct path must not buffer") },
            postRound = { if (++posts == 1) RoundResult.Outcome(torn) else RoundResult.Ended(refusal) },
            interception = RoundInterception(rawRoundObserved = { observed += it }),
        ).run(continuationBody(), fold = null, reanchor = ReanchorPolicy { continuationBody() })

        assertEquals(2, posts, "the torn round was carried on, and that request was refused")
        assertSame(refusal, ending)
        assertEquals(listOf(7L), observed.map(::rawOutput), "the billed round reaches the turn's accounting")
        assertNull(h.finished, "a turn with no outcome is ended by its boundary, not finished here")
    }

    /** A request that never connects, and a cancelled one, throw where a refused one returns an ending. */
    @Test
    fun `a turn whose later request throws observes the round before it and still throws`() = runTest {
        for (thrown in listOf(IOException("refused"), kotlinx.coroutines.CancellationException("stopped"))) {
            val h = Harness()
            val observed = mutableListOf<TurnOutcome>()
            var posts = 0
            val seen = runCatching {
                RoundStrategy(
                    emitter = h.emitter,
                    runners = RoundRunners(
                        steps = testRoundSteps(),
                        key = "t",
                        log = { },
                        signals = h.signals(),
                        finish = { h.finish(it) },
                    ),
                    postRoundToSink = { _, _ -> error("the direct path must not buffer") },
                    postRound = {
                        if (++posts == 1) RoundResult.Outcome(retryableFailure(outputTokens = 7)) else throw thrown
                    },
                    interception = RoundInterception(rawRoundObserved = { observed += it }),
                ).run(continuationBody(), fold = null, reanchor = ReanchorPolicy { continuationBody() })
            }.exceptionOrNull()

            assertSame(thrown, seen, "the boundary still gets the failure itself")
            assertEquals(listOf(7L), observed.map(::rawOutput), "the billed round reaches the turn's accounting")
            assertNull(h.finished)
        }
    }

    /** The chat dialect puts one usage on both halves of a failure it asks to send again. */
    @Test
    fun `a failed round that reports its usage twice is observed once`() = runTest {
        val usage = Usage(inputTokens = 100, outputTokens = 7, cachedTokens = 40)
        val twice = retryableFailure().let {
            it.copy(partial = it.partial?.copy(usage = usage), salvagedUsage = usage)
        }
        val interceptors = listOf(null, RoundInterceptor { body, _, post -> post(body) })
        for (interceptor in interceptors) {
            val h = Harness()
            val observed = mutableListOf<TurnOutcome>()
            var posts = 0
            RoundStrategy(
                emitter = h.emitter,
                runners = RoundRunners(
                    steps = testRoundSteps(),
                    key = "t",
                    log = { },
                    signals = h.signals(),
                    finish = { h.finish(it) },
                ),
                postRoundToSink = { _, _ -> error("the direct path must not buffer") },
                postRound = {
                    if (++posts == 1) {
                        RoundResult.Outcome(twice)
                    } else {
                        RoundResult.Ended(StreamTornBeforeClient(IOException("refused")))
                    }
                },
                interception = RoundInterception(interceptor = interceptor, rawRoundObserved = { observed += it }),
            ).run(continuationBody(), fold = null, reanchor = ReanchorPolicy { continuationBody() })

            val raw = rawUsage(observed.single())
            assertEquals(100L, raw.inputTokens)
            assertEquals(40L, raw.cachedTokens)
            assertEquals(7L, raw.outputTokens)
        }
    }

    private fun rawOutput(outcome: TurnOutcome): Long = rawUsage(outcome).outputTokens

    /** A failed round's usage as the turn's drive adds it up. */
    private fun rawUsage(outcome: TurnOutcome): Usage {
        val failure = outcome as TurnOutcome.Failure
        return checkNotNull(failure.partial).usage + failure.salvagedUsage
    }
}

/** V4-41 follow-up: the routing change must not be observable on the HAPPY path.
 *
 *  RoundStrategy picks its branch on `reanchor == null && toolSearch == null`, so wiring a re-anchor
 *  controller moves EVERY anthropic-passthrough turn — including the ones that succeed on round one —
 *  off the single-round branch and onto ReanchorRunner. That is a live change for the OAuth heads,
 *  kimi, muse and deepseek on the success path and not only the failure path, and reading the two
 *  branches as equivalent is not the same as measuring it. This pins the observable output: the SSE
 *  bytes the client actually receives, and the outcome finishTurn is handed. The controller counts
 *  its own consultations so a routing that quietly starts consulting it cannot pass either. */
class RoundRoutingEquivalenceTest {

    @Test
    fun `a first-round Success is byte-identical with and without a re-anchor controller`() = runTest {
        var consulted = 0
        val controller = ReanchorPolicy { _ ->
            consulted++
            continuationBody()
        }
        val success = TurnOutcome.Success(
            hasToolUse = false,
            incomplete = false,
            usage = Usage(outputTokens = 5),
        )

        val plain = Harness()
        RoundStrategy(
            emitter = plain.emitter,
            runners = RoundRunners(
                steps = testRoundSteps(),
                key = "t",
                log = { },
                signals = plain.signals(),
                finish = { plain.finish(it) },
                toolSearch = null,
            ),
            postRoundToSink = { _, _ -> error("neither branch may buffer on this path") },
            postRound = { RoundResult.Outcome(success) },
        ).run(continuationBody(), fold = null, reanchor = null)

        val wired = Harness()
        RoundStrategy(
            emitter = wired.emitter,
            runners = RoundRunners(
                steps = testRoundSteps(),
                key = "t",
                log = { },
                signals = wired.signals(),
                finish = { wired.finish(it) },
                toolSearch = null,
            ),
            postRoundToSink = { _, _ -> error("neither branch may buffer on this path") },
            postRound = { RoundResult.Outcome(success) },
        ).run(continuationBody(), fold = null, reanchor = controller)

        assertEquals(plain.frames, wired.frames, "the client must see identical SSE bytes on a first-round Success")
        assertEquals(plain.finished, wired.finished, "finishTurn must be handed the same outcome")
        assertEquals(0, consulted, "a first-round Success must never consult the controller at all")
    }
}

/** The provider's reading these fold walls stand in for: a round whose reasoning stopped at 516 tokens is cut short
 *  (codex's first 518n-2 tier), and every other round finished whole. */
private fun cutAtItsBound(): CompletedRounds = CompletedRounds { round ->
    FailureCause.Provider.ReasoningCut(round.usage.reasoningTokens).takeIf { round.usage.reasoningTokens == 516L }
}
