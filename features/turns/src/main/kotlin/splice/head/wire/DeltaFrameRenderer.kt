// NEW: the bytes of one hand-built content_block_delta frame, shared by the whole-delta writer (SseFrameWriter) and
// the slices of a large one (VisibleDeltaSlices), so a sliced delta cannot drift from an unsliced one.
package splice.head.wire

/** Appends a complete delta frame to a builder its caller owns; only the value is JSON-escaped. */
internal class DeltaFrameRenderer {
    private val escaper = JsonStringEscaper()

    fun appendFrame(sink: StringBuilder, blockIndex: Int, deltaType: String, field: String, value: String) {
        sink.append("event: content_block_delta\ndata: {\"type\":\"content_block_delta\",\"index\":")
            .append(blockIndex)
            .append(",\"delta\":{\"type\":\"")
            .append(deltaType)
            .append("\",\"")
            .append(field)
            .append("\":\"")
        escaper.appendJsonEscaped(sink, value)
        sink.append("\"}}\n\n")
    }
}
