package splice.provider.antigravity.door

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.net.http.HttpClient
import java.nio.file.Files
import java.nio.file.Path

/** The Dec 22–29 replay retains message kinds, order, line joins and expected current input. All values
 * are synthetic. 842 complete sequences and 44 recoverable suffixes. No credentials, chat text or IDs. */
class DoorRequestReplayTest {
    @Test
    fun `switching after compaction delivers the child reports and interruption to agy exactly once`() {
        val transcript = Json.parseToJsonElement(resource("agy-switch.json")).jsonArray
        val now = JsonPrimitive("  which markers were reported?  ")
        val handoff = parse(transcript + message("user", now))
        assertEquals(now, handoff.latestUserContent)
        DoorToolBridge().use { bridge ->
            val client = HttpClient.newHttpClient()
            requireNotNull(bridge.openPrompt())
            bridge.armOpeningContext(null, handoff.transcript.history)
            val steps = invocation(client, bridge).getValue("injectSteps").jsonArray
            val history = steps.joinToString("") {
                it.jsonObject.getValue("systemMessage").jsonObject.getValue("systemMessage").jsonPrimitive.content
            }
            assertFalse("OLD UNCOMPACTED DATA" in history)
            assertFalse("PREVIOUS ANSWER" in history)
            val markers = listOf(
                "Current plan is ALDER.",
                "The first marker is CEDAR.",
                "Reading the bundle",
                "[Request interrupted by user]",
                "You were stopped before you had finished.",
                "it may still have taken effect.",
                "The second marker is HAZEL.",
                "  keep the two spaces on both sides  ",
                "[Request interrupted by user for tool use]",
                "The last marker is BIRCH.",
            )
            var position = -1
            for (marker in markers) {
                val at = history.indexOf(marker)
                assertTrue(at > position, marker)
                assertEquals(at, history.lastIndexOf(marker), marker)
                position = at
            }
            assertTrue(invocation(client, bridge).isEmpty())
        }
    }

    @Test
    fun `escaped history and a correction cross agy's one MiB per hook without truncation or replay`(
        @TempDir folder: Path,
    ) = runBlocking {
        val client = HttpClient.newHttpClient()
        val system = "⏩\\\"\n".repeat(65_000)
        val history = "🧬\\\"\u0000".repeat(69_000)
        val correction = "  Keep this 🧵 \n".repeat(78_000)
        val data = row("uot", 1).getValue("content").jsonArray
        val ask = parse(listOf(message("user", JsonArray(listOf(data.first(), DoorToolRpc.text(correction))))))
        DoorToolBridge().use { bridge ->
            bridge.installHook(folder)
            bridge.setTools(listOf(AnthropicToolDef("marker", "Get marker", JsonObject(emptyMap()))))
            val mailbox = requireNotNull(bridge.openPrompt())
            bridge.armOpeningContext(system, history)
            val journal = DoorToolJournal(null)
            journal.open(ask)
            val response = async(Dispatchers.IO) { postToolCall(client, bridge, "marker", "test") }
            val call = mailbox.calls.receive()
            assertTrue(bridge.offerToDesktop(mailbox, call.id))
            val result = ask.trailingToolResults.single().copy(toolUseId = call.id)
            bridge.deliverResults(mailbox, ask.copy(trailingToolResults = listOf(result)), journal)
            response.await()

            val parts = commands(folder)
            assertTrue(parts.size >= 3)
            val steps = parts.flatMapIndexed { i, command ->
                assertTrue("/hook?part=$i&generation=" in command)
                val body = invocation(client, bridge, i)
                assertTrue(body.toString().encodeToByteArray().size <= 1_048_576)
                assertTrue(invocation(client, bridge, i).isEmpty())
                body.getValue("injectSteps").jsonArray.map { it.jsonObject }
            }
            val context = steps.takeWhile { "systemMessage" in it }
            assertEquals(
                system + history,
                context.joinToString("") {
                    it.getValue("systemMessage").jsonObject.getValue("systemMessage").jsonPrimitive.content
                        .substringAfter('\n')
                },
            )
            val user = steps.drop(context.size).joinToString("") { it.getValue("userMessage").jsonPrimitive.content }
            assertEquals(correction, user)
            bridge.armOpeningContext("short")
            assertEquals(1, commands(folder).size)
            assertTrue(invocation(client, bridge, 1).isEmpty())
            assertTrue("short" in invocation(client, bridge).toString())
            bridge.armOpeningContext("stale")
            bridge.openPrompt()
            assertTrue(invocation(client, bridge).isEmpty())
        }
    }

    @Test
    fun `a delayed command cannot claim the same part on another prompt`(@TempDir folder: Path) {
        DoorToolBridge().use { bridge ->
            bridge.installHook(folder)
            val first = requireNotNull(bridge.openPrompt())
            bridge.armOpeningContext("First generation")
            val stale = commands(folder).single()
            bridge.endPrompt(first, "superseded")
            requireNotNull(bridge.openPrompt())
            bridge.armOpeningContext("Second generation")
            val late = execute(stale)
            assertTrue(late.first != 0)
            assertFalse("Second generation" in late.second)
            assertFalse(bridge.contextReady)
            val current = execute(commands(folder).single())
            assertEquals(0, current.first)
            assertTrue("Second generation" in current.second)
            assertTrue(bridge.contextReady)
        }
    }

    @Test
    fun `a failed response write cannot acknowledge or replay a correction`(@TempDir folder: Path) {
        DoorToolBridge().use { bridge ->
            bridge.installHook(folder)
            requireNotNull(bridge.openPrompt())
            bridge.armOpeningContext("Marker " + "content".repeat(20_000))
            val command = commands(folder).single()
            val failed = execute(command, full = true)
            assertTrue(failed.first != 0)
            assertFalse(bridge.contextReady)
            val repeated = execute(command)
            assertTrue(repeated.first != 0)
            assertFalse("Marker" in repeated.second)
            assertFalse(bridge.contextReady)
        }
    }

    @Test
    fun `every middle part is required even when the final command succeeds`(@TempDir folder: Path) {
        DoorToolBridge().use { bridge ->
            bridge.installHook(folder)
            requireNotNull(bridge.openPrompt())
            bridge.armOpeningContext("abcdefghij".repeat(230_000))
            val commands = commands(folder)
            assertTrue(commands.size >= 3)
            commands.forEachIndexed { index, command ->
                if (index != 1) assertEquals(0, execute(command).first)
            }
            assertFalse(bridge.contextReady)
            assertEquals(0, execute(commands[1]).first)
            assertTrue(bridge.contextReady)
        }
    }

    private fun execute(command: String, full: Boolean = false): Pair<Int, String> {
        val builder = ProcessBuilder("sh", "-c", command).redirectError(ProcessBuilder.Redirect.DISCARD)
        if (full) builder.redirectOutput(Path.of("/dev/full").toFile())
        val process = builder.start()
        process.outputStream.use { it.write("{}".encodeToByteArray()) }
        val output = process.inputStream.bufferedReader().use { it.readText() }
        return process.waitFor() to output
    }

    private fun commands(folder: Path): List<String> =
        Json.parseToJsonElement(Files.readString(folder.resolve(".agents/hooks.json"))).jsonObject
            .getValue("splice-door").jsonObject.getValue("PreInvocation").jsonArray
            .map { it.jsonObject.getValue("command").jsonPrimitive.content }

    @Test
    fun `the week of Desktop requests selects the right input and delivers each mixed callback once`() = runBlocking {
        val client = HttpClient.newHttpClient()
        var count = 0
        var tools = 0
        var mixed = 0
        var notes = 0
        val chats = mutableMapOf<String, List<JsonObject>>()
        DoorToolBridge().use { bridge ->
            bridge.setTools(listOf(AnthropicToolDef("marker", "Get marker", JsonObject(emptyMap()))))
            for (line in resource("agy-desktop-shapes.txt").lineSequence().filter(String::isNotBlank)) {
                val fields = line.split(' ')
                val (chat, kept, expected) = fields
                val before = chats[chat].orEmpty().subList(0, kept.toInt())
                val entries = before + fields.drop(3).mapIndexed { i, shape -> row(shape, before.size + i) }
                chats[chat] = entries
                val ask = parse(entries)
                count++
                val label = "request $count"
                val user = entries.last { it["role"] == JsonPrimitive("user") }.getValue("content")
                if (entries.last()["role"] == JsonPrimitive("system")) notes++
                if ('o' !in expected) {
                    val content = if (expected == "s") user else JsonArray(user.jsonArray.takeLast(expected.length))
                    assertEquals(content, ask.latestUserContent, label)
                    assertTrue(ask.trailingToolResults.isEmpty(), label)
                    continue
                }
                tools++
                val blocks = user.jsonArray.map { it.jsonObject }
                val id = blocks.first().getValue("tool_use_id").jsonPrimitive.content
                assertEquals(listOf(id), ask.trailingToolResults.map { it.toolUseId }, label)
                assertEquals(blocks.drop(1), ask.besideResults, label)
                if (expected.length > 1) {
                    mixed++
                    checkCallback(ask, bridge, client, blocks)
                }
            }
        }
        assertEquals(886, count)
        assertEquals(58, chats.size)
        assertEquals(509, tools)
        assertEquals(6, mixed)
        assertEquals(215, notes)
    }

    private suspend fun checkCallback(
        ask: DoorAgyAsk,
        bridge: DoorToolBridge,
        client: HttpClient,
        blocks: List<JsonObject>,
    ) = coroutineScope {
        val mailbox = requireNotNull(bridge.openPrompt())
        val journal = DoorToolJournal(null)
        journal.open(ask)
        val response = async(Dispatchers.IO) { postToolCall(client, bridge, "marker", "test") }
        val call = mailbox.calls.receive()
        assertTrue(bridge.offerToDesktop(mailbox, call.id))
        val returned = ask.trailingToolResults.single().copy(toolUseId = call.id)
        repeat(2) { bridge.deliverResults(mailbox, ask.copy(trailingToolResults = listOf(returned)), journal) }
        val result = Json.parseToJsonElement(response.await()).jsonObject.getValue("result").jsonObject
        val text = result.getValue("content").jsonArray.single().jsonObject.getValue("text")
        assertEquals(blocks.first()["content"], text)
        val steps = invocation(client, bridge).getValue("injectSteps").jsonArray
        assertEquals(blocks.drop(1).map { it["text"] }, steps.map { it.jsonObject["userMessage"] })
        assertTrue(invocation(client, bridge).isEmpty())
    }

    private fun resource(name: String): String =
        requireNotNull(javaClass.getResourceAsStream("/$name")).bufferedReader().use { it.readText() }

    private fun parse(entries: List<JsonElement>): DoorAgyAsk =
        DoorAgyRequestParser.parse(buildJsonObject { put("messages", JsonArray(entries)) }, "gem-4-neon")

    private fun message(role: String, content: JsonElement) = buildJsonObject {
        put("role", role)
        put("content", content)
    }

    // Each row starts with a role. Its remaining letters describe the ordered blocks. Uppercase marks a final LF.
    private fun row(shape: String, index: Int): JsonObject {
        val role = when (shape.first()) {
            'u' -> "user"
            'a' -> "assistant"
            's' -> "system"
            else -> error("unknown role")
        }
        val content = shape.drop(1)
        if (content == "s") return message(role, JsonPrimitive("  line $index  "))
        return message(role, JsonArray(content.mapIndexed { n, kind -> block(kind, index, n) }))
    }

    private fun block(kind: Char, index: Int, number: Int): JsonObject {
        val marker = "row-$index-$number"
        val text = when (kind.lowercaseChar()) {
            'i' -> return buildJsonObject {
                put("type", "tool_use")
                put("id", "toolu_$marker")
                put("name", "marker")
                put("input", JsonObject(emptyMap()))
            }
            'o' -> return buildJsonObject {
                put("type", "tool_result")
                put("tool_use_id", "toolu_row-${index - 1}-$number")
                put("content", "result-$marker")
            }
            'h' -> return buildJsonObject {
                put("type", "thinking")
                put("thinking", marker)
            }
            else -> textOf(kind.lowercaseChar(), marker)
        }
        return DoorToolRpc.text(if (kind.isUpperCase()) "$text\n" else text)
    }

    private fun textOf(kind: Char, marker: String): String =
        when (kind) {
            'r' -> "<system-reminder>report $marker</system-reminder>"
            'c' -> "This session is being continued from a previous conversation that ran out of context. $marker"
            '!' -> "[This turn ended before it finished.]\n"
            '~' -> "[Request interrupted by user]\n"
            't' -> "  $marker  "
            else -> error("unknown block")
        }
}
