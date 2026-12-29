package splice.head.wire

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import splice.core.failure.QuietTurn
import splice.core.turn.SpliceNotice
import splice.core.turn.Usage
import splice.head.testVoice

class NoticeSignatureTest {
    @Test
    fun `only splice's wait block carries its exact marker at close`() = runTest {
        val frames = mutableListOf<String>()
        val emitter = SseEmitterFactory().create(
            write = { frames += it },
            model = "claude-muse--m",
            usagePayload = { buildJsonObject { put("input_tokens", 0) } },
            streaming = StreamWiring(messageId = "msg_notice"),
            voice = testVoice,
        )
        emitter.ensureStarted()
        val model = emitter.openThinking()
        emitter.thinkingDelta(model, "actual model thought")
        emitter.signatureDelta(model, "opaque-model-signature")
        emitter.closeBlock(model)
        val quiet = testVoice.quiet(QuietTurn(30_000, answering = false, again = false))
        emitter.progress { quiet }
        emitter.emitTerminal(hasToolUse = false, incomplete = false, usage = Usage())

        val signatures = frames.filter { it.contains("\"type\":\"signature_delta\"") }.map { frame ->
            val data = Json.parseToJsonElement(frame.substringAfter("data: ")).jsonObject
            val delta = data.getValue("delta").jsonObject
            data.getValue("index").jsonPrimitive.int to delta.getValue("signature").jsonPrimitive.content
        }
        val notice = 1 // the block after the model's
        assertEquals(
            listOf(model.value to "opaque-model-signature", notice to SpliceNotice.SIGNATURE),
            signatures,
            "the model and notice are signed once each, each with its own: $frames",
        )
        val shown = frames.single { it.contains(quiet.text) }
        assertTrue(shown.contains("\"index\":$notice"), "client lost the notice: $frames")
    }
}
