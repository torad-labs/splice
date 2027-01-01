package splice.provider.antigravity.door

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import splice.core.util.JsonScalars
import splice.core.util.JsonWire
import splice.storage.io.SecureFile
import java.nio.file.Files
import java.nio.file.Path

/** Private write-ahead receipts scoped to a single user request and transcript.
 * A retry may have new tool ids, so match the nth call with these arguments, never a name alone. */
internal class DoorToolJournal(root: Path?, private val recovery: DoorReceiptRecovery = DoorReceiptRecovery(root)) {
    private val digests = DoorDigests()
    private val positions = mutableMapOf<String, Int>()
    private val started = mutableMapOf<String, String>()
    private val supplied = mutableSetOf<String>()
    private var path: Path? = null
    private val records = linkedMapOf<String, JsonObject>()
    private var current: ReceiptKey? = null
    private var report: DoorThreadReport? = null
    private var published = false
    private var contracts = emptyMap<String, String>()

    fun offered(tools: List<AnthropicToolDef>) {
        contracts = tools.associate { it.name to digests.of(listOf(it.contract().toString())) }
    }

    fun open(ask: DoorAgyAsk) {
        offered(ask.tools)
        report = DoorThreadReport(ask)
        val key = recovery.key(ask)
        current = key
        published = false
        path = recovery.file(key)
        positions.clear()
        started.clear()
        supplied.clear()
        records.clear()
        val file = path
        if (file != null && Files.exists(file)) {
            published = true
            records.putAll(recovery.read(file))
        } else {
            records.putAll(recovery.restore(key))
            if (records.isNotEmpty()) save() else migrate(ask)
        }
        if (records.values.any { "message" in it }) report = null
        // Cold replay already includes earlier user text present in the supplied transcript.
        for ((id, record) in records) {
            val size = JsonScalars.int(record, "length") ?: continue
            if (id == "steer-" + digests.of(key.prefix.take(size))) supplied += id
        }
    }

    private fun migrate(ask: DoorAgyAsk) {
        val prior = recovery.legacy(ask) ?: return
        for ((id, entry) in recovery.read(checkNotNull(recovery.file(prior)))) {
            val contract = JsonScalars.str(entry, "name")?.let(contracts::get)
            records[id] = if (contract == null) entry else JsonObject(entry + (CONTRACT to JsonPrimitive(contract)))
        }
        save()
        // Publish the stable receipt and marker before retiring the old pending pointer.
        recovery.settled(prior)
    }

    private fun save() {
        val file = path
        if (file != null) {
            check(SecureFile.ownerOnlyDirectory(file.parent) == null) { "Cannot protect agy receipts" }
            // CREDENTIAL-WRITE-EXEMPT[2026-12-26]: conversation-local tool results, private like resume records.
            SecureFile.writeAtomic0600(file, JsonWire.string(JsonObject(records)))
        }
        recovery.remember(checkNotNull(current), records, published)
        published = true
    }

    /** Only a completed answer can outlive its reader. Bind it to the authenticated
     * client and the exact Desktop calls, even if the pending marker follows a new turn. */
    fun answered(client: String, ids: Set<String>, text: String) {
        if (ids.isEmpty() || text.isEmpty()) return
        records[PAUSED_ANSWER_RECORD] = buildJsonObject {
            put("owner", digests.of(listOf(client)))
            put("calls", JsonArray(ids.map { JsonPrimitive(it) }))
            put("text", text)
        }
        save()
    }

    fun staleResult() = DoorAgyTurnResult.Failed(
        "This tool result no longer matches the pending call. Return the result for the current tool.",
        invalidRequest = true,
    )

    fun recovered(ask: DoorAgyAsk): RecoveredAnswer? {
        val saved = records[PAUSED_ANSWER_RECORD] ?: return null
        val client = ask.clientSession ?: return RecoveredAnswer()
        val owner = JsonScalars.str(saved, "owner")
        val calls = (saved["calls"] as? JsonArray).orEmpty().mapNotNull { JsonScalars.str(it) }
        val returned = ask.trailingToolResults
        if (owner != digests.of(listOf(client))) return RecoveredAnswer()
        if (returned.any { it.toolUseId !in calls }) return RecoveredAnswer()
        finish(returned)
        return delivery(ask, calls, checkNotNull(JsonScalars.str(saved, "text")))
    }

    private fun delivery(ask: DoorAgyAsk, calls: List<String>, text: String): RecoveredAnswer {
        val waiting = records.values.any { pending(it) && JsonScalars.str(it, "id") in calls }
        if (waiting && ask.besideResults.isNotEmpty()) {
            queue(ask.copy(latestUserContent = JsonArray(ask.besideResults)))
        }
        val more = ask.besideResults.isNotEmpty() || pendingContent() != null
        return RecoveredAnswer(text, waiting, more)
    }

    /** No matching client or tool means a stale callback. Only an absent
     * checkpoint permits starting a fresh provider for a cold tool result. */
    inner class RecoveredAnswer(
        val text: String? = null,
        private val waiting: Boolean = false,
        more: Boolean = false,
    ) {
        val needsPrompt = !waiting && more

        fun deliver(state: DoorAgySessionState) = DoorAgyDispatch.Ready { sink ->
            if (text == null) {
                state.markDead()
                return@Ready staleResult()
            }
            if (waiting) {
                sink.onText("[Splice] Received the result. Still waiting for the remaining Desktop tools.")
            } else {
                sink.onText(text)
                settled()
            }
            state.markDead()
            DoorAgyTurnResult.Completed(false, false, 0, 0)
        }
    }

    fun settled() {
        if (records.remove(PAUSED_ANSWER_RECORD) != null) save()
        if (published) current?.let(recovery::settled)
        published = false
    }

    private fun pending(entry: JsonObject): Boolean = "name" in entry && RESULT_KEY !in entry

    fun uncertainty(): String? {
        val calls = records.values.filter(::pending)
        if (calls.isEmpty()) return null
        val names = calls.joinToString { "${JsonScalars.str(it, "name")} (${JsonScalars.str(it, "id")})" }
        return "[Splice] The outcome of $names is unknown. I’m keeping the request and guarding against a repeat.\n"
    }

    /** A correction starts after completed actions, even if an earlier retry rewound the cursor.
     * Each action has consecutive slots because an unresolved slot blocks the next occurrence. */
    fun checkpoint(): Map<String, Int> {
        report = null
        val start = records.asSequence().filter { RESULT_KEY in it.value }
            .groupingBy { it.key.substringBeforeLast('-') }.eachCount()
        rewindForRecovery(start)
        return start
    }

    fun rewindForRecovery(start: Map<String, Int>) {
        positions.clear()
        positions.putAll(start)
    }

    /** Select the exact arguments once, before both journaling and emitting the Desktop call.
     * A second request can use the last completed slot through the normal contract check. If
     * the most recent message wasn't an answer, allow the model to request more context. */
    fun forDesktop(call: BridgedToolCall): BridgedToolCall {
        val notice = report ?: return call
        val latest = notice.latest(call) ?: return call
        val action = action(latest, DoorAgyRequestParser.orderedObject(latest.input))
        val next = positions[action] ?: return latest
        val previous = records["$action-${next - 1}"] ?: return latest
        val items = previous[RESULT_KEY] as? JsonArray ?: return latest
        if (JsonScalars.str(previous, "error") != "false" || !notice.completed(items)) return call
        positions[action] = next - 1
        return latest
    }

    private fun action(call: BridgedToolCall, args: JsonObject): String =
        digests.of(listOf(call.name, JsonWire.string(args)))

    /** Record intent before dispatch. Never guess that a missing callback means the operation failed. */
    fun begin(call: BridgedToolCall): BridgedToolResult? {
        val args = DoorAgyRequestParser.orderedObject(call.input)
        val action = action(call, args)
        val ordinal = positions.getOrDefault(action, 0)
        val slot = "$action-$ordinal"
        val contract = contracts[call.name] ?: "undeclared"
        val saved = records[slot]
        if (saved != null) {
            if (JsonScalars.str(saved, CONTRACT) != contract) {
                val previous = JsonScalars.str(saved, "id")
                val message = "Earlier call $previous used a different tool contract. " +
                    "Check its outcome with the user before repeating it."
                return BridgedToolResult(call.id, listOf(DoorToolRpc.text(message)), true)
            }
            val items = (saved[RESULT_KEY] as? JsonArray)?.map { it as JsonObject }
            // An unresolved intent pins this occurrence through every retry, even with a new id.
            if (items != null) positions[action] = ordinal + 1
            val unknown = "Earlier call ${JsonScalars.str(saved, "id")} may already have run. " +
                "Confirm its outcome with the user before repeating it."
            return BridgedToolResult(
                call.id,
                items ?: listOf(DoorToolRpc.text(unknown)),
                items == null || JsonScalars.str(saved, "error") == "true",
            )
        }
        started[call.id] = action
        records[slot] = buildJsonObject {
            put("id", call.id)
            put("name", call.name)
            put("args", args)
            put(CONTRACT, contract)
        }
        save()
        return null
    }

    fun finish(results: List<BridgedToolResult>) {
        results.forEach(::record)
        if (results.isNotEmpty() && records.isNotEmpty()) save()
    }

    private fun record(result: BridgedToolResult) {
        val slot = records.entries.firstOrNull { JsonScalars.str(it.value, "id") == result.toolUseId } ?: return
        if (RESULT_KEY in slot.value) return
        // A result supplied on a new owner is still due for replay on that owner.
        started.remove(result.toolUseId)?.let { action ->
            positions[action] = positions.getOrDefault(action, 0) + 1
        }
        records[slot.key] = buildJsonObject {
            slot.value.forEach { (key, value) -> put(key, value) }
            put(RESULT_KEY, JsonArray(result.content))
            put("error", result.isError)
        }
    }

    fun queue(ask: DoorAgyAsk) {
        report = null
        val id = "steer-" + digests.of(ask.transcript.said)
        records[id] = buildJsonObject {
            put("message", ask.latestUserContent)
            put("length", ask.transcript.said.size)
        }
        save()
    }

    /** A human correction belongs to the next model call as user input. Only an image needs the
     * MCP response as its carrier. Never store a user's words in a replayable tool receipt. */
    fun pendingUsers(): List<String> = messages().map { message ->
        DoorToolResults().items(message).joinToString("\n") { item ->
            JsonScalars.str(item, ASK_TEXT) ?: "(image attached to the tool result)"
        }
    }.filter(String::isNotBlank)

    /** The old MCP call cannot carry new user input after an interrupt. */
    fun pendingContent(): JsonArray? {
        val blocks = messages().flatMap { block ->
            when (block) {
                is JsonArray -> block
                is JsonObject -> listOf(block)
                is JsonPrimitive -> listOf(DoorToolRpc.text(block.content))
            }
        }
        return if (blocks.isEmpty()) null else JsonArray(blocks)
    }

    fun withAttachments(results: List<BridgedToolResult>): List<BridgedToolResult> {
        val last = results.lastOrNull() ?: return results
        val images = messages().flatMap { DoorToolResults().items(it) }.filter {
            JsonScalars.str(it, ASK_TYPE) == "image"
        }
        if (images.isEmpty()) return results
        return results.dropLast(1) + last.copy(content = last.content + images)
    }

    fun replay(ask: DoorAgyAsk): DoorAgyAsk {
        val extra = pendingContent() ?: return ask
        val original = when (val content = ask.latestUserContent) {
            is JsonArray -> content
            is JsonObject -> listOf(content)
            is JsonPrimitive -> listOf(DoorToolRpc.text(content.content))
        }
        return ask.copy(latestUserContent = JsonArray(original + DoorToolRpc.text(STEER) + extra))
    }

    // Suppress repeats on this owner. A cold replacement still needs the unacknowledged messages.
    fun markMessagesSupplied() {
        records.forEach { (id, entry) -> if ("message" in entry) supplied += id }
    }

    private fun messages() = records.filterKeys { it !in supplied }.values.mapNotNull { it["message"] }

    /** A cancelled prompt can leave a local effect outstanding. Keep its receipt and marker
     * for the next matching transcript, just as on a cold restart. */
    fun acknowledged() {
        if (published && records.values.any(::pending)) return
        settled()
        path?.let { Files.deleteIfExists(it) }
        path = null
        records.clear()
    }
}

private const val STEER = "Additional user messages received while the tool was running:"

private const val CONTRACT = "contract"
private const val RESULT_KEY = "result"

private const val PAUSED_ANSWER_RECORD = "paused-answer"
