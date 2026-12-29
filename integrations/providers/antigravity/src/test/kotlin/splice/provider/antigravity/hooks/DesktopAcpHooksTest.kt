package splice.provider.antigravity.hooks

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.client.ForegroundToolCall
import splice.core.client.ForegroundToolPhase
import splice.provider.antigravity.AgyDriver
import splice.provider.antigravity.AgyFrames.answer
import splice.provider.antigravity.AgyFrames.update
import splice.provider.antigravity.AgyRig
import splice.provider.antigravity.JsonFields.array
import splice.provider.antigravity.JsonFields.obj
import splice.provider.antigravity.JsonFields.str
import splice.provider.antigravity.ScriptedAgy
import java.nio.file.Files
import java.nio.file.Path

class DesktopAcpHooksTest {
    @TempDir
    lateinit var tmp: Path

    private val session =
        """{"sessionId":"s-1","modes":{"currentModeId":"default"},"configOptions":[""" +
            """{"id":"model","currentValue":"gemini-4-neon",""" +
            """"options":[{"value":"gemini-4-neon","name":"Gemini 4 Neon"}]},""" +
            """{"id":"thought_level","currentValue":"high","options":[{"value":"low","name":"Low"},""" +
            """{"value":"high","name":"High"}]}],""" +
            """"models":{"availableModels":[{"modelId":"gemini-4-neon-low"},{"modelId":"gemini-4-neon-high"}]}}"""
    private val hello = """read l; echo '{"jsonrpc":"2.0","id":1,"result":{"protocolVersion":1}}'"""
    private val opened = "$hello\nread l; echo '{\"jsonrpc\":\"2.0\",\"id\":2,\"result\":$session}'"

    @Test
    fun `slash login in an ACP session opens Console Accounts and never reaches agy`() {
        var loginCount = 0
        val hooks = AcpSessionHooks(
            login = AcpLoginOpener {
                loginCount++
                "Opened Splice Console's Accounts page."
            },
        )
        val loginMsg = """{"type":"user","message":{"role":"user","content":"/login"},""" +
            """"parent_tool_use_id":null,"priority":"next","uuid":"u-login"}"""
        val rig = AgyRig(tmp)
        var local = emptyList<JsonObject>()
        rig.run(ScriptedAgy(), hooks = hooks) {
            send(loginMsg)
            result()
            local = seen.toList()
            send(USER)
            result()
        }
        // agy reads its requests in order, so whatever /login had sent it would stand before the next prompt.
        val prompts = rig.asked("session/prompt").flatMap { it.array("prompt") }.map { it.jsonObject.str("text") }
        assertEquals(listOf("hi"), prompts)
        assertEquals(1, loginCount)
        val reply = local.single { it.str("type") == "assistant" }.obj("message").array("content").single().jsonObject
        assertEquals("Opened Splice Console's Accounts page.", reply.str("text"))
        assertEquals("false", local.last()["is_error"]?.jsonPrimitive?.content)
    }

    @Test
    fun `slash login sent during an active ACP turn does not mix into the live answer`() {
        var loginCount = 0
        val hooks = AcpSessionHooks(
            login = AcpLoginOpener {
                loginCount++
                "SHOULD_NOT_MIX"
            },
        )
        val consumed = tmp.resolve("login-consumed")
        val prompt = listOf(
            "read l",
            update(CHUNK.replace("TEXT", "Working")),
            "while [ ! -e '$consumed' ]; do sleep 0.02; done",
            answer(3, "end_turn"),
            "read l",
        ).joinToString("\n")
        val loginMsg = """{"type":"user","message":{"role":"user","content":"/login"},""" +
            """"parent_tool_use_id":null,"priority":"next","uuid":"u-login-mid"}"""
        val seen = rig("$opened\n$prompt", hooks) {
            send(USER)
            next { it.str("type") == "stream_event" && it.obj("event").str("type") == "content_block_delta" }
            send(loginMsg)
            next { it.str("type") == "user" && it.str("uuid") == "u-login-mid" }
            Files.createFile(consumed)
            next { it.str("type") == "result" }
        }
        assertEquals(0, loginCount, "/login must be ignored while a turn is actively running")
        val reply = seen.single { it.str("type") == "assistant" }.obj("message").array("content").single().jsonObject
        assertEquals("Working", reply.str("text"))
    }

    @Test
    fun `ACP session emits SessionStarts and ForegroundTools lifecycle events in-process`() {
        val starts = mutableListOf<Pair<String, String>>()
        val fg = mutableListOf<ForegroundToolCall>()
        val hooks = AcpSessionHooks(
            sessionStart = AcpSessionStart { id, cwd -> starts += id to cwd },
            foreground = { fg += it },
        )
        val prompt = listOf(
            "read l",
            update(
                """{"sessionUpdate":"tool_call","toolCallId":"t-fg","title":"Run ls","kind":"execute",""" +
                    """"status":"pending","rawInput":{"command":"ls"}}""",
            ),
            update(
                """{"sessionUpdate":"tool_call_update","toolCallId":"t-fg","status":"completed",""" +
                    """"content":[{"type":"content","content":{"type":"text","text":"ok"}}]}""",
            ),
            answer(3, "end_turn"),
            "read l",
        ).joinToString("\n")
        rig("$opened\n$prompt", hooks) {
            send(USER)
            next { it.str("type") == "result" }
        }
        assertEquals(listOf("s-1" to project().toString()), starts)
        assertEquals(
            listOf(
                ForegroundToolPhase.SESSION_START,
                ForegroundToolPhase.START,
                ForegroundToolPhase.END,
                ForegroundToolPhase.SESSION_END,
            ),
            fg.map { it.phase },
        )
        assertEquals("t-fg", fg[1].toolUseId)
        assertEquals("t-fg", fg[2].toolUseId)
    }

    @Test
    fun `resumed ACP session still refreshes ForegroundTools SESSION_START without firing SessionStarts`() {
        val starts = mutableListOf<Pair<String, String>>()
        val fg = mutableListOf<ForegroundToolCall>()
        val hooks = AcpSessionHooks(
            sessionStart = AcpSessionStart { id, cwd -> starts += id to cwd },
            foreground = { fg += it },
            foregroundOwner = "owner-resumed",
        )
        val prompt = listOf("read l", answer(3, "end_turn"), "read l").joinToString("\n")
        rig("$opened\n$prompt", hooks, extraArgs = listOf("--resume=s-1")) {
            send(USER)
            next { it.str("type") == "result" }
        }
        assertEquals(emptyList<Pair<String, String>>(), starts, "resumed ACP session must not re-run SessionStarts")
        assertEquals(listOf(ForegroundToolPhase.SESSION_START, ForegroundToolPhase.SESSION_END), fg.map { it.phase })
        assertEquals("owner-resumed", fg.first().owner)
    }

    private fun rig(
        script: String,
        hooks: AcpSessionHooks,
        extraArgs: List<String> = emptyList(),
        drive: suspend AgyDriver.() -> Unit,
    ): List<JsonObject> = AgyRig(tmp).runScript(script, extraArgs, hooks, drive = drive)

    private fun project(): Path = tmp.resolve("work.dir")
}

private const val CHUNK = """{"sessionUpdate":"agent_message_chunk","content":{"type":"text","text":"TEXT"}}"""
private const val USER = """{"type":"user","message":{"role":"user","content":"hi"},""" +
    """"parent_tool_use_id":null,"priority":"next","uuid":"u-1"}"""
