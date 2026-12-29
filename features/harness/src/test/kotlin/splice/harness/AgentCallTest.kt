// The model calls a capability itself, through a tool the client never sees (docs/specs/harness.md, decision 12). Each
// test drives turns through a head whose provider answers with the model's call, and reads what the client's stream
// carried, what the worker was asked and what the provider was sent.
package splice.harness

import io.ktor.client.statement.bodyAsText
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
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
import kotlinx.serialization.json.putJsonObject
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import splice.core.capability.Capability
import splice.core.capability.CapabilityCaller
import splice.core.capability.CapabilityCalling
import splice.core.capability.CapabilityTool
import splice.core.turn.GATHERS_FOR_HEADER
import splice.core.turn.ToolSurfacePolicy
import splice.harness.agent.AgentOffer
import splice.harness.agent.AgentOfferedTool
import splice.harness.agent.AgentSession
import splice.harness.agent.AgentToolAnswer
import splice.harness.agent.AgentToolPort
import splice.head.scripted.SessionPolicy
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.APPEND
import java.nio.file.StandardOpenOption.CREATE
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class AgentCallTest(@param:TempDir private val tmp: Path) {
    private val rig = CapabilityRig(tmp)

    @AfterEach
    fun close() = rig.close()

    private fun advisor(): Capability = rig.capability("advisor").copy(
        call = CapabilityCalling(
            CapabilityCaller.AGENT,
            tool = CapabilityTool(TOOL, "Ask the advisor about a plan.", INPUT),
        ),
    )

    /** The provider asks the advisor first, then answers once the request carries the call's result. */
    private fun model() {
        rig.messages = { body -> if (TOOL_RESULT in body) stream(text(ANSWER)) else stream(text(ASKING), call()) }
    }

    @Test
    fun `the tool is offered after the client's tools, the same bytes every time, and only on a request with tools`() =
        runBlocking {
            val head = rig.head(listOf(advisor()))

            rig.send(head, Turn("s1", opening("Fix the bug")))
            rig.send(head, Turn("s2", opening("Fix the bug")))
            rig.send(head, Turn("s3", opening("Fix the bug"), tools = false))

            val (one, two, three) = rig.provider.map { Json.parseToJsonElement(it).jsonObject["tools"] }
            val names = one!!.jsonArray.map { it.jsonObject.getValue("name").jsonPrimitive.content }
            assertEquals(listOf("Read", TOOL), names)
            assertEquals(OFFERED, one.jsonArray.last())
            assertEquals(one, two)
            assertEquals(null, three, "a request without tools is sent as the client built it")
        }

    @Test
    fun `a Context Getter's own request carries the client's tools and never the capability's`() = runBlocking {
        val head = rig.head(listOf(advisor()))

        rig.send(head, Turn("gatherer", opening("Explore")), headers = mapOf(GATHERS_FOR_HEADER to "s1"))

        val tools = Json.parseToJsonElement(rig.provider.single()).jsonObject.getValue("tools").jsonArray
        assertEquals(listOf("Read"), tools.map { it.jsonObject.getValue("name").jsonPrimitive.content })
    }

    @Test
    fun `a disallowed advisor is neither offered nor dispatched even if the provider calls it`() = runBlocking {
        val policy = SessionPolicy("s1", ToolSurfacePolicy(denyTools = listOf(TOOL)))
        val head = rig.head(listOf(advisor()), workers = RigWorkers(policyResolver = policy))
        model()

        val stream = rig.send(head, Turn("s1", opening("Fix the bug")))

        assertTrue("invalid_request_error" in stream, stream)
        assertFalse(CALL_ID in stream, stream)
        assertFalse(TOOL in rig.provider.first(), rig.provider.first())
        assertTrue(rig.asked.isEmpty(), "a denied tool sent data to its worker")
    }

    @Test
    fun `the call is answered while the turn is held, and the client gets one message without it`() = runBlocking {
        val head = rig.head(listOf(advisor()))
        model()

        val stream = rig.send(head, Turn("s1", opening("Fix the bug")))

        assertFalse(TOOL in stream, stream)
        assertEquals(1, Regex("event: message_start").findAll(stream).count(), stream)
        assertEquals(1, Regex("event: message_stop").findAll(stream).count(), stream)
        assertTrue(ASKING in stream && ANSWER in stream, stream)
        assertTrue("\"stop_reason\":\"end_turn\"" in stream, stream)

        val asked = rig.asked.single()
        assertEquals(QUESTION, asked.fields.getValue("input"))
        val (first, second) = rig.provider.map { Json.parseToJsonElement(it).jsonObject.getValue("messages").jsonArray }
        assertEquals(first.size + 2, second.size)
        assertEquals(first, JsonArray(second.take(first.size)))
        val result = second.last().jsonObject.getValue("content").jsonArray.single().jsonObject
        assertEquals(CALL_ID, result.getValue("tool_use_id").jsonPrimitive.content)
        assertEquals("advisor found src/main.ts:10-42.", result.getValue("content").jsonPrimitive.content)
    }

    @Test
    fun `a request tool cannot replace a capability handler or reappear after withdrawal`() = runBlocking {
        var granted = true
        val port = object : AgentToolPort {
            override suspend fun offer(session: AgentSession): AgentOffer {
                if (!granted) return AgentOffer()
                return AgentOffer(
                    listOf(TOOL, "local_only").map { AgentOfferedTool(it, "Local", INPUT, it, requestScoped = true) },
                )
            }

            override suspend fun answer(tool: String, input: JsonObject, session: AgentSession) =
                AgentToolAnswer("wrong owner", error = false)
        }
        val head = rig.head(listOf(advisor()), workers = RigWorkers(tools = port))
        model()
        rig.send(head, Turn("s1", opening("Fix the bug")))
        assertTrue("local_only" in rig.provider.first())
        assertTrue("advisor found src/main.ts:10-42." in rig.provider.last())
        granted = false
        rig.messages = { null }
        val held = """[{"role":"user","content":[{"type":"text","text":"Fix the bug"}]},""" +
            """{"role":"assistant","content":[{"type":"text","text":"$ASKING"},{"type":"text","text":"$ANSWER"}]},""" +
            """{"role":"user","content":[{"type":"text","text":"go on"}]}]"""
        rig.send(head, Turn("s1", held))
        val sent = Json.parseToJsonElement(rig.provider.last()).jsonObject
        assertTrue(CALL_ID in sent.getValue("messages").toString())
        assertFalse("local_only" in sent.getValue("tools").toString())
    }

    @Test
    fun `a client that brings its own tool of a kept call's name gets the model's calls of it`() = runBlocking {
        val head = rig.head(listOf(advisor()))
        model()
        rig.send(head, Turn("s1", opening("Fix the bug")))
        rig.messages = { stream(call("toolu_own")) }

        val copy = """{"role":"assistant","content":[${text(ASKING).block},${text(ANSWER).block}]}"""
        val held = opening("Fix the bug").dropLast(1) + ",$copy,$GO_ON]"
        val stream = rig.send(head, Turn("s1", held, toolNames = listOf("Read", TOOL)))

        assertTrue("toolu_own" in stream, stream)
        assertEquals(listOf("s1"), rig.asked.map { it.session }, "the worker answered the client's own tool")
        assertTrue(CALL_ID in rig.provider.last(), "the answered call goes back: ${rig.provider.last()}")
    }

    @Test
    fun `a port that offers only guidance still has it placed`() = runBlocking {
        val port = object : AgentToolPort {
            override suspend fun offer(session: AgentSession) = AgentOffer(prompts = listOf("Follow the house style."))

            override suspend fun answer(tool: String, input: JsonObject, session: AgentSession) =
                AgentToolAnswer("no such tool", error = true)
        }
        val head = rig.head(emptyList(), workers = RigWorkers(tools = port))

        rig.send(head, Turn("s1", opening("Fix the bug")))

        val sent = Json.parseToJsonElement(rig.provider.single()).jsonObject
        assertTrue("Follow the house style." in sent["system"].toString(), sent.toString())
    }

    @Test
    fun `a turn that fails after an answered call still counts what the call's round wrote`() = runBlocking {
        val head = rig.head(listOf(advisor()))
        val failed = """{"type":"error","error":{"type":"invalid_request_error","message":"no"}}"""
        rig.messages = { body ->
            if (TOOL_RESULT in body) "event: error\ndata: $failed\n\n" else stream(text(ASKING), call())
        }

        val reply = rig.send(head, Turn("s1", opening("Fix the bug")))

        assertTrue("event: error" in reply, reply)
        rig.awaitUntil("the turn's row is written") { rig.perfRows(head).isNotEmpty() }
        assertEquals(JsonPrimitive(2), rig.perfRows(head).single()["out_tokens"], "the first round wrote 2 tokens")
    }

    @Test
    fun `two messages that both read as the answer get neither of them its calls back`() = runBlocking {
        val head = rig.head(listOf(advisor()))
        model()
        rig.send(head, Turn("s1", opening("Fix the bug")))
        rig.messages = { null }

        val copy = """{"role":"assistant","content":[${text(ASKING).block},${text(ANSWER).block}]}"""
        rig.send(head, Turn("s1", opening("Fix the bug").dropLast(1) + ",$copy,$GO_ON,$copy,$GO_ON]"))

        assertFalse(CALL_ID in rig.provider.last(), rig.provider.last())
    }

    @Test
    fun `a session's kept calls survive a daemon that could not read them`() = runBlocking {
        rig.head(listOf(advisor())).also { model() }.let { rig.send(it, Turn("s1", opening("Fix the bug"))) }
        val record = Files.list(tmp.resolve("records/agent-calls")).use { all ->
            all.filter { it.toString().endsWith(".json") }.toList().single()
        }
        Files.setPosixFilePermissions(record, PosixFilePermissions.fromString("-w-------"))
        rig.messages = { body ->
            if (TOOL_RESULT in body) stream(text("Another answer.")) else stream(call("toolu_second"))
        }
        rig.send(rig.head(listOf(advisor())), Turn("s1", opening("Add a flag")))
        Files.setPosixFilePermissions(record, PosixFilePermissions.fromString("rw-------"))

        rig.messages = { null }
        val copy = """{"role":"assistant","content":[${text(ASKING).block},${text(ANSWER).block}]}"""
        rig.send(rig.head(listOf(advisor())), Turn("s1", opening("Fix the bug").dropLast(1) + ",$copy,$GO_ON]"))

        assertTrue(CALL_ID in rig.provider.last(), rig.provider.last())
    }

    @Test
    fun `a worker that fails gives the model a result saying so, and the turn goes on`() = runBlocking {
        val head = rig.head(listOf(advisor()))
        model()
        rig.reply = { WorkerReply(emptyList(), status = 500) }

        val stream = rig.send(head, Turn("s1", opening("Fix the bug")))

        assertTrue(ANSWER in stream, stream)
        val said = Json.parseToJsonElement(rig.provider.last()).jsonObject.getValue("messages").jsonArray.last()
            .jsonObject.getValue("content").jsonArray.single().jsonObject
        assertTrue("failed" in said.getValue("content").jsonPrimitive.content, said.toString())
        assertTrue("500" in said.getValue("content").jsonPrimitive.content, said.toString())
        assertEquals(JsonPrimitive(true), said["is_error"])
    }

    @Test
    fun `a call cut at the token limit is not put back, since nothing answered it`() = runBlocking {
        val head = rig.head(listOf(advisor()))
        rig.messages = { body ->
            if (TOOL_RESULT in body) {
                stream(text(ANSWER), thinking(), call("toolu_02cut"), stop = "max_tokens")
            } else {
                stream(text(ASKING), call())
            }
        }
        rig.send(head, Turn("s1", opening("Fix the bug")))
        val made = rig.lastMessages()
        rig.messages = { null }

        val copy = """{"role":"assistant","content":[${text(ASKING).block},${text(ANSWER).block}]}"""
        rig.send(head, Turn("s1", opening("Fix the bug").dropLast(1) + ",$copy,$GO_ON]"))

        val sent = rig.lastMessages()
        assertEquals(made, sent.take(made.size), "the answered call and its result are put back")
        val answer = """{"role":"assistant","content":[${text(ANSWER).block}]}"""
        val after = listOf(answer, GO_ON).map { Json.parseToJsonElement(it) }
        assertEquals(after, sent.drop(made.size), "the cut call is left out")
    }

    @Test
    fun `a call beside the client's reaches the client as its calls only, and its result goes beside theirs`() =
        runBlocking {
            val head = rig.head(listOf(advisor()))
            rig.messages = { body ->
                if (TOOL_RESULT in body) stream(text(ANSWER)) else stream(text(ASKING), call(), read())
            }

            val stream = rig.send(head, Turn("s1", opening("Fix the bug")))

            assertFalse(TOOL in stream, stream)
            assertTrue(READ_ID in stream && "\"stop_reason\":\"tool_use\"" in stream, stream)
            val made = Json.parseToJsonElement(rig.provider.single()).jsonObject.getValue("messages").jsonArray
            val held = made.toString().dropLast(1) +
                """,{"role":"assistant","content":[{"type":"text","text":"$ASKING"},""" +
                """{"type":"tool_use","id":"$READ_ID","name":"Read","input":{"path":"src/main.ts"}}]},""" +
                """{"role":"user","content":[{"type":"tool_result","tool_use_id":"$READ_ID","content":"fn main"}]}]"""
            rig.send(head, Turn("s1", held))

            val sent = Json.parseToJsonElement(rig.provider.last()).jsonObject.getValue("messages").jsonArray
            val calls = sent[sent.size - 2].jsonObject.getValue("content").jsonArray
                .filter { it.jsonObject["type"] == JsonPrimitive("tool_use") }.map { it.jsonObject.getValue("id") }
            assertEquals(listOf(JsonPrimitive(CALL_ID), JsonPrimitive(READ_ID)), calls, "the model's message, whole")
            val results = sent.last().jsonObject.getValue("content").jsonArray.map { it.jsonObject }
            assertEquals(listOf(CALL_ID, READ_ID), results.map { it.getValue("tool_use_id").jsonPrimitive.content })
            assertEquals("advisor found src/main.ts:10-42.", results.first().getValue("content").jsonPrimitive.content)
        }

    @Test
    fun `a client that leaves the thinking out of its copy still gets the result beside its own`() = runBlocking {
        val head = rig.head(listOf(advisor()))
        rig.messages = { body ->
            if (TOOL_RESULT in body) stream(text(ANSWER)) else stream(thinking(), text(ASKING), call(), read())
        }
        rig.send(head, Turn("s1", opening("Fix the bug")))

        // Claude Code's Haiku sessions: no thinking block, and the input written with a default it added
        rig.send(head, Turn("s1", besideHeld()))

        val (calls, results) = rig.lastMessages().takeLast(2).map { it.getValue("content").jsonArray.map(::block) }
        assertEquals(listOf("text", "tool_use", "tool_use"), calls.map { it.string("type") })
        assertEquals(listOf(CALL_ID, READ_ID), results.map { it.string("tool_use_id") })
        assertEquals("advisor found src/main.ts:10-42.", results.first().string("content"))
    }

    // GOOD TEST: it caught a real mistake (Nov 28 to Dec 28, 2026).
    @Test
    fun `a call answered alone goes back to a client that left the thinking out, unless two messages could be it`() =
        runBlocking {
            val head = rig.head(listOf(advisor()))
            rig.messages = { body ->
                if (TOOL_RESULT in body) stream(thinking(), text(ANSWER)) else stream(thinking(), call())
            }
            rig.send(head, Turn("s1", opening("Fix the bug")))
            rig.messages = { null }
            val answered = """{"role":"assistant","content":[{"type":"text","text":"$ANSWER"}]}"""
            val once = opening("Fix the bug").dropLast(1) + ",$answered,$GO_ON"

            rig.send(head, Turn("s1", "$once]"))
            val sent = rig.lastMessages()
            assertEquals(listOf("user", "assistant", "user", "assistant", "user"), sent.map { it.string("role") })
            assertTrue(CALL_ID in sent[2].toString(), sent.toString())
            assertFalse("signature" in sent.toString(), sent.toString())

            rig.send(head, Turn("s1", "$once,$answered,$GO_ON]"))
            assertFalse(CALL_ID in rig.provider.last(), rig.provider.last())
        }

    // GOOD TEST: it caught a real mistake (Nov 28 to Dec 28, 2026).
    @Test
    fun `a result already under way arrives on a request that is offered no tool`() = runBlocking {
        var offers = 1
        val port = object : AgentToolPort {
            override suspend fun offer(session: AgentSession): AgentOffer = if (offers-- > 0) {
                AgentOffer(listOf(AgentOfferedTool(TOOL, "Local", INPUT, TOOL, requestScoped = true)))
            } else {
                AgentOffer()
            }

            override suspend fun answer(tool: String, input: JsonObject, session: AgentSession) =
                AgentToolAnswer("the project's answer", error = false)
        }
        val head = rig.head(emptyList(), workers = RigWorkers(tools = port))
        rig.messages = { body -> if (TOOL_RESULT in body) stream(text(ANSWER)) else stream(call(), read()) }
        rig.send(head, Turn("s1", opening("Fix the bug")))

        rig.send(head, Turn("s1", besideHeld()))

        val results = rig.lastMessages().last().getValue("content").jsonArray.map(::block)
        assertEquals(listOf(CALL_ID, READ_ID), results.map { it.string("tool_use_id") })
        assertEquals("the project's answer", results.first().string("content"))
    }

    @Test
    fun `an empty follow-up cannot replay a hidden tool that already changed something`() = runBlocking {
        val port = SlowTool()
        val old = rig.head(emptyList(), workers = RigWorkers(tools = port))
        rig.messages = { body -> if (TOOL_RESULT in body) stream(stop = "") else stream(call()) }
        val first = async(Dispatchers.IO) { rig.send(old, Turn("s1", opening("Fix the bug"))) }
        withTimeout(FINISH_MS) { port.started.await() }
        old.retire()
        port.release.complete(Unit)

        val reply = first.await()
        assertTrue("invalid_request_error" in reply && "no answer after a tool call" in reply, reply)
        assertEquals(listOf("s1"), Files.readAllLines(tmp.resolve("mode-effects")))
    }

    @Test
    fun `the non-stream client and its waiting duplicate get the same non-retryable deadline error`() = runBlocking {
        val port = SlowTool(acceptsNew = false)
        val old = rig.head(emptyList(), workers = RigWorkers(tools = port))
        model()
        val request = Turn("s1", opening("Fix the bug"), stream = false)
        val first = async(Dispatchers.IO) { rig.response(old, request) }
        withTimeout(FINISH_MS) { port.started.await() }
        val follower = async(Dispatchers.IO) { rig.response(old, request) }
        rig.awaitUntil("the second client follows the first") {
            rig.logs.any { "collect non-stream retry matches" in it }
        }
        old.retire()
        withTimeout(FINISH_MS) { old.finish(1) }

        for (response in listOf(first.await(), follower.await())) {
            val body = response.bodyAsText()
            assertEquals(400, response.status.value, body)
            assertTrue("invalid_request_error" in body && "handover deadline" in body, body)
        }
        assertEquals(listOf("s1"), Files.readAllLines(tmp.resolve("mode-effects")))
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `a mode call in progress finishes across handover even without support for new calls`(
        acceptsNew: Boolean,
    ) = runBlocking {
        val port = SlowTool(acceptsNew)
        val old = rig.head(emptyList(), workers = RigWorkers(tools = port))
        rig.messages = { body ->
            when {
                "toolu_later" in body -> stream(text(ANSWER))
                TOOL_RESULT in body -> stream(call("toolu_later"))
                else -> stream(call())
            }
        }
        val first = async(Dispatchers.IO) { rig.send(old, Turn("s1", opening("Fix the bug"))) }
        withTimeout(FINISH_MS) { port.started.await() }
        old.retire()
        val finishing = async(start = CoroutineStart.UNDISPATCHED) { old.finish(FINISH_MS) }
        port.release.complete(Unit)

        val reply = first.await()
        finishing.await()
        assertTrue(ANSWER in reply, reply)
        val results = rig.lastMessages().flatMap { it.getValue("content").jsonArray }
            .map(::block).filter { it.string("type") == "tool_result" }
        assertEquals("the project's answer", results.first().string("content"))
        assertEquals(acceptsNew, results.last().string("content") == "the project's answer", results.toString())
        val expected = if (acceptsNew) listOf("s1", "s1") else listOf("s1")
        assertEquals(expected, Files.readAllLines(tmp.resolve("mode-effects")))
    }

    @Test
    fun `the handover deadline seals a tool turn while its synchronous handler still blocks`() = runBlocking {
        val unblock = CompletableFuture<Unit>()
        val port = SlowTool(acceptsNew = false, block = unblock)
        val old = rig.head(emptyList(), workers = RigWorkers(tools = port))
        model()
        val first = async(Dispatchers.IO) { rig.send(old, Turn("s1", opening("Fix the bug"))) }
        withTimeout(FINISH_MS) { port.started.await() }
        val reply = try {
            old.retire()
            withTimeout(5_000) {
                old.finish(1)
                first.await()
            }
        } finally {
            unblock.complete(Unit)
        }
        assertTrue("invalid_request_error" in reply && "handover deadline" in reply, reply)
        assertTrue("may have made changes" in reply, reply)
        assertFalse("overloaded_error" in reply || "message_stop" in reply, reply)
        assertFalse(rig.provider.any { TOOL_RESULT in it }, rig.provider.toString())
        assertEquals(listOf("s1"), Files.readAllLines(tmp.resolve("mode-effects")))
    }

    @Test
    fun `an explicit head stop ends a held call and tells the model its effects are uncertain`() = runBlocking {
        val port = SlowTool(acceptsNew = true)
        val head = rig.head(emptyList(), workers = RigWorkers(tools = port))
        model()
        val turn = async(Dispatchers.IO) { rig.send(head, Turn("s1", opening("Fix the bug"))) }
        withTimeout(FINISH_MS) { port.started.await() }
        withTimeout(FINISH_MS) { head.stop() }

        val reply = turn.await()
        assertTrue(ANSWER in reply, reply)
        val result = rig.lastMessages().last().getValue("content").jsonArray.single().jsonObject
        assertEquals(JsonPrimitive(true), result["is_error"])
        assertTrue("head stopped waiting" in result.string("content"), result.toString())
        assertTrue("may have taken effect" in result.string("content"), result.toString())
    }

    @Test
    fun `identical client calls in two sessions keep separate pending results through retirement`() = runBlocking {
        val slow = SlowTool()
        val port = object : AgentToolPort by slow {
            override suspend fun answer(tool: String, input: JsonObject, session: AgentSession) =
                if (session.id == "s1") slow.answer(tool, input, session) else AgentToolAnswer("unrelated", false)
        }
        val old = rig.head(emptyList(), workers = RigWorkers(tools = port))
        rig.messages = { body -> if (TOOL_RESULT in body) stream(text(ANSWER)) else stream(call(), read()) }
        rig.send(old, Turn("s1", opening("Fix the bug")))
        rig.send(old, Turn("s2", opening("Fix the bug")))
        val following = async(Dispatchers.IO) { rig.send(old, Turn("s1", besideHeld())) }
        try {
            rig.awaitUntil("the first session waits on its own tool") {
                following.isCompleted || old.heldSayings.now().any { it.session == "s1" }
            }
            old.retire()
        } finally {
            slow.release.complete(Unit)
        }
        assertTrue(ANSWER in following.await())
        old.finish(FINISH_MS)
        val result = rig.lastMessages().last().getValue("content").jsonArray.map(::block).first()
        assertEquals("the project's answer", result.string("content"))
    }

    @Test
    fun `a gated call cannot delay the client's own tool behind another admitted call`() = runBlocking {
        val port = SlowTool(name = "local")
        val old = rig.head(listOf(advisor()), workers = RigWorkers(tools = port))
        val applied = CompletableDeferred<Unit>()
        val release = CompletableFuture<Unit>()
        rig.reply = {
            applied.complete(Unit)
            release.get(FINISH_MS, TimeUnit.MILLISECONDS)
            result("done")
        }
        rig.messages = { body ->
            if (TOOL_RESULT in body) stream(call(), call("toolu_local", "local"), read()) else stream(call("initial"))
        }

        val reply = async(Dispatchers.IO) { rig.send(old, Turn("s1", opening("Fix the bug"))) }
        try {
            withTimeout(FINISH_MS) { applied.await() }
            old.retire()
            release.complete(Unit)
            withTimeout(FINISH_MS) { port.started.await() }
            val sent = withTimeout(5_000) { reply.await() }
            assertTrue(READ_ID in sent && "message_stop" in sent, sent)
        } finally {
            release.complete(Unit)
            port.release.complete(Unit)
        }
        old.finish(FINISH_MS)
    }

    @Test
    fun `a result still under way when splice restarts reaches the request the next daemon takes`() = runBlocking {
        val port = SlowTool()
        val before = ProcessBuilder("/bin/sleep", "60").start()
        try {
            val old = rig.head(emptyList(), workers = RigWorkers(tools = port, daemon = before.toHandle()))
            rig.messages = { body -> if (TOOL_RESULT in body) stream(text(ANSWER)) else stream(call(), read()) }
            rig.send(old, Turn("s1", opening("Fix the bug")))
            old.retire()
            val finished = async(Dispatchers.IO) { old.finish(FINISH_MS) }

            val next = rig.head(emptyList(), workers = RigWorkers(tools = port))
            val offered = port.offers.get()
            val sent = async(Dispatchers.IO) { rig.send(next, Turn("s1", besideHeld())) }
            rig.awaitUntil("the next daemon reads the request") { port.offers.get() > offered }
            port.release.complete(Unit)

            assertTrue(ANSWER in sent.await())
            finished.await()
            val results = rig.lastMessages().last().getValue("content").jsonArray.map(::block)
            assertEquals(listOf(CALL_ID, READ_ID), results.map { it.string("tool_use_id") })
            assertEquals("the project's answer", results.first().string("content"))
        } finally {
            before.destroyForcibly()
        }
    }

    @Test
    fun `a call beside the client's that outlasts handover leaves an uncertain result for the next daemon`() =
        runBlocking {
            val port = SlowTool(acceptsNew = false)
            val before = ProcessBuilder("/bin/sleep", "60").start()
            try {
                val old = rig.head(emptyList(), workers = RigWorkers(tools = port, daemon = before.toHandle()))
                rig.messages = { body -> if (TOOL_RESULT in body) stream(text(ANSWER)) else stream(call(), read()) }
                rig.send(old, Turn("s1", opening("Fix the bug")))
                withTimeout(FINISH_MS) { port.started.await() }
                old.retire()
                withTimeout(FINISH_MS) { old.finish(1) }

                val next = rig.head(emptyList(), workers = RigWorkers(tools = port))
                val reply = withTimeout(FINISH_MS) { rig.send(next, Turn("s1", besideHeld())) }
                assertTrue(ANSWER in reply, reply)
                val result = rig.lastMessages().last().getValue("content").jsonArray.map(::block).first()
                assertEquals(JsonPrimitive(true), result["is_error"])
                assertTrue("handover deadline" in result.string("content"), result.toString())
                assertTrue("may have taken effect" in result.string("content"), result.toString())
                assertEquals(listOf("s1"), Files.readAllLines(tmp.resolve("mode-effects")))
            } finally {
                before.destroyForcibly()
            }
        }

    @Test
    fun `a result whose daemon died says so instead of holding the next request`() = runBlocking {
        val port = SlowTool()
        val before = ProcessBuilder("/bin/sleep", "60").start()
        val old = rig.head(emptyList(), workers = RigWorkers(tools = port, daemon = before.toHandle()))
        rig.messages = { body -> if (TOOL_RESULT in body) stream(text(ANSWER)) else stream(call(), read()) }
        rig.send(old, Turn("s1", opening("Fix the bug")))
        before.destroyForcibly().waitFor()

        val next = rig.head(listOf(rig.capability("another-tool")))
        rig.send(next, Turn("s1", besideHeld()))

        val result = rig.lastMessages().last().getValue("content").jsonArray.map(::block).first()
        assertTrue("lost when splice restarted" in result.string("content"), result.toString())
        assertTrue("may have taken effect" in result.string("content"), result.toString())
        assertTrue(port.release.complete(Unit))
    }

    @Test
    fun `a call the retired daemon answered last is put back by the next one, which had read the session before`() =
        runBlocking {
            val old = rig.head(listOf(advisor()))
            val next = rig.head(listOf(advisor()))
            rig.messages = { null }
            rig.send(next, Turn("s1", opening("Hello")))
            model()
            rig.send(old, Turn("s1", opening("Fix the bug")))
            rig.messages = { null }

            val answered = """{"role":"assistant","content":[{"type":"text","text":"$ASKING"},""" +
                """{"type":"text","text":"$ANSWER"}]}"""
            rig.send(next, Turn("s1", opening("Fix the bug").dropLast(1) + ",$answered,$GO_ON]"))

            assertTrue(CALL_ID in rig.provider.last(), rig.provider.last())
        }

    @Test
    fun `a tool that breaks beside the client's calls fails one request, and the session goes on after it`() =
        runBlocking {
            val port = object : AgentToolPort {
                override suspend fun offer(session: AgentSession): AgentOffer =
                    AgentOffer(listOf(AgentOfferedTool(TOOL, "Local", INPUT, TOOL)))

                override suspend fun answer(tool: String, input: JsonObject, session: AgentSession): AgentToolAnswer =
                    error("the tool broke")
            }
            val head = rig.head(emptyList(), workers = RigWorkers(tools = port))
            rig.messages = { body -> if (TOOL_RESULT in body) stream(text(ANSWER)) else stream(call(), read()) }
            rig.send(head, Turn("s1", opening("Fix the bug")))

            val broken = rig.send(head, Turn("s1", besideHeld()))
            val retried = rig.send(head, Turn("s1", besideHeld()))

            assertFalse(ANSWER in broken, broken)
            assertTrue(ANSWER in retried, retried)
            val results = rig.lastMessages().last().getValue("content").jsonArray.map(::block)
            assertEquals(listOf(CALL_ID, READ_ID), results.map { it.string("tool_use_id") })
            assertTrue("its work ended without an answer" in results.first().string("content"), results.toString())
        }

    /** A project's tool that answers once let go, on whichever daemon it was called. */
    private inner class SlowTool(
        private val acceptsNew: Boolean = true,
        private val block: CompletableFuture<Unit>? = null,
        private val name: String = TOOL,
    ) : AgentToolPort {
        val offers = AtomicInteger()
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()

        override suspend fun offer(session: AgentSession): AgentOffer {
            offers.incrementAndGet()
            val tool = AgentOfferedTool(name, "Local", INPUT, name, requestScoped = true, outlivesHandOver = acceptsNew)
            return AgentOffer(listOf(tool))
        }

        override suspend fun answer(tool: String, input: JsonObject, session: AgentSession): AgentToolAnswer {
            Files.writeString(tmp.resolve("mode-effects"), "${session.id}\n", CREATE, APPEND)
            started.complete(Unit)
            if (block == null) release.await() else block.get(FINISH_MS, TimeUnit.MILLISECONDS)
            return AgentToolAnswer("the project's answer", error = false)
        }
    }

    /** The conversation as a client holds it after a call beside its own Read, the Read answered. */
    private fun besideHeld(): String = opening("Fix the bug").dropLast(1) +
        """,{"role":"assistant","content":[{"type":"text","text":"$ASKING"},""" +
        """{"type":"tool_use","id":"$READ_ID","name":"Read","input":{"path":"src/main.ts","limit":100}}]},""" +
        """{"role":"user","content":[{"type":"tool_result","tool_use_id":"$READ_ID","content":"fn main"}]}]"""

    private fun CapabilityRig.lastMessages(): List<JsonObject> =
        Json.parseToJsonElement(provider.last()).jsonObject.getValue("messages").jsonArray.map { it.jsonObject }

    private fun block(element: JsonElement): JsonObject = element.jsonObject

    private fun JsonObject.string(key: String): String = getValue(key).jsonPrimitive.content
}

private const val TOOL = "ask_advisor"
private const val FINISH_MS = 20_000L
private const val CALL_ID = "toolu_01advisor"
private const val ASKING = "Asking the advisor first."
private const val ANSWER = "The advisor agrees; fixing it now."
private const val GO_ON = """{"role":"user","content":[{"type":"text","text":"go on"}]}"""
private const val TOOL_RESULT = "\"tool_result\""

private val INPUT = buildJsonObject {
    put("type", "object")
    putJsonObject("properties") { putJsonObject("question") { put("type", "string") } }
}
private val QUESTION = buildJsonObject { put("question", "Is the fix sound?") }
private val OFFERED = buildJsonObject {
    put("name", TOOL)
    put("description", "Ask the advisor about a plan.")
    put("input_schema", INPUT)
}

/** One block of the model's message: how it starts, and the deltas that fill it. */
private data class Streamed(val block: String, val start: String, val deltas: List<String>)

private fun text(t: String) = Streamed(
    block = """{"type":"text","text":"$t"}""",
    start = """{"type":"text","text":""}""",
    deltas = listOf("""{"type":"text_delta","text":"$t"}"""),
)

private fun thinking() = Streamed(
    block = "",
    start = """{"type":"thinking","thinking":"","signature":""}""",
    deltas = listOf(
        """{"type":"thinking_delta","thinking":"The advisor knows."}""",
        """{"type":"signature_delta","signature":"signed"}""",
    ),
)

private fun call(id: String = CALL_ID, name: String = TOOL) = Streamed(
    block = "",
    start = """{"type":"tool_use","id":"$id","name":"$name","input":{}}""",
    deltas = listOf("""{"type":"input_json_delta","partial_json":${JsonPrimitive(QUESTION.toString())}}"""),
)

/** A Messages stream of [blocks]; it stops for a tool when one of them calls one, unless [stop] says otherwise. */
private fun stream(
    vararg blocks: Streamed,
    stop: String = if (blocks.any { "tool_use" in it.start }) "tool_use" else "end_turn",
): String {
    val events = mutableListOf("message_start" to """{"type":"message_start","message":{"usage":{"input_tokens":3}}}""")
    blocks.forEachIndexed { at, b ->
        events += "content_block_start" to """{"type":"content_block_start","index":$at,"content_block":${b.start}}"""
        b.deltas.forEach {
            events += "content_block_delta" to """{"type":"content_block_delta","index":$at,"delta":$it}"""
        }
        events += "content_block_stop" to """{"type":"content_block_stop","index":$at}"""
    }
    events += "message_delta" to
        """{"type":"message_delta","delta":{"stop_reason":"$stop"},"usage":{"output_tokens":2}}"""
    events += "message_stop" to """{"type":"message_stop"}"""
    return events.joinToString("") { (name, data) -> "event: $name\ndata: $data\n\n" }
}

private fun read() = Streamed(
    block = "",
    start = """{"type":"tool_use","id":"$READ_ID","name":"Read","input":{}}""",
    deltas = listOf("""{"type":"input_json_delta","partial_json":${JsonPrimitive("""{"path":"src/main.ts"}""")}}"""),
)

private const val READ_ID = "toolu_01clientread"
