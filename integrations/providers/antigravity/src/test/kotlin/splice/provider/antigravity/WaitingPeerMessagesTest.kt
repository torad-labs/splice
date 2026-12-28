// A peer's message that comes while a Desktop session on agy answers: it waits, goes to agy in its turn when the answer
// ends, never gets in front of what the person typed, and is lost only when no agy is left to take it.
package splice.provider.antigravity

import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.provider.antigravity.peer.DesktopPeerInbox
import splice.provider.antigravity.peer.DesktopPeerInboxFactory
import splice.provider.antigravity.peer.DesktopPeerMessage
import splice.provider.antigravity.peer.DesktopPeerOutcome
import splice.provider.antigravity.peer.DesktopPeerWiring
import java.nio.file.Files
import java.nio.file.Path

internal class WaitingPeerMessagesTest {
    @TempDir
    lateinit var tmp: Path

    private val messages = Channel<DesktopPeerMessage>(Channel.UNLIMITED)
    private val inbox = object : DesktopPeerInbox {
        override val socketPath: String? = null
        override val pidDomain: String? = null
        override val procStart: String? = null
        override val incoming: ReceiveChannel<DesktopPeerMessage> = messages

        override fun close() {
            messages.close()
        }
    }
    private val peer = DesktopPeerWiring(inbox = DesktopPeerInboxFactory { _, _, _, _ -> inbox })

    @Test
    fun `messages that come during an answer go to agy when it ends, in the order they came`() {
        val rig = AgyRig(tmp)
        val first = DesktopPeerMessage("peer one")
        val second = DesktopPeerMessage("peer two")
        rig.run(ScriptedAgy(turns = listOf(UNTIL_TOLD)), peer = peer) {
            send(typed("typed", "u-1"))
            working()
            messages.send(first)
            messages.send(second)
            assertFalse(first.outcome.isCompleted || second.outcome.isCompleted, "both wait while agy answers")
            endAnswer()
            repeat(3) { result() }
            assertEquals(DesktopPeerOutcome.Delivered, first.outcome.await())
            assertEquals(DesktopPeerOutcome.Delivered, second.outcome.await())
        }
        assertEquals(listOf("typed", "peer one", "peer two"), prompts(rig))
    }

    @Test
    fun `a message that comes while no answer runs goes to agy at once`() {
        val rig = AgyRig(tmp)
        val message = DesktopPeerMessage("peer one")
        rig.run(ScriptedAgy(), peer = peer) {
            send(typed("typed", "u-1"))
            result()
            messages.send(message)
            result()
            assertEquals(DesktopPeerOutcome.Delivered, message.outcome.await())
        }
        assertEquals(listOf("typed", "peer one"), prompts(rig))
    }

    @Test
    fun `what the person types during an answer joins it at once, ahead of a message that waits`() {
        val rig = AgyRig(tmp)
        val message = DesktopPeerMessage("peer one")
        rig.run(ScriptedAgy(turns = listOf(UNTIL_TOLD)), peer = peer) {
            send(typed("typed", "u-1"))
            working()
            messages.send(message)
            send(typed("typed later", "u-2"))
            next { it.str("type") == "user" && it.str("uuid") == "u-2" }
            assertFalse(message.outcome.isCompleted, "the message still waits")
            endAnswer()
            repeat(2) { result() }
            assertEquals(DesktopPeerOutcome.Delivered, message.outcome.await())
        }
        assertEquals(listOf("typed", "typed later", "peer one"), prompts(rig))
    }

    @Test
    fun `a message that waits goes to agy after the person stops the answer`() {
        val rig = AgyRig(tmp)
        val message = DesktopPeerMessage("peer one")
        rig.run(stoppable(), peer = peer) {
            send(typed("typed", "u-1"))
            working()
            messages.send(message)
            control("stop-1", """{"subtype":"interrupt"}""")
            assertEquals("cancelled", result().str("stop_reason"))
            result()
            assertEquals(DesktopPeerOutcome.Delivered, message.outcome.await())
        }
        assertEquals(listOf("typed", "peer one"), prompts(rig))
    }

    @Test
    fun `a switch transfers an unclaimed peer message only to the next owner`() {
        val rig = AgyRig(tmp)
        val nextOwner = mutableListOf<String>()
        val message = DesktopPeerMessage("peer one") { nextOwner.add("peer one") }
        rig.run(stoppable(), peer = peer) {
            send(typed("typed", "u-1"))
            working()
            messages.send(message)
            control("sm-1", """{"subtype":"set_model","model":"claude-opus-5-5"}""")
            assertEquals(0, withTimeoutOrNull(10_000L) { running.await() })
        }
        assertEquals(DesktopPeerOutcome.Transferred, runBlocking { message.outcome.await() })
        assertEquals(listOf("peer one"), nextOwner)
        assertEquals(listOf("typed"), prompts(rig))
    }

    @Test
    fun `agy ending during an answer tells the sender of a waiting message why it is lost`() {
        val rig = AgyRig(tmp)
        val message = DesktopPeerMessage("peer one")
        rig.run(ScriptedAgy(turns = listOf("$UNTIL_ASKED\nexit 0")), peer = peer) {
            send(typed("typed", "u-1"))
            working()
            messages.send(message)
            endAnswer()
            result()
            message.outcome.await()
        }
        val lost = whyLost(message)
        assertTrue("agy ended" in lost, lost)
    }

    /** The answer under way has begun. */
    private suspend fun AgyDriver.working() {
        next { it.str("type") == "stream_event" && "content_block_delta" in it.toString() }
    }

    /** Lets the scripted agy past [UNTIL_ASKED]. */
    private fun endAnswer() {
        Files.createFile(tmp.resolve("go"))
    }

    /** An agy whose first answer runs until it is cancelled. */
    private fun stoppable() = ScriptedAgy(
        turns = listOf("$SAYS_WORKING\npending=\"${'$'}id\""),
        onCancel = """stop "${'$'}pending" cancelled""",
    )

    private fun whyLost(message: DesktopPeerMessage): String =
        (runBlocking { message.outcome.await() } as DesktopPeerOutcome.Dropped).detail

    private fun typed(text: String, uuid: String) =
        """{"type":"user","message":{"role":"user","content":"$text"},"parent_tool_use_id":null,"uuid":"$uuid"}"""

    private fun prompts(rig: AgyRig): List<String> = rig.asked("session/prompt").map { params ->
        params.getValue("prompt").jsonArray.single().jsonObject.str("text").orEmpty()
    }

    private fun JsonObject.str(key: String): String? =
        (this[key] as? JsonPrimitive)?.takeUnless { it is JsonNull }?.content
}

private const val SAYS_WORKING =
    """upd '{"sessionUpdate":"agent_message_chunk","content":{"type":"text","text":"Working"}}'"""
private const val UNTIL_ASKED = SAYS_WORKING + "\n" + "while [ ! -e \"\$DIR/go\" ]; do sleep 0.02; done"
private const val UNTIL_TOLD = UNTIL_ASKED + "\n" + "stop \"\$id\" end_turn"
