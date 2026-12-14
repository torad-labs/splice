// NEW: frame assembly split out of SseEmitter.kt (concentration campaign, HD-24) — the owner of
// the `event: X\ndata: {json}\n\n` byte format the golden differential diffs. All three
// frame-producing paths stay on ONE object so they keep sharing ONE reused StringBuilder: it keeps
// whatever capacity the largest frame needed, so steady-state hot-delta writes never realloc — a
// property of a single shared buffer that would silently change if split further.
package splice.head.wire

import kotlinx.serialization.json.JsonObject
import splice.core.failure.WireAnswer
import splice.core.index.WireBlockIndex
import splice.core.util.JsonWire

// Reused frame buffer: sized to hold a typical delta frame without a regrow; it keeps
// whatever capacity the largest frame needed, so steady-state hot-delta writes never realloc.
private const val FRAME_BUF_CAPACITY = 256

/** Writes SSE frames to [write], reusing one [frameBuf] across every frame shape this emitter
 *  produces — structural frames via [frame]/[writeRawFrame], and the hand-built hot-delta shape
 *  via [writeDeltaFrame] (no JsonObject map on the token-per-token path).
 *
 *  All three are unguarded byte assemblers by design: block-pairing state lives in
 *  [WireBlockWriter], so the caller is what decides a frame is legal. [WireBlockWriter.hotDelta]
 *  is the sole caller of [writeDeltaFrame] and the sole place that guard is applied. */
internal class SseFrameWriter(private val write: FrameWrite, private val ending: EndingWrite? = null) {

    // Reused for every frame assembly — never escapes the writer; not concurrent.
    private val frameBuf = StringBuilder(FRAME_BUF_CAPACITY)
    private val escaper = JsonStringEscaper()

    /** A frame whose bytes are FIXED, written with no assembly at all — the one write shape that
     *  is safe from a coroutine other than the turn's own. [frameBuf] is one reused StringBuilder
     *  shared by every other member here ("never escapes the writer; not concurrent"), so a
     *  keepalive heartbeat racing a model delta through [frame] would interleave two frames into
     *  one buffer and put a corrupt event on the wire. Nothing to assemble, nothing to share. */
    internal suspend fun writeVerbatim(frame: String) {
        write(frame)
    }

    internal suspend fun frame(event: String, data: JsonObject) {
        frameBuf.setLength(0)
        frameBuf.append("event: ").append(event).append("\ndata: ").append(JsonWire.string(data)).append("\n\n")
        write(frameBuf.toString())
    }

    /** The error frame that ends a turn, holding [data]. It goes through [ending] when the failure is a status while
     *  the response has not committed one ([unsent]), with the [body] that status carries, so the channel can still
     *  answer with it; otherwise through [write] like any frame (failure-handling slice 2). */
    internal suspend fun ending(data: JsonObject, unsent: WireAnswer, body: JsonObject) {
        frameBuf.setLength(0)
        frameBuf.append("event: error\ndata: ").append(JsonWire.string(data)).append("\n\n")
        val frame = frameBuf.toString()
        val port = ending
        if (port == null || unsent.status == null) write(frame) else port(frame, unsent, JsonWire.string(body))
    }

    /** Hand-built SSE frame for a fixed-shape hot frame (content_block_stop) — no JsonObject map. */
    internal suspend fun writeRawFrame(event: String, dataJson: String) {
        frameBuf.setLength(0)
        frameBuf.append("event: ").append(event).append("\ndata: ").append(dataJson).append("\n\n")
        write(frameBuf.toString())
    }

    /**
     * Hot-path delta: hand-build
     * `{"type":"content_block_delta","index":N,"delta":{"type":"<deltaType>","<field>":"<escaped>"}}`
     * without a JsonObject map. JSON string escaping is applied to [value] only.
     *
     * UNGUARDED, and named for the frame it writes rather than for the path it serves — it holds no
     * block-pairing state and cannot tell a legal delta from wire corruption. Call it ONLY through
     * [WireBlockWriter.hotDelta], which carries the open-block guard beside the `open` set it reads
     * (L3 block-pairing stays a property of the object that owns the state). Nothing in Kotlin's
     * visibility model can narrow this below module-`internal`; the guard being a choke point one
     * level up, rather than copied per delta shape, is what keeps an unpaired delta off the wire.
     */
    internal suspend fun writeDeltaFrame(
        index: WireBlockIndex,
        deltaType: String,
        field: String,
        value: String,
        visible: Boolean = false,
    ) {
        // Assemble the WHOLE frame directly into the reused frameBuf — one toString() per token, no
        // throwaway builder/String (the old path built the payload in a fresh buildString THEN copied
        // it into frameBuf and toString()'d again — two Strings/token on the hottest path, defeating
        // the "one reused StringBuilder" this file's header promises).
        frameBuf.setLength(0)
        frameBuf.append("event: content_block_delta\ndata: {\"type\":\"content_block_delta\",\"index\":")
            .append(index.value)
            .append(",\"delta\":{\"type\":\"")
            .append(deltaType)
            .append("\",\"")
            .append(field)
            .append("\":\"")
        // HD-20: appendJsonEscaped's StringBuilder receiver became its first parameter, so the
        // fluent chain breaks here. Same builder, same order, same bytes — only the call shape moved.
        escaper.appendJsonEscaped(frameBuf, value)
        frameBuf.append("\"}}\n\n")
        // The frame's facts ride with it, so the client channel's pacer, splitter and delivery observer do not
        // decode the frame to learn what this writer already knew.
        val shape = when {
            !visible -> DeltaShape.HIDDEN
            value.isEmpty() -> DeltaShape.EMPTY
            else -> DeltaShape.ARRIVING
        }
        val contentKind = if (value.isEmpty()) {
            null
        } else {
            when (deltaType) {
                "text_delta" -> "text"
                "thinking_delta" -> "reasoning"
                "input_json_delta" -> "tool"
                else -> null
            }
        }
        write.delta(
            frameBuf.toString(),
            DeltaFacts(
                shape = shape,
                contentKind = contentKind,
                blockIndex = index.value,
                deltaType = deltaType,
                field = field,
                value = value,
            ),
        )
    }
}
