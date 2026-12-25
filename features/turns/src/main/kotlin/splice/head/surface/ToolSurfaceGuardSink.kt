package splice.head.surface

import kotlinx.serialization.json.JsonObject
import splice.core.index.WireBlockIndex
import splice.core.parse.lenientJson
import splice.core.turn.ActiveToolSurface
import splice.core.turn.DisallowedToolCallMode
import splice.core.util.JsonScalars
import splice.upstream.sse.SourceFrameAction
import splice.upstream.sse.WireSink

/** Per post. Rejected calls never allocate a client index, even on native Messages frames. */
internal class ToolSurfaceGuardSink(
    private val client: WireSink,
    private val surface: ActiveToolSurface,
    val calls: GuardedCalls = GuardedCalls(surface),
    private val source: JsonObject? = null,
) : WireSink by client {
    override suspend fun withSourceFrame(event: JsonObject, action: SourceFrameAction) {
        val block = event["content_block"] as? JsonObject
        // The router still needs each event to maintain its source indices and usage. Keep the native
        // envelope away from the client, and check the dialect's restored (unshortened) name as well.
        if (calls.hiddenFrame(event, block)) {
            action.deliver(ToolSurfaceGuardSink(client, surface, calls, block))
        } else {
            client.withSourceFrame(event) { wire ->
                action.deliver(ToolSurfaceGuardSink(wire, surface, calls, block))
            }
        }
    }

    override suspend fun openTool(id: String, name: String): WireBlockIndex {
        if (!surface.policy.isToolAllowed(name)) return calls.hide(id, name, source)
        calls.visibleTool = true
        return client.openTool(id, name)
    }

    override suspend fun openRawBlock(contentBlock: JsonObject): WireBlockIndex? {
        calls.resultOfHiddenCall(contentBlock)?.let { return it }
        val name = JsonScalars.strOrEmpty(contentBlock["name"])
        if (calls.blocked(contentBlock)) {
            return calls.hide(JsonScalars.strOrEmpty(contentBlock["id"]), name, contentBlock)
        }
        calls.visible = true
        if (JsonScalars.str(contentBlock, "type") == GUARDED_TOOL_USE) calls.visibleTool = true
        return client.openRawBlock(contentBlock)
    }

    override suspend fun openText(): WireBlockIndex = client.openText().also { calls.visible = true }
    override suspend fun openThinking(): WireBlockIndex = client.openThinking().also { calls.visible = true }

    override suspend fun addTextBlock(text: String) {
        calls.visible = true
        client.addTextBlock(text)
    }

    override suspend fun addRedactedThinking(data: String) {
        calls.visible = true
        client.addRedactedThinking(data)
    }

    override suspend fun inputJsonDelta(index: WireBlockIndex, partialJson: String) {
        val hidden = calls.hidden[index.value]
        if (hidden != null) hidden.append(partialJson) else client.inputJsonDelta(index, partialJson)
    }

    override suspend fun rawDelta(index: WireBlockIndex, delta: JsonObject) {
        if (index.value !in calls.hidden) client.rawDelta(index, delta)
    }

    override suspend fun textDelta(index: WireBlockIndex, text: String) {
        if (index.value !in calls.hidden) client.textDelta(index, text)
    }

    override suspend fun thinkingDelta(index: WireBlockIndex, thinking: String) {
        if (index.value !in calls.hidden) client.thinkingDelta(index, thinking)
    }

    override suspend fun signatureDelta(index: WireBlockIndex, signature: String) {
        if (index.value !in calls.hidden) client.signatureDelta(index, signature)
    }

    override suspend fun closeBlock(index: WireBlockIndex) {
        if (index.value !in calls.hidden) client.closeBlock(index)
    }

    override fun roundBegins() {
        calls.roundBegins()
        client.roundBegins()
    }

    override fun discard() {
        calls.discard()
        client.discard()
    }

    override suspend fun relayEvent(event: JsonObject, index: WireBlockIndex?) {
        val block = event["content_block"] as? JsonObject
        if (index?.value !in calls.hidden && !calls.hiddenFrame(event, block)) client.relayEvent(event, index)
    }
}

internal class GuardedCalls(private val surface: ActiveToolSurface) {
    private val hiddenSources = mutableSetOf<Int>()
    val hidden = mutableMapOf<Int, DeniedTool>()
    var visible = false
    var visibleTool = false
    val shown: Boolean get() = visible || visibleTool
    private var settledHidden = 0
    private var settledVisible = false
    private var settledVisibleTool = false

    /** One post can span several source rounds in code mode: what the earlier ones did stands. */
    fun roundBegins() {
        settledHidden = hidden.size
        settledVisible = visible
        settledVisibleTool = visibleTool
    }

    /** A torn attempt's calls go with its draft. [hide] numbers calls upward from Int.MIN_VALUE. */
    fun discard() {
        hiddenSources.clear()
        hidden.keys.removeAll { it >= Int.MIN_VALUE + settledHidden }
        visible = settledVisible
        visibleTool = settledVisibleTool
    }

    fun hiddenFrame(event: JsonObject, block: JsonObject?): Boolean {
        val index = JsonScalars.int(event, "index") ?: return false
        if (block != null) {
            if (blocked(block) || resultOfHiddenCall(block) != null) {
                hiddenSources.add(index)
            } else {
                hiddenSources.remove(index)
            }
        }
        return index in hiddenSources
    }

    // Native server / MCP results are separate blocks, but belong to the call we just withheld.
    fun resultOfHiddenCall(block: JsonObject): WireBlockIndex? {
        val id = JsonScalars.str(block, "tool_use_id") ?: return null
        return hidden.entries.firstOrNull { it.value.id == id }?.let { WireBlockIndex(it.key) }
    }

    fun blocked(block: JsonObject): Boolean {
        val name = JsonScalars.strOrEmpty(block["name"])
        val server = JsonScalars.str(block, "server_name")
        return when (JsonScalars.str(block, "type")) {
            GUARDED_TOOL_USE, "server_tool_use" -> !surface.policy.isToolAllowed(name)
            "mcp_tool_use" -> server == null || !surface.policy.isMcpToolAllowed(server, name)
            else -> false
        }
    }

    fun hide(id: String, name: String, block: JsonObject? = null): WireBlockIndex {
        val mode = surface.policy.disallowedCallMode
        surface.events?.onDisallowedToolCall(mode)
        val index = Int.MIN_VALUE + hidden.size
        val replay = mode == DisallowedToolCallMode.RETURN_TOOL_ERROR &&
            (block == null || JsonScalars.str(block, "type") == GUARDED_TOOL_USE)
        hidden[index] = DeniedTool(id, name, replay, block?.get("input") as? JsonObject)
        return WireBlockIndex(index)
    }
}

internal class DeniedTool(val id: String, val name: String, replay: Boolean, private val initial: JsonObject?) {
    val detail: String get() = "Tool '$name' is disallowed by active session tool-surface policy."
    private var input = if (replay && id.isNotBlank()) StringBuilder() else null

    fun append(chunk: String) {
        val text = input ?: return
        if (chunk.length > MAX_REPLAY_CHARS - text.length) input = null else text.append(chunk)
    }

    fun arguments(): JsonObject? {
        val text = input ?: return null
        if (text.isEmpty()) return initial ?: JsonObject(emptyMap())
        return JsonScalars.objectOrNull(lenientJson, text.toString())
    }
}

private const val GUARDED_TOOL_USE = "tool_use"

// Bound arguments retained for a denied call; an oversized exchange cannot be replayed safely.
private const val MAX_REPLAY_CHARS = 256 * 1024
