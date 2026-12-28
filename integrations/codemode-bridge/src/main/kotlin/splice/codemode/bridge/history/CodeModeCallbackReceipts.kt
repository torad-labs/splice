package splice.codemode.bridge.history

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import splice.codemode.bridge.CodeModeRunContext
import splice.core.perf.InputItemDigests
import splice.core.util.JsonScalars

/** Proof retained independently of execution-record TTL. The full original callback remains in the client prefix. */
@Serializable
internal data class CodeModeCallbackReceipt(
    val callDigest: String,
    val outputDigest: String,
    val media: List<JsonElement>,
    val isError: Boolean,
)

internal data class CodeModeCallbackProof(
    val verified: Set<String> = emptySet(),
    val candidates: Set<String> = emptySet(),
    val errors: Map<String, Boolean> = emptyMap(),
)

internal object CodeModeCallbackReceipts {
    fun proof(context: CodeModeRunContext): CodeModeCallbackProof = CodeModeCallbackProof(
        context.turn.rendering.verifiedCleared.values.flatten().toSet(),
        context.turn.rendering.clearedCallbacks.keys,
        context.turn.toolResults.groupBy { it.id }.mapNotNull { (id, results) ->
            results.singleOrNull()?.let { id to it.isError }
        }.toMap(),
    )

    fun capture(
        context: CodeModeRunContext,
        covered: List<JsonElement>,
        inherited: Map<String, CodeModeCallbackReceipt>,
    ): Map<String, CodeModeCallbackReceipt> {
        // Every receipt requires a current result. Without one, neither history scan can admit a receipt.
        if (context.turn.toolResults.isEmpty()) return emptyMap()
        val calls = items(covered, "function_call")
        val outputs = items(covered, "function_call_output")
        val results = context.turn.toolResults.groupBy { it.id }
        val matched = calls.keys.filter { id ->
            calls.getValue(id).size == 1 && outputs[id]?.size == 1 && results[id]?.size == 1
        }
        if (matched.isEmpty()) return emptyMap()
        val rendering = context.turn.rendering
        // A cleared prefix may borrow outputs from an earlier ledger entry. Keep those out of the request memo.
        val digests = context.client?.digests?.takeIf {
            rendering.clearedCallbacks.isEmpty() && rendering.verifiedCleared.isEmpty()
        } ?: InputItemDigests()
        val callDigests = digests.hexItems(matched.map { calls.getValue(it).single() })
        val outputDigests = digests.hexItems(matched.map { outputs.getValue(it).single() })
        return matched.mapIndexed { index, id ->
            val prior = inherited[id]
            val media = if (id in rendering.clearedCallbacks && prior != null) {
                prior.media
            } else {
                rendering.media[id].orEmpty()
            }
            id to CodeModeCallbackReceipt(
                callDigests[index],
                outputDigests[index],
                media,
                results.getValue(id).single().isError,
            )
        }.toMap()
    }

    fun items(input: List<JsonElement>, type: String): Map<String, List<JsonObject>> =
        input.filterIsInstance<JsonObject>().filter { JsonScalars.str(it, "type") == type }
            .groupBy { JsonScalars.str(it, "call_id").orEmpty() }
}
