// NEW: V4-276 — splice's store of labelled login copies, each beside its account record, and the selection. A saved
// copy's access token is parsed only to prove its credential-bound display name, never to send it. Split out of
// ClaudeLogins.kt for the concentration law.
package splice.client

import kotlinx.serialization.json.JsonObject
import splice.core.auth.CredentialKey
import splice.core.json.SpliceJson
import splice.core.util.Cancellables
import splice.core.util.HandledFailures
import splice.core.util.JsonScalars
import splice.storage.io.PathProbe
import splice.storage.io.SecureFile
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE

private const val SELECTED_FILE = "selected"
internal const val CREDENTIALS_FILE = ".credentials.json"
internal const val CLAUDE_AI_OAUTH = "claudeAiOauth"
private const val ACCOUNT_FILE = ".account.json"

/** `<label>.credentials.json` (the bytes), `<label>.account.json` (the V4-276 record of its account) and `selected`,
 *  all owner-only. A label with no record is a legacy copy. */
internal class LoginStore(private val dir: Path) {
    private val json = SpliceJson.ignoreUnknown

    fun labels(): List<String> {
        if (!Files.exists(dir)) return emptyList()
        return Cancellables.runCatchingCancellable {
            Files.list(dir).use { entries ->
                entries
                    .map { it.fileName.toString() }
                    .filter { it.endsWith(CREDENTIALS_FILE) }
                    .map { it.removeSuffix(CREDENTIALS_FILE) }
                    .sorted()
                    .toList()
            }
        }.getOrElse { failure ->
            HandledFailures.record("claude_login_files.list_labels", failure)
            emptyList()
        }
    }

    fun selected(): String? {
        val file = dir.resolve(SELECTED_FILE)
        // No readable marker is "nothing selected" by contract.
        val marker = PathProbe.text(file)?.trim()
        return marker?.takeIf { it.isNotEmpty() && it in labels() }
    }

    /** Used only to prove which saved name belongs to the live credential; no token enters the result. */
    fun credentialKey(label: String): String? =
        // An unreadable copy proves no live display name or edit target.
        PathProbe.text(credential(label))?.let { text ->
            val oauth = JsonScalars.objectOrNull(json, text)?.get(CLAUDE_AI_OAUTH) as? JsonObject
            val token = oauth?.get("accessToken")?.let(JsonScalars::strIfString)?.takeIf(String::isNotBlank)
            token?.let { CredentialKey.fromHeaders(mapOf("Authorization" to "Bearer $it")) }
        }

    /** Whether [label] names a stored copy other than [old]'s: on a disk that ignores case, `Work` holds the file
     *  `work` would be. */
    fun taken(old: String, label: String): Boolean =
        Files.exists(credential(label)) && !Files.isSameFile(credential(label), credential(old))

    /** The copy and its record move to [label] byte for byte, and so does the selection when it was [old]'s. */
    fun relabel(old: String, label: String) {
        val wasSelected = selected() == old
        move(credential(old), credential(label))
        if (Files.exists(record(old))) move(record(old), record(label))
        if (wasSelected) SecureFile.writeAtomic0600(dir.resolve(SELECTED_FILE), label)
    }

    /** One rename, never a copy and a delete: on a disk that ignores case the two names are one file, and the delete
     *  took the only copy. */
    private fun move(from: Path, to: Path) {
        val _ = SecureFile.ownerOnlyFile(from)
        Files.move(from, to, ATOMIC_MOVE)
    }

    private fun record(label: String): Path = dir.resolve("$label$ACCOUNT_FILE")

    private fun credential(label: String): Path = dir.resolve("$label$CREDENTIALS_FILE")
}
