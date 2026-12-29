// NEW: what a provider holds for a turn (BuiltTurn.onEnd, a llama-server slot lease) ends when a restart's hold turns
// the compaction away. The end was registered only after the hold, so a compaction refused there left its slot reading
// as busy for as long as the daemon ran.
package splice.head.admission

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.parse.AnthropicTurnBody
import splice.head.HeadDeps
import splice.head.HeadServer
import splice.head.headDeps
import splice.head.openAiProvider
import splice.upstream.BuiltTurn
import splice.upstream.Provider
import splice.upstream.TurnEnd
import splice.upstream.Waiter
import splice.upstream.retry.InflightGate
import splice.upstream.transport.UpstreamClient
import java.net.Socket
import java.nio.file.Path
import kotlin.time.Duration.Companion.minutes

private const val HOLD_MS = 600_000L

// why: a behavior that is wrong never ends the lease, so the wait needs an end of its own; a loaded machine is not one.
private val HANG_BACKSTOP = 5.minutes

/** A provider whose turn holds something until it hears the turn's end. */
private class Leasing(private val base: Provider) : Provider by base {
    val ended = CompletableDeferred<Unit>()

    override fun buildTurn(body: AnthropicTurnBody, compact: Boolean, sessionId: String?): BuiltTurn =
        base.buildTurn(body, compact, sessionId).copy(onEnd = TurnEnd { ended.complete(Unit) })
}

class CompactionHoldLeaseTest {
    @Test
    fun `a compaction turned away by a restart's hold gives back what its provider held`(
        @TempDir tmp: Path,
    ) = runBlocking {
        val held = CompletableDeferred<Unit>()
        val provider = Leasing(openAiProvider())
        val head = HeadServer(
            provider = provider,
            listenPort = 0,
            deps = headDeps(
                tmp = tmp,
                upstream = UpstreamClient(totalTimeoutMs = 30_000),
                gate = InflightGate({ 1 }),
                log = {},
                // The head's waiter paces the hold's poll: its first wait says the compaction is held.
                seams = HeadDeps.HeadSeams(
                    waiter = Waiter { ms ->
                        held.complete(Unit)
                        delay(ms)
                    },
                ),
            ),
        )
        head.start()
        try {
            head.compactionHold.hold(HOLD_MS)
            val refused = async(Dispatchers.IO) { compact(head.port) }
            withTimeout(HANG_BACKSTOP) { held.await() }
            assertFalse(provider.ended.isCompleted, "a held compaction still has its slot")

            head.stop()

            assertEquals("", refused.await(), "the stopping head closes the connection with no HTTP answer")
            withTimeout(HANG_BACKSTOP) { provider.ended.await() }
        } finally {
            head.stop()
        }
    }

    /** Sends one compaction over a connection of its own and returns every byte the head answered before it closed. */
    private fun compact(port: Int): String = Socket("127.0.0.1", port).use { socket ->
        socket.soTimeout = HANG_BACKSTOP.inWholeMilliseconds.toInt()
        val request = "POST /v1/messages HTTP/1.1\r\nHost: 127.0.0.1:$port\r\n" +
            "Authorization: Bearer test-inference-token\r\nContent-Type: application/json\r\n" +
            "x-claude-code-session-id: sess-held-compaction\r\nConnection: close\r\n" +
            "Content-Length: ${COMPACTION.toByteArray().size}\r\n\r\n$COMPACTION"
        socket.getOutputStream().apply {
            write(request.toByteArray())
            flush()
        }
        socket.getInputStream().readAllBytes().toString(Charsets.UTF_8)
    }
}

/** Claude Code's own summarizer marker makes this a compaction (CompactClassifier). */
private const val COMPACTION = """{"model":"claude-openai--gpt-5.6-sol","stream":true,"max_tokens":64,""" +
    """"system":"You are tasked with summarizing conversations for another agent.",""" +
    """"messages":[{"role":"user","content":"compact"}]}"""
