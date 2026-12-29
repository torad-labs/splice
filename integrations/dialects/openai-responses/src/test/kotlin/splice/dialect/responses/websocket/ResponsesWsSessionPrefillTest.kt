package splice.dialect.responses.websocket

import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import splice.dialect.responses.websocket.ResponsesWsIdentity.PendingCommit
import splice.dialect.responses.websocket.WsConversation.CALL_2_EVIDENCE
import splice.dialect.responses.websocket.WsConversation.GEN
import splice.dialect.responses.websocket.WsConversation.KEY
import splice.dialect.responses.websocket.WsConversation.build
import splice.dialect.responses.websocket.WsConversation.convo

class ResponsesWsSessionPrefillTest {
    /** Clearing during a round must fence off its late terminal commit. */
    @Test
    fun `a commit built before an invalidation is discarded, not resurrected`() {
        val session = ResponsesWsSession()
        val request = build(convo(1))
        val epochAtSend = session.epochOf(KEY)
        session.cleared(KEY)
        session.completed(
            KEY,
            PendingCommit(request, GEN, epochAtSend),
            "resp_1",
            evidence = CALL_2_EVIDENCE,
        )

        assertFalse(
            session.frameFor(KEY, build(convo(2)), GEN).chained,
            "a stale-epoch commit must not resurrect a chain",
        )
    }

    /** One conversation's invalidation cannot void another conversation's in-flight commit. */
    @Test
    fun `another conversation's clear does not void an in-flight commit`() {
        val session = ResponsesWsSession()
        val request = build(convo(1))
        val epochAtSend = session.epochOf(KEY)
        session.cleared("conv-unrelated")
        session.completed(
            KEY,
            PendingCommit(request, GEN, epochAtSend),
            "resp_1",
            evidence = CALL_2_EVIDENCE,
        )

        assertTrue(
            session.frameFor(KEY, build(convo(2)), GEN).chained,
            "the unrelated clear does not fence this conversation's commit",
        )
    }

    @Test
    fun `a late stale terminal cannot remove a newer committed chain`() {
        val session = ResponsesWsSession()
        val oldRequest = build(convo(1))
        val newerRequest = build(convo(1))
        val sharedEpoch = session.epochOf(KEY)

        session.completed(
            KEY,
            PendingCommit(newerRequest, GEN, sharedEpoch),
            "resp_new",
            evidence = CALL_2_EVIDENCE,
        )
        session.completed(
            KEY,
            PendingCommit(oldRequest, GEN, sharedEpoch),
            "resp_old",
        )

        val next = session.frameFor(
            KEY,
            build(convo(2)),
            GEN,
        )
        assertTrue(next.chained)
        assertTrue(next.json.contains("resp_new"), "the stale terminal cannot replace the newer chain")
    }

    @Test
    fun `a busy prefill clear cannot erase a chain committed after its attempt began`() {
        val session = ResponsesWsSession()
        val request = build(convo(1))
        val attemptEpoch = session.epochOf(KEY)
        session.completed(
            KEY,
            PendingCommit(request, GEN, attemptEpoch),
            "resp_new",
            evidence = CALL_2_EVIDENCE,
        )

        assertFalse(session.clearedIfCurrent(KEY, attemptEpoch))
        assertTrue(
            session.frameFor(KEY, build(convo(2)), GEN).chained,
        )
    }
}
