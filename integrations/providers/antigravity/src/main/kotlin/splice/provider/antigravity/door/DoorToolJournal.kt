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

/** Private write-ahead receipts scoped to a single user request, tool surface and transcript.
 * A retry may have new tool ids, so match the nth call with these arguments, never a name alone. */
internal class DoorToolJournal(root: Path?, private val recovery: DoorReceiptRecovery = DoorReceiptRecovery(root)) {
    private val digests = DoorDigests()
    private val positions = mutableMapOf<String, Int>()
    private val started = mutableMapOf<String, String>()
    private val supplied = mutableSetOf<String>()
    private var path: Path? = null
    private val records = linkedMapOf<String, JsonObject>()
    private var current: ReceiptKey? = null
    private var published = false

    fun open(ask: DoorAgyAsk) {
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
            if (records.isNotEmpty()) save() else migrate(ask, key)
        }
        // Cold replay already includes earlier user text present in the supplied transcript.
        for ((id, record) in records) {
            val size = JsonScalars.int(record, "length") ?: continue
            if (id == "steer-" + digests.of(key.prefix.take(size))) supplied += id
        }
    }

    private fun migrate(ask: DoorAgyAsk, key: ReceiptKey) {
        val prior = recovery.legacy(ask, key) ?: return
        records.putAll(recovery.read(checkNotNull(recovery.file(prior))))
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

    fun settled() {
        if (published) current?.let(recovery::settled)
        published = false
    }

    fun uncertainty(): String? {
        val calls = records.values.filter { "name" in it && RESULT_KEY !in it }
        if (calls.isEmpty()) return null
        val names = calls.joinToString { "${JsonScalars.str(it, "name")} (${JsonScalars.str(it, "id")})" }
        return "[Splice] The outcome of $names is unknown. I’m keeping the request and guarding against a repeat.\n"
    }

    /** A verified automatic retry starts at the first occurrence of each action. Preserve pending
     * calls, known outcomes, and which user messages have already been supplied to this owner. */
    fun rewindForRecovery() {
        positions.clear()
    }

    /** Record intent before dispatch. Never guess that a missing callback means the operation failed. */
    fun begin(call: BridgedToolCall): BridgedToolResult? {
        val args = DoorAgyRequestParser.orderedObject(call.input)
        val action = digests.of(listOf(call.name, JsonWire.string(args)))
        val ordinal = positions.getOrDefault(action, 0)
        val slot = "$action-$ordinal"
        val saved = records[slot]
        if (saved != null) {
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

    fun withAttachments(results: List<BridgedToolResult>): List<BridgedToolResult> {
        val last = results.lastOrNull() ?: return results
        val images = messages().flatMap { DoorToolResults().items(it) }.filter {
            JsonScalars.str(it, ASK_TYPE) == "image"
        }
        if (images.isEmpty()) return results
        return results.dropLast(1) + last.copy(content = last.content + images)
    }

    fun replay(ask: DoorAgyAsk): DoorAgyAsk {
        val extra = messages()
        if (extra.isEmpty()) return ask
        val blocks = listOf(ask.latestUserContent, JsonPrimitive(STEER)) + extra
        return ask.copy(
            latestUserContent = JsonArray(
                blocks.flatMap { block ->
                    when (block) {
                        is JsonArray -> block
                        is JsonObject -> listOf(block)
                        is JsonPrimitive -> listOf(DoorToolRpc.text(block.content))
                    }
                },
            ),
        )
    }

    // Suppress repeats on this owner. A cold replacement still needs the unacknowledged messages.
    fun markMessagesSupplied() {
        records.forEach { (id, entry) -> if ("message" in entry) supplied += id }
    }

    private fun messages() = records.filterKeys { it !in supplied }.values.mapNotNull { it["message"] }

    /** The client has continued from the preceding answer, so no retry of that answer is outstanding. */
    fun acknowledged() {
        settled()
        path?.let { Files.deleteIfExists(it) }
        path = null
        records.clear()
    }
}

private const val STEER = "Additional user messages received while the tool was running:"

private const val RESULT_KEY = "result"
