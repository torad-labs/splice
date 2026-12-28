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
import java.util.UUID

/** Reading is not acknowledgement. Only acknowledge messages on a page the model has had a chance to see. */
internal class Mailbox(private val route: MailRoute) {
    private val messageId = Regex("[A-Za-z0-9][A-Za-z0-9._:-]{0,127}")
    private val local = Regex("[A-Za-z0-9_-]{1,128}")
    private val projectId = Regex("dp-[0-9a-f]{28}")
    private val senderId = Regex("[A-Za-z0-9_.@-]+")
    private val displayName = "displayName"
    private val directoryFields = setOf(PEER_ID, displayName, "transport")
    private val receiptFields = setOf("msgId", "status", "outcome", "at", "to", "reason", "receipt")

    fun pending(project: Project, store: ModeStore): Boolean =
        messages(project, store, 1).isNotEmpty()

    private fun id(input: JsonObject): String =
        Fields.text(input, "id")?.takeIf(messageId::matches) ?: throw MailFailure("Supply a send id")

    fun answer(project: Project, store: ModeStore, input: JsonObject): JsonObject {
        return when (Fields.text(input, "action")?.trim()?.lowercase()) {
            "list" -> buildJsonObject {
                put("self", project.name)
                put("peers", peers(project))
            }
            "send" -> send(project, input, if ("id" in input) id(input) else UUID.randomUUID().toString())
            "status" -> receipt(route.call(project, "/self/sent/${id(input)}", null))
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
        val target = if ('@' in requested) null else recipient(project, requested)
        val payload = buildJsonObject {
            put("id", id)
            put("to", target?.getValue(PEER_ID) ?: JsonPrimitive(requested))
            put("text", text)
            target?.let { put("pid", it.getValue("pid")) }
        }
        return deliver(project, payload, id)
    }

    private fun deliver(project: Project, payload: JsonObject, id: String): JsonObject {
        return try {
            receipt(route.call(project, "/self/send", payload))
        } catch (failure: MailFailure) {
            throw failedSend(id, failure.message.orEmpty(), failure)
        } catch (failure: java.io.IOException) {
            throw failedSend(id, failure.javaClass.simpleName, failure)
        }
    }

    private fun failedSend(id: String, reason: String, failure: java.io.IOException) =
        MailFailure("Send ID $id: $reason. Check status before resending.", failure)

    private fun recipient(project: Project, requested: String): JsonObject? {
        if (requested.isEmpty()) throw MailFailure("Choose a recipient with list")
        val peers = directory(project)
        val ids = peers.filter { Fields.text(it, PEER_ID) == requested }
        // The daemon discovers an unlisted Project by its full ID. Never substitute a lookalike display name.
        if (ids.isEmpty() && projectId.matches(requested)) return null
        val exact = ids.ifEmpty { peers.filter { Fields.text(it, displayName) == requested } }
        val matches = exact
            .ifEmpty { peers.filter { Fields.text(it, PEER_ID).equals(requested, ignoreCase = true) } }
            .ifEmpty { peers.filter { Fields.text(it, displayName).equals(requested, ignoreCase = true) } }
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
        val page = route.call(project, "/self/inbox?kinds=message&after=$after&limit=$limit&unread=true", null)
        val readCursor = page["read"]?.jsonPrimitive?.longOrNull ?: 0L
        val floor = maxOf(after, readCursor)
        val items = page.getValue("items").jsonArray
            .map { it.jsonObject }
            .filter { (it["seq"]?.jsonPrimitive?.longOrNull ?: 0L) > floor }
        return JsonArray(items.map(::message))
    }

    private fun message(item: JsonObject): JsonObject {
        val sender = item.getValue("from").jsonObject
        val verified = Fields.text(item, "auth") == "token" && Fields.text(sender, "check") == "registered"
        return buildJsonObject {
            put("seq", item.getValue("seq"))
            put("verified", verified)
            if (verified) {
                val name = Fields.text(sender, "name")
                val peer = Fields.text(sender, "claimedName")?.takeIf(senderId::matches)
                put("from", peer ?: name ?: Fields.text(sender, "sessionId"))
                if (peer != null && peer != name) name?.let { put(displayName, it) }
                put("text", item.getValue("text"))
                put("id", item.getValue("id"))
            }
        }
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
        val prior = store.read(project.name)?.toLong() ?: 0L
        if (through <= prior) return buildJsonObject { put("acknowledged", prior) }
        val result = route.call(project, "/self/inbox/ack", buildJsonObject { put("through", through) })
        if (result.getValue("read").jsonPrimitive.long < through) throw MailFailure("Inbox changed; read again")
        store.write(project.name, through.toString())
        return buildJsonObject { put("acknowledged", through) }
    }

    private fun readSequence(input: JsonObject, store: ModeStore, project: Project): Long {
        val through = (input["through"] as? JsonPrimitive)?.longOrNull?.takeIf { it > 0 }
        val page = store.read(project.name + "-page")?.toLong() ?: throw MailFailure("Read inbox before ack")
        if ("through" !in input) return page
        if (through == null || through > page) {
            throw MailFailure("Read through $page. Read the next page before acknowledging more.")
        }
        return through
    }
}

// why: bound each inbox tool result to four journal messages.
private const val PAGE_SIZE = 4

private const val PEER_ID = "peerId"
