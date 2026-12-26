package desktoppeers

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import splice.modes.api.ModeStore

/** Reading is not acknowledgement. Only acknowledge the exact page the model has had a chance to see. */
internal class Mailbox(private val route: MailRoute) {
    private val messageId = Regex("[A-Za-z0-9][A-Za-z0-9._:-]{0,127}")
    private val local = Regex("[A-Za-z0-9_-]{1,128}")
    private val directoryFields = setOf(PEER_ID, "displayName", "transport")
    private val receiptFields = setOf("msgId", "status", "outcome", "at", "to")

    fun pending(project: Project, store: ModeStore): Boolean =
        messages(project, store, 1).isNotEmpty()

    fun answer(project: Project, store: ModeStore, input: JsonObject): JsonObject {
        fun id() = Fields.text(input, "id")?.takeIf(messageId::matches) ?: throw MailFailure("Supply a send id")
        return when (Fields.text(input, "action")?.trim()?.lowercase()) {
            "list" -> buildJsonObject {
                put("self", project.name)
                put("peers", peers(project))
            }
            "send" -> send(project, input, id())
            "status" -> receipt(route.call(project, "/self/sent/${id()}", null))
            "inbox" -> read(project, store)
            "ack" -> acknowledge(project, store, input)
            else -> throw MailFailure("Choose list, send, status, inbox or ack")
        }
    }

    private fun peers(project: Project): JsonArray =
        JsonArray(directory(project).map { row -> JsonObject(row.filterKeys(directoryFields::contains)) })

    private fun directory(project: Project): List<JsonObject> {
        val rows = route.call(project, "", null).getValue("peers").jsonArray
        return rows.map { it.jsonObject }.filter {
            it["pid"]?.jsonPrimitive?.longOrNull != null && it["alive"] == JsonPrimitive(true) &&
                it["transport"] != JsonPrimitive("session-only") &&
                Fields.text(it, PEER_ID)?.matches(local) == true
        }
    }

    private fun send(project: Project, input: JsonObject, id: String): JsonObject {
        val requested = Fields.text(input, "to")?.trim().orEmpty()
        val text = Fields.text(input, "text")?.takeIf(String::isNotBlank) ?: throw MailFailure("Supply message text")
        val target = recipient(project, requested)
        val payload = buildJsonObject {
            put("id", id)
            put("to", target.getValue(PEER_ID))
            put("text", text)
            put("pid", target.getValue("pid"))
        }
        return receipt(route.call(project, "/self/send", payload))
    }

    private fun recipient(project: Project, requested: String): JsonObject {
        if (requested.isEmpty() || '@' in requested) throw MailFailure("Use a local peer ID or name from list")
        val peers = directory(project)
        val ids = peers.filter { Fields.text(it, PEER_ID) == requested }
        val matches = ids.ifEmpty { peers.filter { Fields.text(it, "displayName") == requested } }
        val choices = matches.ifEmpty { peers }.mapNotNull { Fields.text(it, PEER_ID) }.sorted()
        return matches.singleOrNull() ?: throw MailFailure(
            when {
                choices.isEmpty() -> "No live peer inbox. Start a session, then retry this send with the same ID."
                matches.isEmpty() -> "No live match. Ask which peer to use: " + choices.joinToString()
                else -> "Several peers match. Ask which ID to use: " + choices.joinToString()
            },
        )
    }

    private fun receipt(reply: JsonObject): JsonObject = JsonObject(reply.filterKeys(receiptFields::contains))

    private fun messages(project: Project, store: ModeStore, limit: Int): JsonArray {
        val after = store.read(project.name)?.toLong() ?: 0L
        val page = route.call(project, "/self/inbox?kinds=message&after=$after&limit=$limit", null)
        val items = page.getValue("items").jsonArray.map { it.jsonObject }
        return JsonArray(
            items.map { item ->
                val sender = item.getValue("from").jsonObject
                val verified = Fields.text(item, "auth") == "token" && Fields.text(sender, "check") == "registered"
                buildJsonObject {
                    put("seq", item.getValue("seq"))
                    put("verified", verified)
                    if (verified) {
                        put("from", sender.getValue("name"))
                        put("text", item.getValue("text"))
                        put("id", item.getValue("id"))
                    }
                }
            },
        )
    }

    private fun read(project: Project, store: ModeStore): JsonObject {
        val page = messages(project, store, PAGE_SIZE)
        val last = page.lastOrNull()?.jsonObject?.getValue("seq")?.jsonPrimitive?.long
        if (last != null) store.write(project.name + "-page", last.toString())
        return buildJsonObject { put("messages", page) }
    }

    @Synchronized
    private fun acknowledge(project: Project, store: ModeStore, input: JsonObject): JsonObject {
        val through = readSequence(input, store, project)
        val result = route.call(project, "/self/inbox/ack", buildJsonObject { put("through", through) })
        if (result.getValue("read").jsonPrimitive.long < through) throw MailFailure("Inbox changed; read again")
        store.write(project.name, through.toString())
        return buildJsonObject { put("acknowledged", through) }
    }

    private fun readSequence(input: JsonObject, store: ModeStore, project: Project): Long {
        val through = (input["through"] as? JsonPrimitive)?.longOrNull?.takeIf { it > 0 }
        val page = store.read(project.name + "-page") ?: throw MailFailure("Read inbox before acknowledging mail")
        if (through == null || page != through.toString()) {
            throw MailFailure("Last page ended at $page. Confirm you read it before using through=$page.")
        }
        return through
    }
}

// why: bound each inbox tool result to four journal messages.
private const val PAGE_SIZE = 4

private const val PEER_ID = "peerId"
