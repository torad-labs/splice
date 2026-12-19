package splice.codemode.bridge

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import splice.codemode.bridge.history.CodeModeCallbackProof
import splice.codemode.bridge.history.CodeModeCallbackReceipt
import splice.codemode.bridge.history.CodeModeClientDelta
import splice.codemode.bridge.history.CodeModeLedgerEntry
import splice.codemode.bridge.history.CodeModeUpstreamLedger
import splice.codemode.bridge.history.durable.CodeModeHistoryState
import splice.codemode.bridge.history.durable.CodeModeHistoryStorage
import splice.core.failure.ClientWire
import splice.core.failure.CodeModeStorageFault
import splice.core.failure.FailureCause
import splice.core.failure.HeadVoice
import splice.core.failure.Moment
import splice.core.failure.Position
import splice.core.failure.RequestFacts
import splice.core.perf.InputDigest
import splice.core.reasoning.ReasoningReplay
import splice.core.turn.ErrorType
import splice.core.util.JsonScalars
import splice.upstream.RoundResult
import splice.upstream.codemode.CodeModeStep
import java.nio.file.Files
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.FileTime
import kotlin.time.Duration.Companion.hours

class CodeModeDurableAuthorityTest : CodeModeBridgeTestSupport() {
    private val json = Json { encodeDefaults = true }
    private val codec = CodexCodeModeHistoryCodec(json)

    @ParameterizedTest
    @ValueSource(strings = ["custom_tool_call_output", "function_call_output"])
    fun `a truncated image in a rejected post cannot poison the next turn without a saved cell`(type: String) {
        val start = user("start")
        val caption = item("""{"type":"input_text","text":"caption"}""")
        val cut = item("""{"type":"input_image","image_url":"${CodeModeImageSamples.excerpt}"}""")
        val notice = item("""{"type":"input_text","text":"${CodeModeImageSamples.NOTICE}"}""")
        val photo = item("""{"type":"input_image","image_url":"${CodeModeImageSamples.intact}","detail":"high"}""")
        fun post(part: JsonElement) = buildJsonObject {
            put("type", type)
            put("call_id", "run")
            put("output", JsonArray(listOf(caption, part, photo)))
        }
        fun followup(part: JsonElement) = buildJsonObject {
            put("role", "user")
            put("content", JsonArray(listOf(caption, part, photo)))
        }
        val covered = listOf(start, followup(cut))
        val rejected = CodeModeLedgerEntry(covered, listOf(start, post(cut), followup(cut)), emptyList(), id = 1)
        if (type == "custom_tool_call_output") {
            ledger().record(type, rejected)
        } else {
            val folder = Files.createDirectories(stateLocation().dir.resolve("history"))
            val legacy = CodeModeHistoryState(type, listOf(rejected), nextId = 2)
            Files.writeString(folder.resolve(InputDigest.hex(type) + ".json"), json.encodeToString(legacy))
        }
        val reopened = ledger()
        val restored = reopened.entries(type).single()
        val expected = listOf(start, post(notice), followup(notice))
        assertEquals(covered, restored.covered)
        assertFalse(restored.outputRecorded)
        assertEquals(expected, restored.sent)
        val next = user("more")
        reopened.record(type, CodeModeLedgerEntry(covered + next, restored.sent + next, emptyList()), restored.id)
        assertEquals(expected + next, ledger().entries(type).first().sent)
    }

    @Test
    fun `a rejected post replays its image and caption without a saved cell or an invented reply`() {
        val url = CodeModeImageSamples.jpeg
        val image = item("""{"type":"input_image","image_url":"$url","detail":"high"}""")
        val flat = item("""{"type":"input_image","image_url":"$url\ncaption","detail":"high"}""")
        val text = item("""{"type":"input_text","text":"caption"}""")
        val followup = item("""{"role":"user","content":[$image]}""")
        fun script(parts: List<JsonElement>) = buildJsonObject {
            put("type", "custom_tool_call_output")
            put("call_id", "exec")
            put("output", JsonArray(parts))
        }
        val covered = listOf(user("start"), followup)
        val sent = listOf(covered.first(), script(listOf(flat)), followup)
        ledger().record("rejected", CodeModeLedgerEntry(covered, sent, emptyList()))

        val restarted = ledger()
        val post = restarted.entries("rejected").single()
        assertEquals(covered, post.covered)
        assertFalse(post.outputRecorded)
        val expected = listOf(covered.first(), script(listOf(image, text)), followup)
        assertEquals(expected, post.sent)
        val next = user("next")
        restarted.record("rejected", CodeModeLedgerEntry(covered + next, post.sent + next, emptyList()), post.id)
        assertEquals(expected + next, ledger().entries("rejected").first().sent)
    }

    @Test
    fun `cache eviction and restart preserve the exact model items of every conversation and side branch`() {
        val ledger = ledger()
        val native = item("""{"type":"reasoning","id":"rs-hidden","encrypted_content":"private","summary":[]}""")
        for (conversation in 0..40) {
            for (branch in 0..7) {
                val covered = listOf(user("conversation-$conversation"), user("branch-$branch"))
                ledger.record(
                    "conversation-$conversation",
                    CodeModeLedgerEntry(covered, listOf(native) + covered, emptyList()),
                )
            }
        }
        val restored = ledger()
        for (conversation in 0..40) {
            val posts = restored.entries("conversation-$conversation")
            assertEquals(
                (7 downTo 0).map { branch ->
                    listOf(
                        native,
                        user("conversation-$conversation"),
                        user("branch-$branch"),
                    )
                },
                posts.map {
                    it.sent
                },
            )
            assertEquals(8L, restored.newest("conversation-$conversation"))
        }
    }

    @Test
    fun `a response keeps native boundaries while acknowledging merged display blocks and hidden reasoning`() {
        val ledger = ledger()
        val covered = listOf(user("begin"))
        val native = item("""{"type":"reasoning","id":"rs-output","summary":[],"encrypted_content":"private"}""")
        val first = assistant("Same words. ")
        val second = assistant("Same words.")
        ledger.record("key", CodeModeLedgerEntry(covered, covered, emptyList()))
        ledger.output("key", 1L, listOf(native, first, second), listOf(first, second))
        val entry = ledger().entries("key").single()
        val client = covered + assistant("Same words. Same words.") + user("next")
        assertEquals(listOf(user("next")), CodeModeClientDelta(codec).after(entry, client))
        assertEquals(covered + listOf(native, first, second), entry.sent)
    }

    @Test
    fun `a legacy post can continue on first load and after the next restart`() {
        val key = "legacy"
        val covered = listOf(user("start"))
        val empty = item("""{"type":"input_text","text":""}""")
        val header = item("""{"type":"input_text","text":"header"}""")
        val output = buildJsonObject {
            put("type", "function_call_output")
            put("call_id", "wait")
            put("output", JsonArray(listOf(header) + List(16_384) { empty }))
        }
        val image = photoMessage()
        val entry = CodeModeLedgerEntry(covered, covered + output + image, emptyList(), id = 1)
        val folder = Files.createDirectories(stateLocation().dir.resolve("history"))
        val legacy = CodeModeHistoryState(key, listOf(entry), nextId = 2)
        Files.writeString(folder.resolve(InputDigest.hex(key) + ".json"), json.encodeToString(legacy))

        val first = ledger()
        val restored = first.entries(key).single()
        assertEquals(JsonPrimitive("header"), restored.sent[1].jsonObject["output"] as? JsonPrimitive)
        assertEquals(image, restored.sent.last())
        val next = user("continue")
        first.record(key, CodeModeLedgerEntry(covered + next, restored.sent + next, emptyList()), restored.id)
        val restarted = ledger().entries(key)
        assertEquals(restored.sent + next, restarted.first().sent)
        assertEquals(restored.sent, restarted.last().sent)
    }

    @Test
    fun `a corrupted authority fails closed instead of rebuilding from client prose`() {
        ledger().record("key", CodeModeLedgerEntry(listOf(user("begin")), listOf(user("begin")), emptyList()))
        val file = Files.list(stateLocation().dir.resolve("history")).use {
            it.filter { file -> file.fileName.toString().endsWith(".jsonl") }.findFirst().orElseThrow()
        }
        Files.writeString(file, "{broken")
        val failure = assertThrows(CodeModePersistenceException::class.java) { ledger().entries("key") }
        assertStorageRefusal(failure, CodeModeStorageFault.INVALID, "invalid")
        assertEquals("{broken", Files.readString(file))
    }

    @Test
    fun `a failed bounded save leaves the previously committed authority recoverable`() {
        val committed = CodeModeLedgerEntry(listOf(user("begin")), listOf(user("begin")), emptyList())
        ledger().record("key", committed)
        val file = stateLocation().dir.resolve("history").resolve(InputDigest.hex("key") + ".jsonl")
        val before = Files.readAllBytes(file)
        val bounded = CodeModeUpstreamLedger(storage = CodeModeHistoryStorage(stateLocation(), json, 1024))
        repeat(2) {
            val failure = assertThrows(CodeModePersistenceException::class.java) {
                bounded.record(
                    "key",
                    CodeModeLedgerEntry(listOf(user("more")), listOf(user("x".repeat(4000))), emptyList()),
                )
            }
            assertStorageRefusal(failure, CodeModeStorageFault.LIMIT, "storage limit")
            assertTrue("limit=1024 bytes" in failure.message)
            assertTrue("source was not rerun" in failure.message)
            assertArrayEquals(before, Files.readAllBytes(file))
        }
        assertEquals(committed.sent, ledger().entries("key").single().sent)
        assertEquals(1L, ledger().newest("key"))
    }

    @Test
    fun `cleared image results retain durable model authority after execution records are absent`() {
        val call = item("""{"type":"function_call","call_id":"callback","name":"Read","arguments":"{}"}""")
        val original = item("""{"type":"function_call_output","call_id":"callback","output":"accepted"}""")
        val image = photoMessage()
        val covered = listOf(user("begin"), call, original, image)
        val model =
            listOf(
                user("begin"),
                item("""{"type":"custom_tool_call_output","call_id":"exec","output":"done"}"""),
                image,
            )
        val receipt = CodeModeCallbackReceipt(InputDigest.hex(call), InputDigest.hex(original), listOf(image), false)
        ledger().record(
            "image",
            CodeModeLedgerEntry(covered, model, emptyList(), callbacks = mapOf("callback" to receipt)),
        )
        val restored = ledger().entries("image").single()
        val marker =
            item(
                """{"type":"function_call_output","call_id":"callback","output":"[Old tool result content cleared]"}""",
            )
        val received = listOf(user("begin"), call, marker, user("next"))
        val proof = CodeModeCallbackProof(candidates = setOf("callback"), errors = mapOf("callback" to false))
        assertEquals(listOf(user("next")), CodeModeClientDelta(codec).after(restored, received, proof))
        assertEquals(model, restored.sent)
        assertNull(CodeModeClientDelta(codec).after(restored, received, proof.copy(errors = mapOf("callback" to true))))
        val altered = received.map { value ->
            if (value == call) {
                item(
                    """{"type":"function_call","call_id":"callback","name":"Edit","arguments":"{}"}""",
                )
            } else {
                value
            }
        }
        assertNull(CodeModeClientDelta(codec).after(restored, altered, proof))
    }

    @Test
    fun `a lost unacknowledged display reply never erases accepted native model output`() {
        val covered = listOf(user("begin"))
        val native = item("""{"type":"reasoning","id":"rs-lost","encrypted_content":"private","summary":[]}""")
        val answer = assistant("the reply the client never kept")
        val entry = CodeModeLedgerEntry(covered, covered + native + answer, listOf(answer), outputRecorded = true)
        assertEquals(listOf(user("continue")), CodeModeClientDelta(codec).after(entry, covered + user("continue")))
        assertNull(CodeModeClientDelta(codec).after(entry, covered + assistant("edited reply")))
    }

    private fun photoMessage() = item(
        """{"role":"user","content":[{"type":"input_image","image_url":"${CodeModeImageSamples.intact}"}]}""",
    )

    private fun ledger() = CodeModeUpstreamLedger(
        storage = CodeModeHistoryStorage(stateLocation(), json, 4L * 1024 * 1024),
    )

    private fun assertStorageRefusal(
        failure: CodeModePersistenceException,
        storage: CodeModeStorageFault,
        text: String,
    ) {
        val outcome = failure.outcome()
        assertEquals(storage, (outcome.cause as FailureCause.Splice.Protocol).storage)
        val positions = listOf(outcome.at, Position(Moment.BEFORE_COMMIT, streamBegan = false))
        for (at in positions) {
            for (repeated in listOf(false, true)) {
                val voice = HeadVoice("claudex", null).turn(RequestFacts(false, false, repeated))
                val answer = ClientWire.answer(outcome.cause, at, repeated)
                val line = voice.ending(outcome.cause, at, answer).text
                assertEquals(ErrorType.INVALID_REQUEST, answer.type)
                assertFalse(answer.clientResends)
                assertTrue(text in line, line)
                assertFalse("Send the message again" in line, line)
                assertFalse("did not start" in line, line)
                assertFalse("lost its state" in line, line)
            }
        }
    }
    private fun user(text: String): JsonElement = item("""{"role":"user","content":"$text"}""")
    private fun assistant(text: String): JsonElement = item("""{"role":"assistant","content":"$text"}""")
    private fun item(text: String): JsonElement = json.parseToJsonElement(text)
}

class CodeModeDurableRetentionTest : CodeModeBridgeTestSupport() {
    private val json = Json { encodeDefaults = true }
    private val codec = CodexCodeModeHistoryCodec(json)

    @Test
    fun `history journal prefers existing jsonl over a newer legacy json sibling`() {
        val key = "prefer-jsonl"
        val current = CodeModeLedgerEntry(listOf(user("start")), listOf(user("start")), emptyList())
        ledger().record(key, current)
        val folder = stateLocation().dir.resolve("history")
        val journal = folder.resolve(InputDigest.hex(key) + ".jsonl")
        val legacy = folder.resolve(InputDigest.hex(key) + ".json")
        val legacyEntry = CodeModeLedgerEntry(listOf(user("stale")), listOf(user("stale")), emptyList(), id = 1)
        Files.writeString(legacy, json.encodeToString(CodeModeHistoryState(key, listOf(legacyEntry), nextId = 2)))
        Files.setLastModifiedTime(journal, FileTime.fromMillis(1_000))
        Files.setLastModifiedTime(legacy, FileTime.fromMillis(9_000))

        val restored = ledger().entries(key).single()
        assertEquals(listOf(user("start")), restored.sent)
        assertTrue(Files.exists(journal))
    }

    @ParameterizedTest
    @ValueSource(strings = ["version", "key", "revision-gap", "missing-parent", "torn-initial"])
    fun `exact upstream authority validation fails closed on broken revision graphs`(kind: String) {
        val key = "invalid-$kind"
        val first = CodeModeLedgerEntry(listOf(user("start")), listOf(user("start")), emptyList())
        ledger().record(key, first)
        val file = stateLocation().dir.resolve("history").resolve(InputDigest.hex(key) + ".jsonl")
        val line1 = Files.readAllLines(file).single()
        val parsed = json.parseToJsonElement(line1).jsonObject
        val broken = when (kind) {
            "version" -> JsonObject(parsed + ("version" to JsonPrimitive(2))).toString() + "\n"
            "key" -> JsonObject(parsed + ("key" to JsonPrimitive("other-key"))).toString() + "\n"
            "revision-gap" -> "$line1\n" + JsonObject(parsed + ("revision" to JsonPrimitive(3))).toString() + "\n"
            "missing-parent" -> {
                val post = JsonObject(parsed.getValue("post").jsonObject + ("base" to JsonPrimitive(99)))
                val next = JsonObject(
                    parsed + ("revision" to JsonPrimitive(2)) + ("nextId" to JsonPrimitive(3)) + ("post" to post),
                )
                "$line1\n$next\n"
            }
            "torn-initial" -> line1.take(line1.length / 2)
            else -> error("unknown fixture: $kind")
        }
        Files.writeString(file, broken)
        val failure = assertThrows(CodeModePersistenceException::class.java) { ledger().entries(key) }
        assertEquals(
            CodeModeStorageFault.INVALID,
            (failure.outcome().cause as FailureCause.Splice.Protocol).storage,
        )
        assertEquals(broken, Files.readString(file))
    }

    @Test
    fun `a torn trailing history fragment is ignored on load and truncated before the next append`() {
        val key = "torn-tail"
        val first = CodeModeLedgerEntry(listOf(user("one")), listOf(user("one")), emptyList())
        ledger().record(key, first)
        val file = stateLocation().dir.resolve("history").resolve(InputDigest.hex(key) + ".jsonl")
        Files.writeString(file, """{"version":1,"key":"$key","revision":2,""", StandardOpenOption.APPEND)

        val reopened = ledger()
        val restored = reopened.entries(key).single()
        assertEquals(listOf(user("one")), restored.sent)
        val second = CodeModeLedgerEntry(
            listOf(user("one"), user("two")),
            listOf(user("one"), user("two")),
            emptyList(),
        )
        reopened.record(key, second, restored.id)
        val after = ledger().entries(key)
        assertEquals(listOf(listOf(user("one"), user("two")), listOf(user("one"))), after.map { it.sent })
    }

    @Test
    fun `durable history and callback proofs survive execution-record TTL expiry and restart`() = runTest {
        val clock = MutableClock(1_000L)
        val steps = listOf(CodeModeStep.Calls(listOf(call("read", "Read"))), CodeModeStep.Completed("done"))
        val manager = bridge(ScriptedRuntime(ArrayDeque(steps)), ttl = 1.hours, clock = clock)
        val firstSink = RecordingSink()
        val envelope = checkNotNull(
            ReasoningReplay.encodeReasoningEnvelope(
                buildJsonObject {
                    put("type", "reasoning")
                    put("id", "rs_durable_expiry")
                    put("encrypted_content", "opaque-cipher")
                },
            ),
        )
        val outerWithReasoning = outerOutcome("outer-expiry").run {
            copy(handoffs = handoffs.copy(reasoningEnvelopes = listOf(envelope)))
        }
        manager.interceptor(turn(), disableParallel = false)
            .intercept(BASE_REQUEST, firstSink) { RoundResult.Outcome(outerWithReasoning) }
        val callbackId = firstSink.tools.single().id
        manager.interceptor(turn(callbackId, "secret-value"), disableParallel = false)
            .intercept(requestWithResult(callbackId, "secret-value"), RecordingSink()) {
                RoundResult.Outcome(completedOutcome())
            }
        manager.onHeadStop()

        clock.now += 2.hours.inWholeMilliseconds
        val restarted = bridge(QueuedRuntime(ArrayDeque()), ttl = 1.hours, clock = clock)
        assertTrue(stateFiles.records().isEmpty(), "execution records must be expired on disk")
        var sent = JsonArray(emptyList())
        val followup = requestWithResult(callbackId, "secret-value").removeSuffix("]}") +
            """,{"role":"user","content":"Next question."}]}"""
        restarted.interceptor(turn(), disableParallel = false).intercept(followup, RecordingSink()) { body ->
            sent = Json.parseToJsonElement(body).jsonObject.getValue("input").jsonArray
            RoundResult.Outcome(completedOutcome())
        }
        val items = sent.filterIsInstance<JsonObject>()
        assertTrue(items.any { JsonScalars.str(it, "call_id") == "outer-expiry" }, sent.toString())
        assertTrue(items.any { JsonScalars.str(it, "id") == "rs_durable_expiry" }, sent.toString())
        assertFalse(items.any { JsonScalars.str(it, "call_id") == callbackId }, sent.toString())
        restarted.onHeadStop()
    }

    @Test
    fun `sibling branches retain independent durable history and output state across restart`() {
        val key = "sibling-branches"
        val ledger = ledger()
        val root = listOf(user("start"))
        val rootId = ledger.record(key, CodeModeLedgerEntry(root, root, emptyList()))
        val nativeA = item("""{"type":"reasoning","id":"rs-branch-a","encrypted_content":"a","summary":[]}""")
        val nativeB = item("""{"type":"reasoning","id":"rs-branch-b","encrypted_content":"b","summary":[]}""")
        val branchACovered = root + user("branch-a")
        val branchBCovered = root + user("branch-b")
        val branchAId = ledger.record(
            key,
            CodeModeLedgerEntry(branchACovered, root + nativeA + user("branch-a"), emptyList()),
            baseId = rootId,
        )
        val branchBId = ledger.record(
            key,
            CodeModeLedgerEntry(branchBCovered, root + nativeB + user("branch-b"), emptyList()),
            baseId = rootId,
        )
        val replyA = assistant("answer-a")
        ledger.output(key, branchAId, listOf(replyA), listOf(replyA))

        val reopened = ledger()
        val byId = reopened.entries(key).associateBy(CodeModeLedgerEntry::id)
        val restoredA = byId.getValue(branchAId)
        val restoredB = byId.getValue(branchBId)
        assertTrue(restoredA.outputRecorded)
        assertFalse(restoredB.outputRecorded)
        assertEquals(root + nativeA + user("branch-a") + replyA, restoredA.sent)
        assertEquals(root + nativeB + user("branch-b"), restoredB.sent)
        assertEquals(
            listOf(user("after-a")),
            CodeModeClientDelta(codec).after(restoredA, branchACovered + replyA + user("after-a")),
        )
        assertEquals(
            listOf(user("after-b")),
            CodeModeClientDelta(codec).after(restoredB, branchBCovered + user("after-b")),
        )
        assertNull(CodeModeClientDelta(codec).after(restoredA, branchBCovered + user("after-b")))

        val nextB = branchBCovered + user("after-b")
        val childBId = reopened.record(
            key,
            CodeModeLedgerEntry(nextB, restoredB.sent + user("after-b"), emptyList()),
            baseId = branchBId,
        )
        val finalById = ledger().entries(key).associateBy(CodeModeLedgerEntry::id)
        assertEquals(restoredB.sent + user("after-b"), finalById.getValue(childBId).sent)
        assertEquals(restoredA.sent, finalById.getValue(branchAId).sent)
    }

    private fun ledger() = CodeModeUpstreamLedger(
        storage = CodeModeHistoryStorage(stateLocation(), json, 4L * 1024 * 1024),
    )

    private fun user(text: String): JsonElement = item("""{"role":"user","content":"$text"}""")
    private fun assistant(text: String): JsonElement = item("""{"role":"assistant","content":"$text"}""")
    private fun item(text: String): JsonElement = json.parseToJsonElement(text)
}
