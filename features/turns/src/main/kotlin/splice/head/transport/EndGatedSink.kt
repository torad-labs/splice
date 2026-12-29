// The one gate for an attempt whose answer comes another way: a stream torn before the client saw it (RoundEnd) and a
// websocket round served again over SSE (SseReserve). The translator still sees its flow end and writes on the way
// out: it flushes what it was holding (tool calls, a reasoning heading) and closes its blocks. None of that may reach
// the client, which the other answer serves whole.
package splice.head.transport

import kotlinx.serialization.json.JsonObject
import splice.core.index.WireBlockIndex
import splice.upstream.sse.WireSink

/** What knows how one attempt ended. */
internal interface AttemptEnd {
    /** The attempt is over, and its answer comes another way. */
    val over: Boolean
}

/** Writes once the attempt is [AttemptEnd.over] go nowhere: an opener answers with an index no later write can name.
 *  Until then every write reaches [inner] unchanged. */
internal class EndGatedSink(private val inner: WireSink, private val attempt: AttemptEnd) : WireSink by inner {
    private val notOpened = WireBlockIndex(-1)

    override suspend fun openText(): WireBlockIndex = if (attempt.over) notOpened else inner.openText()

    override suspend fun openThinking(): WireBlockIndex = if (attempt.over) notOpened else inner.openThinking()

    override suspend fun openTool(id: String, name: String): WireBlockIndex =
        if (attempt.over) notOpened else inner.openTool(id, name)

    override suspend fun openRawBlock(contentBlock: JsonObject): WireBlockIndex? =
        if (attempt.over) notOpened else inner.openRawBlock(contentBlock)

    override suspend fun textDelta(index: WireBlockIndex, text: String) {
        if (!attempt.over) inner.textDelta(index, text)
    }

    override suspend fun thinkingDelta(index: WireBlockIndex, thinking: String) {
        if (!attempt.over) inner.thinkingDelta(index, thinking)
    }

    override suspend fun signatureDelta(index: WireBlockIndex, signature: String) {
        if (!attempt.over) inner.signatureDelta(index, signature)
    }

    override suspend fun inputJsonDelta(index: WireBlockIndex, partialJson: String) {
        if (!attempt.over) inner.inputJsonDelta(index, partialJson)
    }

    override suspend fun rawDelta(index: WireBlockIndex, delta: JsonObject) {
        if (!attempt.over) inner.rawDelta(index, delta)
    }

    override suspend fun addTextBlock(text: String) {
        if (!attempt.over) inner.addTextBlock(text)
    }

    override suspend fun addRedactedThinking(data: String) {
        if (!attempt.over) inner.addRedactedThinking(data)
    }

    override suspend fun closeBlock(index: WireBlockIndex) {
        if (!attempt.over) inner.closeBlock(index)
    }

    override suspend fun closeAll() {
        if (!attempt.over) inner.closeAll()
    }
}
