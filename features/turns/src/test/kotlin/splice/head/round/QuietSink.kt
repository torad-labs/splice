package splice.head.round

import splice.core.index.WireBlockIndex
import splice.upstream.sse.WireSink

/** A client that no block may be opened on: a round that would show it something fails. Everything else is let go. */
internal class QuietSink : WireSink {
    override suspend fun openText(): WireBlockIndex = error("unexpected sink write")
    override suspend fun openThinking(): WireBlockIndex = error("unexpected sink write")
    override suspend fun openTool(id: String, name: String): WireBlockIndex = error("unexpected sink write")
    override suspend fun textDelta(index: WireBlockIndex, text: String) = Unit
    override suspend fun thinkingDelta(index: WireBlockIndex, thinking: String) = Unit
    override suspend fun inputJsonDelta(index: WireBlockIndex, partialJson: String) = Unit
    override suspend fun closeBlock(index: WireBlockIndex) = Unit
    override suspend fun closeAll() = Unit
    override suspend fun addTextBlock(text: String) = Unit
    override suspend fun addRedactedThinking(data: String) = Unit
}
