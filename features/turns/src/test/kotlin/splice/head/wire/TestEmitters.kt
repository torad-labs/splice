// The emitters the wire tests write through, each keeping every frame it writes.
package splice.head.wire

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import splice.head.testVoice

/** The frames of a turn on [model] as the client reads them, and the emitter that writes them: its usage carries both
 *  token counts, and its tool input is announced by [toolInput]. */
internal fun sseCollector(
    model: String = "claude-codex--gpt-5.6-sol",
    messageId: String = "msg_fixed",
    toolInput: ToolInputNotices? = null,
): Pair<MutableList<String>, SseEmitter> {
    val frames = mutableListOf<String>()
    val emitter = SseEmitterFactory().create(
        write = { frames.add(it) },
        model = model,
        usagePayload = { u ->
            buildJsonObject {
                put("input_tokens", u?.inputTokens ?: 0)
                put("output_tokens", u?.outputTokens ?: 0)
            }
        },
        streaming = StreamWiring(messageId = messageId, toolInput = toolInput),
        voice = testVoice,
    )
    return frames to emitter
}

/** An emitter of message `msg_fixed` on model `m` that adds what it writes to [frames] and counts no tokens. */
internal fun fixedEmitter(frames: MutableList<String>): SseEmitter = SseEmitterFactory().create(
    write = { frames.add(it) },
    model = "m",
    usagePayload = { buildJsonObject { put("input_tokens", 0) } },
    streaming = StreamWiring(messageId = "msg_fixed"),
    voice = testVoice,
)
