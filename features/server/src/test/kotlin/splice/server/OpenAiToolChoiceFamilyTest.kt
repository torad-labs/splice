// NEW: a chat request can declare `tools` and the older `functions` side by side, and `tool_choice` picks among the
// tools alone. With every tool stripped by the session's policy, an allowed function used to satisfy a required
// choice, so the provider was asked for a call it had no tool for. Asked over HTTP, before a scripted provider.
package splice.server

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.client.LAUNCH_OWNER_HEADER
import splice.core.client.LocalLaunchHeaders
import splice.core.turn.ActiveToolSurface
import splice.core.turn.ToolSurfacePolicy
import splice.core.turn.ToolSurfacePolicyResolver
import splice.core.util.JsonScalars
import splice.core.wire.HttpStatus
import splice.server.relay.ChatServer
import splice.server.relay.HeadUpstreams
import java.nio.file.Path

private const val READ = """{"name":"read"}"""
private const val ERASE = """{"name":"erase"}"""

internal class OpenAiToolChoiceFamilyTest {
    private val box = ScriptedBox("provider")
    private val session = listOf(LocalLaunchHeaders.SPLICE_SESSION to "session", LAUNCH_OWNER_HEADER to "owner")
    private lateinit var rig: OpenAiRig
    private lateinit var key: String

    @BeforeEach
    fun open(@TempDir state: Path) {
        rig = OpenAiRig(
            state,
            object : HeadUpstreams {
                override fun chat(head: String): ChatServer? = BoxServer(box.base).takeIf { head == "team" }
            },
        )
        rig.mode.nativeChat.policyResolver = ReadOnly
        key = rig.keyFor("member@example.invalid")
    }

    @AfterEach
    fun close() {
        rig.close()
        box.stop()
    }

    @Test
    fun `a required tool choice is not satisfied by an allowed legacy function`() {
        val refused = rig.chat(key, request(tool = ERASE, function = READ), extra = session)
        assertEquals(HttpStatus.BAD_REQUEST, refused.statusCode(), refused.body())
        assertTrue("tool_choice 'required'" in JsonScalars.str(openAiError(refused.body()), "message").orEmpty())
        assertTrue(box.asked.isEmpty(), "nothing is sent to the provider")

        val served = rig.chat(key, request(tool = READ, function = ERASE), extra = session)
        assertEquals(HttpStatus.OK, served.statusCode(), served.body())
        assertTrue("erase" !in box.asked.single().body, "an allowed tool satisfies it")
    }

    private fun request(tool: String, function: String): String =
        """{"model":"team-model","tools":[{"type":"function","function":$tool}],"functions":[$function],""" +
            """"tool_choice":"required","messages":[{"role":"user","content":"hi"}]}"""

    private object ReadOnly : ToolSurfacePolicyResolver {
        private val surface = ActiveToolSurface(ToolSurfacePolicy(listOf("read")), "digest")

        override fun resolve(sessionId: String): ActiveToolSurface? = null

        override fun resolveNative(
            sessionId: String,
            launchOwner: String,
            keyId: String,
            person: String,
            command: String,
        ): ActiveToolSurface = surface
    }
}
