package splice.codemode.bridge.clientscripts

import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import splice.codemode.bridge.CodexCodeModeBridge
import splice.codemode.bridge.UnscriptedTools
import splice.codemode.bridge.callbacks.CodeModeClientResults
import splice.core.util.HandledFailures
import splice.core.wire.ContentBlock
import splice.core.wire.TextBlock
import splice.core.wire.ToolResultBlock
import splice.upstream.codemode.CodeModeFoundTool
import splice.upstream.codemode.CodeModeResult

/** What the script and the model get from one nested answer: the script's value, and the images and documents as the
 *  model sees them beside the script's output, both as the ordinary path renders them. */
internal data class ClientScriptValue(val value: CodeModeResult, val media: List<JsonElement>)

internal class ClientScriptResults(private val json: Json, private val rendering: CodeModeClientResults) {
    private val unscripted = UnscriptedTools()

    fun read(result: ClientScriptResult, turn: CodexCodeModeBridge.Turn): ClientScriptValue {
        val loaded = result.loaded.map { name ->
            unscripted.found(name) ?: CodeModeFoundTool(name, turn.descriptions[name] ?: DECLARED_AFTER)
        }
        val text = if (loaded.isEmpty()) result.text else loaded.joinToString("") { it.text }
        val content = listOf(TextBlock(text)).filter { it.text.isNotEmpty() || result.media.isEmpty() } +
            result.media.mapNotNull(::block)
        val block = ToolResultBlock(result.id, content, result.isError)
        return ClientScriptValue(rendering.value(block).copy(loaded = loaded), rendering.media(block))
    }

    private fun block(media: JsonObject): ContentBlock? = try {
        json.decodeFromJsonElement(ContentBlock.serializer(), media)
    } catch (failure: SerializationException) {
        HandledFailures.record("codemode.clientScripts.media", failure)
        null
    }
}

// Claude Code sends the schema with its next request, which the model's next step reads (ClientScriptLoader).
private const val DECLARED_AFTER =
    "Its declaration comes after this script's output, and the next script can call it."
