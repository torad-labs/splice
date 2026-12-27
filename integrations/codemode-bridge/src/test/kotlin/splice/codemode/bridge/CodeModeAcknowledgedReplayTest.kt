package splice.codemode.bridge

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import splice.codemode.bridge.history.CodeModeClientAcknowledgements
import splice.codemode.bridge.history.CodeModeClientPrefix
import splice.codemode.bridge.history.CodeModeDeliveredEchoes
import splice.codemode.bridge.history.CodeModeOwnership
import splice.codemode.bridge.history.CodeModeScriptPlacements
import splice.codemode.bridge.state.CodeModeExtraContent
import splice.codemode.bridge.state.CodeModeHistoryAnchor
import splice.codemode.bridge.state.CodeModeReplayAnchors
import splice.codemode.bridge.stream.batch.CodeModeNativeBatch
import splice.core.perf.InputDigest
import splice.core.perf.InputItemDigests
import splice.upstream.codemode.CodeModeResult

/** Sanitized structural replay of the Oct 24 burst: the client retains its own wider prefix and appends only
 * results. The canonical model baseline has a different logical width; its offsets cannot classify client edits. */
class CodeModeAcknowledgedReplayTest {
    private val codec = CodexCodeModeHistoryCodec(Json)
    private val extras = CodeModeExtraContent(codec, CodeModeOwnership(codec))
    private val user = item("""{"role":"user","content":"continue"}""")
    private val historical =
        item("""{"type":"reasoning","id":"rs-history","summary":[],"encrypted_content":"private"}""")
    private val baseline = listOf(user) + callback("old") + historical + user

    @Test
    fun `saved client start keeps wire order apart from grouped text and native identity`() {
        val reordered = item("""{"content":"continue","role":"user"}""")
        assertEquals(user, reordered)
        val assistant = item("""{"role":"assistant","content":"next"}""")
        val input = listOf(user, assistant, assistant, historical, reordered)
        val digests = InputItemDigests()
        digests.hexItems(listOf(reordered, user))
        val start = CodeModeClientPrefix(input, digests).start()
        val saved = Json.decodeFromString<CodeModeClientStart>(Json.encodeToString(start))
        assertEquals(InputDigest.hex(input.joinToString("") { InputDigest.hex(it) }), saved.digest)
        val acknowledgement = checkNotNull(saved.acknowledgement)
        assertEquals(CodeModeClientAcknowledgements.capture(input), acknowledgement)
        assertEquals(
            listOf(InputDigest.hex(user), InputDigest.hex("nextnext"), InputDigest.hex(reordered)),
            acknowledgement.items.map { it.digest },
        )
        assertEquals(listOf(CodeModeClientAcknowledgements.identity(historical)), acknowledgement.native)
    }

    @Test
    fun `callback-only replay of the acknowledged client prefix is never steering`() {
        val record = record()
        val client = JsonArray(baseline + callback("one") + callback("two"))
        assertEquals(
            CodeModeExtra.NONE,
            extras.of(client, record, emptyMap()),
            extras.describe(client, record, emptyMap(), CodeModeExtra.NONE),
        )
    }

    @Test
    fun `acknowledged replay still distinguishes a new user message`() {
        val record = record()
        val callbacks = callback("one") + callback("two")
        assertEquals(CodeModeExtra.STEERING, extras.of(JsonArray(baseline + callbacks + user), record, emptyMap()))
    }

    /** Fix 2, goal item 3: an old result Claude Code edited or cleared is that part of the history changed, not a
     *  rewind, so the script waiting on its own results goes on, and the changed part goes out as the client sent
     *  it. */
    @Test
    fun `an old result Claude Code edited or cleared does not steer the waiting script`() {
        val record = record()
        val callbacks = callback("one") + callback("two")
        listOf("edited", "[Old tool result content cleared]").forEach { output ->
            val changed = baseline.map {
                if (it == callback("old")[1]) {
                    item("""{"type":"function_call_output","call_id":"old","output":"$output"}""")
                } else {
                    it
                }
            }
            assertEquals(CodeModeExtra.NONE, extras.of(JsonArray(changed + callbacks), record, emptyMap()), output)
        }
    }

    @Test
    fun `an unknown native item after the acknowledged prefix remains steering`() {
        val unknown = item("""{"type":"reasoning","id":"rs-new","summary":[],"encrypted_content":"other"}""")
        assertEquals(
            CodeModeExtra.STEERING,
            extras.of(JsonArray(baseline + unknown + callback("one") + callback("two")), record(), emptyMap()),
        )
    }

    @Test
    fun `a native-only delivery receipt preserves an unwitnessed batch preface message`() {
        val message = item("""{"role":"assistant","phase":"commentary","content":"Keep this client message."}""")
        val calls = listOf("outer-one", "outer-two").map { id ->
            item("""{"type":"custom_tool_call","call_id":"$id","name":"exec","input":"source"}""") as JsonObject
        }
        val record = record()
        record.update {
            val nextNativeBatch = CodeModeNativeBatch(
                record.id,
                ordinal = 0,
                size = calls.size,
                items = listOf(historical as JsonObject, message as JsonObject) + calls,
            )
            copy(nativeBatch = nextNativeBatch)
        }
        record.update {
            copy(issued = listOf(issued.single().copy(deliveredText = "", deliveredNative = listOf(historical))))
        }
        val modelPrefix = mutableListOf(user, historical, message)

        CodeModeDeliveredEchoes(codec, CodeModeScriptPlacements(codec)).removeBatchPrelude(modelPrefix, record)

        assertEquals(
            listOf(user, historical, message),
            modelPrefix,
            "a receipt for reasoning alone cannot erase the adjacent message from model history",
        )
    }

    @Test
    fun `the client acknowledgement survives a saved record round trip`() {
        val saved = Json.decodeFromString<CodeModeRecordSnapshot>(
            Json.encodeToString(CodeModeRecordSnapshot.serializer(), record().snapshot()),
        )
        val restored = saved.restore()
        val client = JsonArray(baseline + callback("one") + callback("two"))
        assertEquals(CodeModeExtra.NONE, extras.of(client, restored, emptyMap()))
    }

    private fun record(): CodeModeRecord = CodeModeRecordState(
        id = "record",
        key = "conversation",
        phase = CodeModePhase.ACTIVE,
        origin = CodeModeOrigin(
            JsonObject(emptyMap()),
            "exec",
            "source",
            CodeModeBaseline(1, "", 1, "", CODE_MODE_METADATA_VERSION),
        ),
        progress = CodeModeProgress(updatedAt = 1, lastDigest = "request"),
        carry = CodeModeNativeContinuity(
            listOf(CodeModeNativeSegment(1, listOf(historical))),
            emptyList(),
            emptyList(),
        ),
    ).live().also { record ->
        record.update {
            val nextReplayAnchors = CodeModeReplayAnchors(
                CodeModeHistoryAnchor(InputDigest.hex(user), 0),
                emptyMap(),
                client = CodeModeClientPrefix(baseline, InputItemDigests()).start(),
            )
            copy(replayAnchors = nextReplayAnchors)
        }
        val calls = listOf("one", "two").map { id -> CodeModePending(id, id, "Read", JsonObject(emptyMap()), true) }
        record.update {
            copy(
                issued = issued + CodeModeIssuedStep("request", calls),
                progress = progress.copy(pending = progress.pending + calls),
            )
        }
        record.update {
            val supplied = calls.associate { it.clientId to CodeModeResult(it.clientId, "result") }
            copy(accepted = accepted.accepting(supplied, emptyMap()))
        }
    }

    private fun callback(id: String): List<JsonElement> = listOf(
        item("""{"type":"function_call","call_id":"$id","name":"Read","arguments":"{}"}"""),
        item("""{"type":"function_call_output","call_id":"$id","output":"result"}"""),
    )

    private fun item(text: String): JsonElement = Json.parseToJsonElement(text)
}
