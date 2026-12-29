// A client wire that keeps only the ids of the tool calls opened on it, for tests that answer those calls.
package splice.app.provider

import splice.core.index.WireBlockIndex
import splice.upstream.sse.WireSink

internal class RecordingToolSink : WireSink {
    val ids = mutableListOf<String>()
    override suspend fun openText() = WireBlockIndex(0)
    override suspend fun openThinking() = WireBlockIndex(0)
    override suspend fun openTool(id: String, name: String): WireBlockIndex {
        ids += id
        return WireBlockIndex(ids.lastIndex)
    }
    override suspend fun textDelta(index: WireBlockIndex, text: String) = Unit
    override suspend fun thinkingDelta(index: WireBlockIndex, thinking: String) = Unit
    override suspend fun inputJsonDelta(index: WireBlockIndex, partialJson: String) = Unit
    override suspend fun closeBlock(index: WireBlockIndex) = Unit
    override suspend fun closeAll() = Unit
    override suspend fun addTextBlock(text: String) = Unit
    override suspend fun addRedactedThinking(data: String) = Unit
}
