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
    private val messageId = Regex("[A-Za-z0-9][A-Za-z0-9_-]{0,95}")
    private val local = Regex("[a-z][a-z0-9-]{1,31}")
    private val directoryFields = setOf("peerId", "displayName", "transport")
    private val receiptFields = setOf("msgId", "status", "outcome", "at", "to")

    fun pending(project: Project, store: ModeStore): Boolean =
        messages(project, store, 1).isNotEmpty()

    fun answer(project: Project, store: ModeStore, input: JsonObject): JsonObject {
        fun id() = Fields.text(input, "id")?.takeIf(messageId::matches) ?: throw MailFailure("Supply a send id")
        return when (Fields.text(input, "action")) {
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
                Fields.text(it, "peerId")?.matches(local) == true
        }
    }

    private fun send(project: Project, input: JsonObject, id: String): JsonObject {
        val to = Fields.text(input, "to")?.takeIf(local::matches)?.takeUnless { it == project.name }
        val text = Fields.text(input, "text")?.takeIf(String::isNotBlank) ?: throw MailFailure("Supply message text")
        val target = directory(project).singleOrNull { Fields.text(it, "peerId") == to }
        if (to == null || target == null) {
            throw MailFailure("Choose another live peer from list")
        }
        val payload = buildJsonObject {
            put("id", id)
            put("to", to)
            put("text", text)
            put("pid", target.getValue("pid"))
        }
        return receipt(route.call(project, "/self/send", payload))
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
        val through = (input["through"] as? JsonPrimitive)?.longOrNull?.takeIf { it > 0 }
        if (through == null || store.read(project.name + "-page") != through.toString()) {
            throw MailFailure("Read inbox first and ack its last sequence")
        }
        val result = route.call(project, "/self/inbox/ack", buildJsonObject { put("through", through) })
        if (result.getValue("read").jsonPrimitive.long < through) throw MailFailure("Inbox changed; read again")
        store.write(project.name, through.toString())
        return buildJsonObject { put("acknowledged", through) }
    }
}

// why: bound each inbox tool result to four journal messages.
private const val PAGE_SIZE = 4
