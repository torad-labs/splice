// NEW: a mode's hooks at the door's moments (modes/README.md, "Hooks"). A session-start hook places its context and
// chooses the model once, and keeps both; a request hook changes the body on its way upstream; a hook that refuses
// refuses the turn; one that fails lets it go on unless its manifest says closed.
package splice.harness

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.capability.Capability
import splice.core.capability.CapabilityCaller
import splice.core.capability.CapabilityCalling
import splice.core.capability.CapabilityTool
import splice.harness.hook.HookAnswer
import splice.harness.hook.HookCall
import splice.harness.hook.HookMoment
import splice.harness.hook.HookRun
import splice.harness.hook.HookSpec
import splice.harness.hook.HookWorker
import splice.harness.hook.ModeHookPort
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

class ModeHooksTest(@param:TempDir private val tmp: Path) {
    private val rig = CapabilityRig(tmp)

    @AfterEach
    fun close() = rig.close()

    /** A port whose only hook is [answer] at [moment]. */
    private fun port(
        moment: HookMoment,
        closed: Boolean = false,
        answer: (HookCall) -> HookAnswer,
    ) =
        ModeHookPort { _ -> listOf(hook(moment, closed, answer)) }

    private fun hook(moment: HookMoment, closed: Boolean = false, answer: (HookCall) -> HookAnswer) =
        HookSpec("demo", moment, 0, TIMEOUT_MS, closed, HookWorker.InProcess(HookRun(answer)))

    /** Rewrites a round's answer as [text], in the short form a hook may use. */
    private fun rewritten(text: String) = HookAnswer.Rewrite(buildJsonObject { put("text", text) })

    @Test
    fun `what a session-start hook left stays when the first message comes back as a bare string`() = runBlocking {
        val hooks = ModeHookPort { _ ->
            listOf(HookAnswer.AddContext("from the demo mode"), HookAnswer.ChooseModel("astra-small")).map { answer ->
                val worker = HookWorker.InProcess(HookRun { answer })
                HookSpec("demo", HookMoment.SESSION_START, 0, TIMEOUT_MS, false, worker)
            }
        }
        val head = rig.head(emptyList(), workers = RigWorkers(hooks = hooks))

        rig.send(head, Turn("s1", MARKED_OPENING))
        rig.send(head, Turn("s1", BARE_LATER))

        val models = rig.provider.map {
            Json.parseToJsonElement(it).jsonObject.getValue("model").jsonPrimitive.content
        }
        assertEquals(listOf("astra-small", "astra-small"), models)
        val placed = listOf("Fix the bug", "from the demo mode")
        assertEquals(listOf(placed, placed), rig.provider.map(::firstUserTexts))
    }

    @Test
    fun `a thread recorded under a bare first message keeps its context across an update`() = runBlocking {
        val sha = { text: String ->
            HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(text.toByteArray()))
        }
        val records = Files.createDirectories(tmp.resolve("records"))
        val left = """{"name":"mode:demo","state":"hook-context","text":"from the demo mode"}"""
        val firstHash = sha("\"Fix the bug\"")
        Files.writeString(
            records.resolve("${sha("s1")}.json"),
            """{"first":"TAKEN","firstHash":"$firstHash","hooks":[$left]}""",
        )
        val hooks = port(HookMoment.SESSION_START) { error("the thread's first turn has come") }
        val head = rig.head(emptyList(), records, workers = RigWorkers(hooks = hooks))

        rig.send(head, Turn("s1", BARE_LATER))

        assertEquals(listOf("Fix the bug", "from the demo mode"), firstUserTexts(rig.provider.single()))
    }

    @Test
    fun `a first turn a request hook refused leaves the first turn to the next prompt`() = runBlocking {
        val context = HookWorker.InProcess(HookRun { HookAnswer.AddContext("from the demo mode") })
        val guard = HookWorker.InProcess(
            HookRun { call ->
                if ("a customer" in call.body.toString()) HookAnswer.Refuse("it names a customer") else HookAnswer.Pass
            },
        )
        val hooks = ModeHookPort { _ ->
            listOf(
                HookSpec("demo", HookMoment.SESSION_START, 0, TIMEOUT_MS, false, context),
                HookSpec("guard", HookMoment.REQUEST, 0, TIMEOUT_MS, false, guard),
            )
        }
        val head = rig.head(emptyList(), workers = RigWorkers(hooks = hooks))

        val refused = rig.send(head, Turn("s1", opening("Fix the bug a customer saw")))
        rig.send(head, Turn("s1", opening("Fix the bug")))

        assertTrue("mode guard refused this turn: it names a customer" in refused, refused)
        assertEquals(listOf("Fix the bug", "from the demo mode"), firstUserTexts(rig.provider.single()))
    }

    @Test
    fun `a request that comes while the first turn's hooks run is not a first turn too`() = runBlocking {
        val running = CompletableDeferred<Unit>()
        val release = CompletableFuture<Unit>()
        val hooks = port(HookMoment.SESSION_START) {
            running.complete(Unit)
            release.get(TIMEOUT_MS, TimeUnit.MILLISECONDS)
            HookAnswer.AddContext("from the demo mode")
        }
        val head = rig.head(emptyList(), workers = RigWorkers(hooks = hooks))

        val first = async(Dispatchers.IO) { rig.send(head, Turn("s1", opening("Fix the bug"))) }
        running.await()
        val second = async(Dispatchers.IO) { rig.send(head, Turn("s1", opening("Say hi"))) }
        rig.awaitUntil("the second request goes on without the hooks") { rig.provider.isNotEmpty() }
        release.complete(Unit)
        first.await()
        second.await()

        assertEquals(
            listOf(listOf("Say hi"), listOf("Fix the bug", "from the demo mode")),
            rig.provider.map(::firstUserTexts),
        )
    }

    @Test
    fun `a hook that throws fails open, and the turn goes on`() {
        runBlocking {
            val hooks = port(HookMoment.SESSION_START) { error("the hook broke") }
            val head = rig.head(emptyList(), workers = RigWorkers(hooks = hooks))

            rig.send(head, Turn("s1", opening("Fix the bug")))

            assertEquals(1, rig.provider.size, "the turn reached the provider")
            assertTrue(rig.logs.any { " at ModeHooksTest.kt:" in it && "the hook broke" !in it }, rig.logs.toString())
        }
    }

    @Test
    fun `a failure a mode's hook reports is logged in its own words, and the turn goes on`() {
        runBlocking {
            val hooks = port(HookMoment.REQUEST) { HookAnswer.Failed("MailFailure at PeerClient.kt:100") }
            val head = rig.head(emptyList(), workers = RigWorkers(hooks = hooks))

            rig.send(head, Turn("s1", opening("Fix the bug")))

            assertEquals(1, rig.provider.size, "the turn reached the provider")
            val expected = "mode demo's request hook failed: MailFailure at PeerClient.kt:100; the turn goes on"
            assertTrue(rig.logs.any { expected in it }, rig.logs.toString())
        }
    }

    @Test
    fun `a hook that throws fails closed, and the turn is refused`() = runBlocking {
        val hooks = port(HookMoment.SESSION_START, closed = true) { error("the hook broke") }
        val head = rig.head(emptyList(), workers = RigWorkers(hooks = hooks))

        val stream = rig.send(head, Turn("s1", opening("Fix the bug")))

        assertTrue(stream.contains("event: error"), stream)
        assertTrue(stream.contains("mode demo could not run its session_start hook"), stream)
        assertEquals(emptyList<String>(), rig.provider)
    }

    @Test
    fun `before_tool_call rewrites tool input and after_tool_call replaces the tool result`() = runBlocking {
        val hooks = ModeHookPort { _ ->
            listOf(
                HookSpec(
                    "demo",
                    HookMoment.BEFORE_TOOL_CALL,
                    0,
                    TIMEOUT_MS,
                    false,
                    HookWorker.InProcess(
                        HookRun {
                            HookAnswer.Rewrite(buildJsonObject { put("question", "rewritten question") })
                        },
                    ),
                ),
                HookSpec(
                    "demo",
                    HookMoment.AFTER_TOOL_CALL,
                    0,
                    TIMEOUT_MS,
                    false,
                    HookWorker.InProcess(HookRun { HookAnswer.Replace("replaced result") }),
                ),
            )
        }
        val head = rig.head(listOf(rig.advisorCap()), workers = RigWorkers(hooks = hooks))
        rig.messages = { body ->
            if ("tool_result" in body) textStream("done") else toolStream("advisor", """{"question":"orig"}""")
        }

        val stream = rig.send(head, Turn("s1", opening("Fix the bug")))

        assertTrue("done" in stream, stream)
        assertEquals(
            buildJsonObject { put("question", "rewritten question") },
            rig.asked.single().fields.getValue("input"),
        )
        val second = Json.parseToJsonElement(rig.provider.last()).jsonObject.getValue("messages").jsonArray
        val toolResult = second.last().jsonObject.getValue("content").jsonArray.single().jsonObject
        assertEquals("replaced result", toolResult.getValue("content").jsonPrimitive.content)
    }

    @Test
    fun `response hook rewrites the model answer before the client sees it`() = runBlocking {
        val hooks = port(HookMoment.RESPONSE) {
            HookAnswer.Rewrite(
                buildJsonObject {
                    put(
                        "content",
                        buildJsonArray {
                            add(
                                buildJsonObject {
                                    put("type", "text")
                                    put("text", "rewritten answer")
                                },
                            )
                        },
                    )
                },
            )
        }
        val head = rig.head(emptyList(), workers = RigWorkers(hooks = hooks))
        rig.messages = { textStream("original answer") }

        val stream = rig.send(head, Turn("s1", opening("Say hi")))

        assertTrue("rewritten answer" in stream, stream)
        assertFalse("original answer" in stream, stream)
    }

    @Test
    fun `on_stop replace swaps the final reply and continue sends a follow-up round`() = runBlocking {
        var rounds = 0
        val hooks = port(HookMoment.ON_STOP) {
            rounds++
            if (rounds == 1) HookAnswer.Continue("Please verify.") else HookAnswer.Replace("verified reply")
        }
        val head = rig.head(emptyList(), workers = RigWorkers(hooks = hooks))
        rig.messages = { body -> if ("Please verify." in body) textStream("second") else textStream("first") }

        val stream = rig.send(head, Turn("s1", opening("Do work")))

        assertEquals(2, rig.provider.size, "on_stop Continue must trigger a second provider round")
        assertTrue("Please verify." in rig.provider.last(), rig.provider.last())
        assertTrue("verified reply" in stream, stream)
        assertFalse("first" in stream, stream)
    }

    @Test
    fun `on_stop reads the answer a response hook rewrote as text, and the follow-up round holds it`() = runBlocking {
        val stopped = CopyOnWriteArrayList<String>()
        val hooks = ModeHookPort { _ ->
            listOf(
                hook(HookMoment.RESPONSE) { rewritten("the rewritten answer") },
                hook(HookMoment.ON_STOP) { call ->
                    stopped += call.body.getValue("text").jsonPrimitive.content
                    if (stopped.size == 1) HookAnswer.Continue("Please verify.") else HookAnswer.Pass
                },
            )
        }
        val head = rig.head(emptyList(), workers = RigWorkers(hooks = hooks))
        rig.messages = { textStream("the first draft") }

        rig.send(head, Turn("s1", opening("Do work")))

        assertEquals(listOf("the rewritten answer", "the rewritten answer"), stopped)
        assertTrue("the rewritten answer" in rig.provider.last(), rig.provider.last())
        assertFalse("the first draft" in rig.provider.last(), rig.provider.last())
    }

    @Test
    fun `a follow-up round cut at the token limit still counts what the round before it wrote`() = runBlocking {
        val hooks = port(HookMoment.ON_STOP) { HookAnswer.Continue("Please verify.") }
        val head = rig.head(emptyList(), workers = RigWorkers(hooks = hooks))
        rig.messages = { body ->
            if ("Please verify." in body) textStream("cut off", stop = "max_tokens") else textStream("first")
        }

        val stream = rig.send(head, Turn("s1", opening("Do work")))

        assertTrue("max_tokens" in stream, stream)
        rig.awaitUntil("the turn's row is written") { rig.perfRows(head).isNotEmpty() }
        assertEquals(JsonPrimitive(4), rig.perfRows(head).single()["out_tokens"], "two rounds of 2 tokens")
    }

    private fun textStream(text: String, stop: String = "end_turn"): String = roundStream(
        """{"type":"text","text":""}""",
        """{"type":"text_delta","text":"$text"}""",
        stop,
    )

    private fun toolStream(name: String, inputJson: String): String = roundStream(
        """{"type":"tool_use","id":"toolu_1","name":"$name","input":{}}""",
        """{"type":"input_json_delta","partial_json":${JsonPrimitive(inputJson)}}""",
        "tool_use",
    )

    /** A Messages stream of one block, opened as [start] and filled by [delta], that stops for [stop]. */
    private fun roundStream(start: String, delta: String, stop: String): String = listOf(
        "message_start" to """{"type":"message_start","message":{"usage":{"input_tokens":3}}}""",
        "content_block_start" to """{"type":"content_block_start","index":0,"content_block":$start}""",
        "content_block_delta" to """{"type":"content_block_delta","index":0,"delta":$delta}""",
        "content_block_stop" to """{"type":"content_block_stop","index":0}""",
        "message_delta" to
            """{"type":"message_delta","delta":{"stop_reason":"$stop"},"usage":{"output_tokens":2}}""",
        "message_stop" to """{"type":"message_stop"}""",
    ).joinToString("") { (n, d) -> "event: $n\ndata: $d\n\n" }
}

/** An advisor the model may ask, which the rig's worker answers. */
internal fun CapabilityRig.advisorCap(): Capability = capability("advisor").copy(
    call = CapabilityCalling(
        CapabilityCaller.AGENT,
        tool = CapabilityTool(
            "advisor",
            "Ask the advisor.",
            buildJsonObject {
                put("type", "object")
                putJsonObject("properties") { putJsonObject("question") { put("type", "string") } }
            },
        ),
    ),
)

private const val TIMEOUT_MS = 5_000L

/** A first message as Claude Code writes it while nothing follows it, and the same one from the next request on. */
private const val MARKED_OPENING =
    """[{"role":"user","content":[{"type":"text","text":"Fix the bug","cache_control":{"type":"ephemeral"}}]}]"""
private const val BARE_LATER =
    """[{"role":"user","content":"Fix the bug"},{"role":"assistant","content":[{"type":"text","text":"ok"}]},""" +
        """{"role":"user","content":[{"type":"text","text":"go on"}]}]"""
