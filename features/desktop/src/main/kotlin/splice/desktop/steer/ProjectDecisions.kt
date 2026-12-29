package splice.desktop.steer

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import splice.core.config.UserHome
import splice.core.util.HandledFailures
import splice.core.util.JsonScalars
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path

private const val CHAT_PREFIX = 8
private const val ASK = "mcp__session_info__ask_decision"
private const val REQUEST = "mcp__session_info__request_decision"
private const val USER = "user"
private const val ASSISTANT = "assistant"

internal enum class CardState(val wire: String) {
    OPEN("open"),
    DESK("answered_at_desk"),
    ANSWERED("answered"),
    WITHDRAWN("withdrawn"),
    CHANGED("card_changed"),
    UNAVAILABLE("card_unavailable"),
}

/** Only complete ask/result and close/result pairs count. A press in the native audit can precede the
 * transcript flush, and always has precedence over a session close. No search by label or shortened ID. */
internal class ProjectDecisions(private val paths: SignedSteerPaths) {
    fun inspect(message: ProjectMessage): CardState {
        val card = requireNotNull(message.card)
        val file = paths.projectFile(message.target) ?: return CardState.UNAVAILABLE
        val chat = file.resolveSibling(message.target.removePrefix("local_").take(CHAT_PREFIX))
        val dir = chat.resolve(UserHome.CLAUDE_DIR).resolve("projects/session")
        val transcript = dir.resolve("${message.session}.jsonl")
        val history = History(message, card)
        return try {
            if (!Files.isRegularFile(transcript, NOFOLLOW_LINKS)) return CardState.UNAVAILABLE
            history.read(transcript)
            val audit = chat.resolve("audit.jsonl")
            if (Files.isRegularFile(audit, NOFOLLOW_LINKS)) history.read(audit)
            history.result()
        } catch (failure: IOException) {
            HandledFailures.recordTypeOnly("desktop.project.card", failure)
            CardState.UNAVAILABLE
        }
    }

    private class History(private val message: ProjectMessage, private val card: ProjectCard) {
        private var ask: String? = null
        private var press: String? = null
        private var atDesk = false
        private var matches = false
        private val closed = mutableMapOf<String, CardState>()
        private val successful = mutableSetOf<String>()

        fun read(path: Path) {
            Files.newBufferedReader(path).useLines { lines ->
                for (line in lines) {
                    if (!relevant(line)) continue
                    val row = JsonScalars.strictObjectOrNull(Json, line) ?: continue
                    observe(row)
                }
            }
        }

        private fun relevant(line: String): Boolean =
            "mcp__session_info__" in line || "tool_result" in line || press?.let(line::contains) == true

        private fun observe(row: JsonObject) {
            val role = JsonScalars.str(row, "type")
            if (role == USER && isPress(row)) atDesk = true
            val body = row["message"] as? JsonObject ?: return
            val content = body["content"] as? JsonArray ?: return
            for (block in content.filterIsInstance<JsonObject>()) {
                when (JsonScalars.str(block, "type")) {
                    "tool_use" -> if (role == ASSISTANT) tool(block)
                    "tool_result" -> if (role == USER) resultBlock(block)
                }
            }
        }

        private fun isPress(row: JsonObject): Boolean {
            val id = press ?: return false
            if (row["notSent"] == JsonPrimitive(true)) return false
            val merged = row["mergedSendUuids"] as? JsonArray
            return row["uuid"] == JsonPrimitive(id) || merged?.contains(JsonPrimitive(id)) == true
        }

        private fun tool(block: JsonObject) {
            val id = JsonScalars.str(block, "id") ?: return
            val input = block["input"] as? JsonObject ?: return
            when (JsonScalars.str(block, "name")) {
                ASK, REQUEST -> if (card.matches(message.address(), id)) {
                    ask = id
                    press = DesktopPress().id(message.target, id)
                    matches = card.accepts(input, message.text)
                }
                CLOSE_DECISION -> if (JsonScalars.str(input, "message_id") == card.id) {
                    closed[id] = if ("chose" in input) CardState.ANSWERED else CardState.WITHDRAWN
                }
            }
        }

        private fun resultBlock(block: JsonObject) {
            val id = JsonScalars.str(block, "tool_use_id") ?: return
            if (block["is_error"] == JsonPrimitive(true)) return
            if (id == ask || id in closed) successful.add(id)
        }

        fun result(): CardState = when {
            ask !in successful -> CardState.UNAVAILABLE
            !matches -> CardState.CHANGED
            atDesk -> CardState.DESK
            else -> closed.entries.firstOrNull { it.key in successful }?.value ?: CardState.OPEN
        }
    }
}
