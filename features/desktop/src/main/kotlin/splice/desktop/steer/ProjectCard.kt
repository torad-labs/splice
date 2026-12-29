package splice.desktop.steer

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import splice.core.util.JsonScalars
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.HexFormat
import java.util.UUID

internal const val CLOSE_DECISION = "mcp__session_info__close_decision"
private const val CARD_SUFFIX = 12
private const val UUID_VERSION_MASK = -0xf001L
private const val UUID_VERSION_FIVE = 0x5000L
private const val UUID_VARIANT_MASK = 0x3fffffffffffffffL

/** Echoed by the process holding the one-time ticket. Never accepted as a source of tool arguments. */
@Serializable
public data class CardConfirmation(val target: String, val card: ProjectCard, val step: String? = null)

/** The bridge signs the full rendered decision ID, its revision, the intent and the zero-based choice. */
@Serializable
public data class ProjectCard(
    val id: String,
    val revision: String,
    val kind: String,
    val choice: Int? = null,
) {
    internal fun fields(): List<String> = listOf(id, revision, kind, choice?.toString().orEmpty())

    internal fun valid(): Boolean = when (kind) {
        "choice" -> choice != null && choice >= 0
        "own", "skip" -> choice == null
        else -> false
    }

    internal fun matches(address: ProjectAddress, call: String): Boolean {
        val space = address.space.replace("-", "")
        val local = address.target.removePrefix("local_").replace("-", "")
        return id == "cmsg_$space$local" + digest(call).take(CARD_SUFFIX)
    }

    internal fun accepts(input: JsonObject, text: String): Boolean {
        val question = normalized(input, "question")
        val options = input["options"] as? JsonArray ?: return false
        if (revisionOf(input, question, options) != revision) return false
        if (choice != null) return choice in options.indices
        val quote = "> $question\n\n"
        if (!text.startsWith(quote)) return false
        val reply = text.removePrefix(quote)
        return if (kind == "skip") reply == "Skip this question" else reply.isNotBlank()
    }

    private fun revisionOf(input: JsonObject, question: String, options: JsonArray): String? {
        val fields = mutableListOf(question, normalized(input, "context"))
        for (item in options) {
            val option = item as? JsonObject ?: return null
            fields.add(normalized(option, "label"))
            fields.add(normalized(option, "consequence"))
        }
        fields.add(JsonScalars.str(input, "recommended") ?: return null)
        fields.add(normalized(input, "reason"))
        return digest(Json.encodeToString(fields))
    }

    private fun normalized(input: JsonObject, name: String): String =
        JsonScalars.strIfString(input[name]).replace(whitespace, " ").trim()

    private fun digest(text: String): String =
        HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(text.encodeToByteArray()))
}

private val whitespace = Regex("[\\s\\p{Z}\\uFEFF]+")

/** Desktop gives a button press this UUIDv5, including when an active turn omits the decision reminder.
 * It is an interoperability identifier, never authority to submit a phone action. */
internal class DesktopPress {
    private val namespace = HexFormat.of().parseHex("1a287931ff2057718ff81cfea3558966")

    fun id(target: String, call: String): String {
        val hash = MessageDigest.getInstance("SHA-1")
        hash.update(namespace)
        val bytes = ByteBuffer.wrap(hash.digest("$target $call".encodeToByteArray()))
        val high = (bytes.long and UUID_VERSION_MASK) or UUID_VERSION_FIVE
        val low = (bytes.long and UUID_VARIANT_MASK) or Long.MIN_VALUE
        return UUID(high, low).toString()
    }
}
