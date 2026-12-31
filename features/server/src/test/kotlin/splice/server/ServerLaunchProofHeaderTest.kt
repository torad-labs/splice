// The turn key a session splice launched proves itself in (`x-splice-launch-proof`) opens this machine's own daemon,
// and is none of the server's keys. A provider whose `forward_headers` names that header is still never sent it, over
// real HTTP on loopback; the test reads what the provider's server got.
package splice.server

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.client.LAUNCH_PROOF_HEADER
import splice.core.topology.ForwardHeaders
import splice.server.relay.ChatServer
import splice.server.relay.HeadUpstreams
import java.nio.file.Path

private const val TURN_KEY = "synthetic-local-turn-key"

internal class ServerLaunchProofHeaderTest {
    @Test
    fun `a launch proof named in forward_headers stays here while a tag beside it rides`(@TempDir state: Path) {
        val box = ScriptedBox("box")
        val provider = BoxServer(box.base)
        val named = ForwardHeaders(listOf("X-Splice-Launch-Proof", "x-team-tag"))
        val rig = OpenAiRig(
            state,
            object : HeadUpstreams {
                override fun chat(head: String): ChatServer? = provider.takeIf { head == "team" }

                override fun forwarded(head: String): List<String> = named.carried
            },
        )
        try {
            val sent = listOf(LAUNCH_PROOF_HEADER to TURN_KEY, "x-team-tag" to "research")
            assertEquals(200, rig.chat(rig.keyFor("ola@example.com"), CHAT, extra = sent).statusCode())
            val headers = box.asked.single().headers
            assertEquals("research", headers["x-team-tag"])
            assertFalse(headers.values.any { TURN_KEY in it }, "the provider's server was sent the turn key")
        } finally {
            rig.close()
            box.stop()
        }
    }
}
