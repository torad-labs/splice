// NEW: Dec 29, 2026: the limit resets asked for whose spend Anthropic has not confirmed, kept across a restart. They
// lived in memory only: a daemon restarted after a lost answer drew a new request id for the next ask, and Anthropic
// could count a second reset, though the first ask had said that asking again never spends two.
package splice.auth.claude

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import splice.storage.io.SecureFile
import java.nio.file.Files
import java.nio.file.Path

/** Whose resets a token spends: its account, and the organization the spend is made under. */
@Serializable
internal data class ResetHolder(val account: String?, val org: String)

/** A spend sent or about to be sent: its holder, grant and request id, kept until an answer confirms it. */
@Serializable
internal data class PendingSpend(
    val holder: ResetHolder,
    val grant: String,
    @SerialName("request_id") val requestId: String,
)

/** One command's unconfirmed spends in [file], by login and kind. A file that cannot be read or written throws, so no
 *  spend is sent whose earlier or own request id could be lost. */
public class UnconfirmedSpends(private val file: Path) {
    internal operator fun get(key: String): PendingSpend? = all()[key]

    internal fun keep(key: String, spend: PendingSpend) = write(all() + (key to spend))

    internal fun settle(key: String) = write(all() - key)

    private fun all(): Map<String, PendingSpend> =
        if (Files.exists(file)) Json.decodeFromString(Files.readString(file)) else emptyMap()

    private fun write(spends: Map<String, PendingSpend>) =
        SecureFile.writeAtomic0600(file, Json.encodeToString(spends))
}
