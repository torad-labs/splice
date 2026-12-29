// What a person in Claude Desktop sees of a session on agy, with the translator run as Desktop runs it: a process of
// its own.
package splice.provider.antigravity

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

internal class DesktopProcessTest {
    @TempDir
    lateinit var tmp: Path

    private val rig by lazy { AgyRig(tmp.toRealPath()) }

    @Test
    fun `an unreadable list of agy's own servers is logged and the session still runs`() {
        val config = Files.createDirectories(rig.home.resolve(".gemini/config"))
        Files.write(config.resolve("mcp_config.json"), NOT_UTF_8)
        DesktopProcess.run(rig, ScriptedAgy()) {
            control("init-1", INITIALIZE)
            assertEquals("success", answer("init-1").str("subtype"))
            send(userMsg("u-1"))
            assertEquals(JsonPrimitive(false), result()["is_error"])
        }
        assertTrue("could not read mcp_config.json" in rig.logged.toString(), rig.logged.toString())
    }

    @Test
    fun `a tool call whose id a turn before used is drawn with its own result`() {
        val turns = listOf("first", "second").map { listOf(begun(it), done(it), STOP).joinToString("\n") }
        val seen = DesktopProcess.run(rig, ScriptedAgy(turns = turns)) {
            repeat(turns.size) {
                send(userMsg("u-$it"))
                result()
            }
        }
        assertEquals(listOf("first", "second"), blocks(seen, "tool_use").map { it.obj("input").str("command") })
        assertEquals(listOf("first", "second"), blocks(seen, "tool_result").map { it.str("content") })
    }

    @Test
    fun `a call agy finishes one turn late is drawn once, in the turn that began it`() {
        val turns = listOf(listOf(begun("slow"), STOP), listOf(done("slow"), STOP)).map { it.joinToString("\n") }
        val seen = DesktopProcess.run(rig, ScriptedAgy(turns = turns)) {
            repeat(turns.size) {
                send(userMsg("u-$it"))
                result()
            }
        }
        assertEquals(listOf("slow"), blocks(seen, "tool_use").map { it.obj("input").str("command") })
        assertEquals(1, blocks(seen, "tool_result").size)
    }

    @Test
    fun `a bare --resume begins a new session and leaves the flag after it alone`() {
        val args = listOf("--output-format", "stream-json", "--resume", "--model=$MODEL")
        DesktopProcess.run(rig, ScriptedAgy(), args) {
            control("init-1", INITIALIZE)
            assertEquals(MODEL, next { it.str("subtype") == "init" }.str("model"))
        }
        assertEquals(emptyList<JsonObject>(), rig.asked("session/resume"))
        assertEquals(1, rig.asked("session/new").size)
    }

    @Test
    fun `a resumed transcript goes on from its last whole line, however long that is`() {
        val id = "9d7c1d2e-0000-4000-8000-000000000002"
        val file = rig.transcriptFile(id)
        Files.createDirectories(file.parent)
        val long = "x".repeat(LONGER_THAN_A_TAIL)
        val whole = """{"parentUuid":null,"type":"user","message":{"role":"user","content":"$long"},"uuid":"c1"}"""
        Files.writeString(file, whole + "\n" + """{"parentUuid":"c1","type":"us""")
        DesktopProcess.run(rig, ScriptedAgy(onResume = RIG_RESUMED), rigArgs + "--resume=$id") {
            send(userMsg("u-1"))
            result()
        }
        val said = Files.readAllLines(file).single { "\"uuid\":\"u-1\"" in it }
        assertEquals("c1", Json.parseToJsonElement(said).jsonObject.str("parentUuid"))
    }

    @Test
    fun `a model or mode chosen while agy could not open is answered with why`() {
        DesktopProcess.run(rig, ScriptedAgy(onInitialize = RIG_UNKNOWN)) {
            control("sm-1", """{"subtype":"set_model","model":"$MODEL"}""")
            control("pm-1", """{"subtype":"set_permission_mode","mode":"plan"}""")
            for (id in listOf("sm-1", "pm-1")) {
                val answer = answer(id)
                assertEquals("error", answer.str("subtype"))
                assertEquals("agy refused: unknown", answer.str("error"))
            }
        }
    }

    @Test
    fun `the model list says what agy says of a model, and its name when agy says nothing`() {
        val named = """"name":"Gemini 4 Neon""""
        val described = """$named,"description":"Fast and steady""""
        val other = AgyRig(Files.createDirectory(tmp.toRealPath().resolve("other")))
        val told = mapOf(rig to RIG_OPEN_NEW.replace(named, described), other to RIG_OPEN_NEW).map { (at, open) ->
            var model = JsonObject(emptyMap())
            DesktopProcess.run(at, ScriptedAgy(onNew = open)) {
                control("init-1", INITIALIZE)
                model = answer("init-1").obj("response").getValue("models").jsonArray.single().jsonObject
            }
            model.str("displayName") to model.str("description")
        }
        assertEquals(listOf("Gemini 4 Neon" to "Fast and steady", "Gemini 4 Neon" to "Gemini 4 Neon"), told)
    }

    @Test
    fun `a server asked for with other settings is said to run as it was, while a new one is added`() {
        var changed = JsonObject(emptyMap())
        DesktopProcess.run(rig, ScriptedAgy(onResume = RIG_RESUMED)) {
            control("init-1", """{"subtype":"initialize","mcpServers":{"files":{"command":"/opt/a"}}}""")
            answer("init-1")
            val wanted = """{"files":{"command":"/opt/b"},"extra":{"command":"/opt/c"}}"""
            control("set-1", """{"subtype":"mcp_set_servers","servers":$wanted}""")
            changed = answer("set-1").obj("response")
        }
        assertEquals(setOf("files"), changed.obj("errors").keys)
        assertEquals(listOf(JsonPrimitive("extra")), changed.getValue("added").jsonArray.toList())
        val running = rig.asked("session/resume").single().getValue("mcpServers").jsonArray
            .associate { it.jsonObject.str("name") to it.jsonObject.str("command") }
        assertEquals(mapOf("files" to "/opt/a", "extra" to "/opt/c"), running)
    }

    @Test
    fun `a skill summary cut inside an emoji loses it whole`() {
        Files.createDirectories(rig.project.resolve(".git"))
        val skill = Files.createDirectories(rig.home.resolve(".claude/skills/wave")).resolve("SKILL.md")
        val start = "a".repeat(SUMMARY_UP_TO_THE_CUT)
        Files.writeString(skill, "---\ndescription: $start\uD83D\uDE00tail\n---\nBody\n")
        DesktopProcess.run(rig, ScriptedAgy(onInitialize = OFFERS_APPEND)) {
            control("init-1", INITIALIZE)
            answer("init-1")
        }
        val index = rig.asked("session/new").single().obj("_meta").obj("antigravity").obj("systemPrompt").str("append")
        assertTrue("- wave: $start... ($skill)" in index.orEmpty(), index)
    }

    /** agy begins the call `t-1` that runs [command]. */
    private fun begun(command: String) =
        """upd '{"sessionUpdate":"tool_call","toolCallId":"t-1","kind":"execute","title":"$command",""" +
            """"status":"in_progress","rawInput":{"command":"$command"}}'"""

    /** agy says the call `t-1` completed with [text]. */
    private fun done(text: String) =
        """upd '{"sessionUpdate":"tool_call_update","toolCallId":"t-1","status":"completed",""" +
            """"content":[{"type":"content","content":{"type":"text","text":"$text"}}]}'"""

    /** Every whole block of [type] Desktop was shown. */
    private fun blocks(seen: SeenOut, type: String): List<JsonObject> = seen.lines
        .filter { it.str("type") == "assistant" || it.str("type") == "user" }
        .flatMap { (it.obj("message")["content"] as? JsonArray).orEmpty() }
        .map { it.jsonObject }
        .filter { it.str("type") == type }

    private fun userMsg(uuid: String) =
        """{"type":"user","message":{"role":"user","content":"go on"},"parent_tool_use_id":null,"uuid":"$uuid"}"""

    private fun JsonObject.str(key: String): String? =
        (this[key] as? JsonPrimitive)?.takeUnless { it is JsonNull }?.content

    private fun JsonObject.obj(key: String): JsonObject = getValue(key).jsonObject
}

private const val MODEL = "claude-antigravity--gem-4-neon"
private const val INITIALIZE = """{"subtype":"initialize"}"""
private const val STOP = """stop "${'$'}id" end_turn"""
private const val OFFERS_APPEND =
    """      say '{"jsonrpc":"2.0","id":'"${'$'}id"',"result":{"protocolVersion":1,"agentCapabilities":""" +
        """{"_meta":{"antigravity":{"systemPrompt":{"append":true}}}}}}'"""
private const val LONGER_THAN_A_TAIL = 5 * 1024 * 1024

/** How much of a long summary the index keeps before its ellipsis, less the first half of the emoji there. */
private const val SUMMARY_UP_TO_THE_CUT = 156
private val NOT_UTF_8 = byteArrayOf(-1, -2)
