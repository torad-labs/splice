package splice.provider.antigravity.door

import splice.core.util.LogSink
import splice.core.util.SafeFailureText
import splice.provider.antigravity.AgyFolders
import splice.provider.antigravity.AgyScratch
import splice.storage.io.SecureFile
import java.io.IOException
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.UUID

/** A completed native session is available only after its process has closed. Its lookup key includes
 * every message, the system instructions and the offered tools. Claim by rename before starting work,
 * so a second daemon cannot take the same native session during a rolling restart. */
internal class DoorResume(
    private val directory: Path?,
    private val log: LogSink,
    tools: List<AnthropicToolDef>,
) {
    private val digests = DoorDigests()
    private val surface = digests.of(tools.sortedBy { it.name }.map { it.toString() })
    private var completed: Pair<Path, String>? = null

    fun workspace(key: String): AgyScratch {
        val scope = directory?.toAbsolutePath()?.normalize() ?: return AgyFolders().make()
        return AgyFolders().reserve(digests.of(listOf(scope.toString(), key)), log)
    }

    private fun file(key: String, heard: List<String>): Path? =
        directory?.resolve(digests.of(listOf(key, surface) + heard) + ".session")

    fun claim(ask: DoorAgyAsk): String? {
        val file = file(ask.conversationKey, ask.transcript.said.dropLast(1)) ?: return null
        if (!Files.exists(file)) return null
        val claimed = file.resolveSibling(UUID.randomUUID().toString())
        return try {
            Files.move(file, claimed, StandardCopyOption.ATOMIC_MOVE)
            try {
                // If setup fails before the prompt starts, retirement can return the unmodified ID.
                Files.readString(claimed).takeIf { it.isNotBlank() }?.also { completed = file to it }
            } finally {
                Files.deleteIfExists(claimed)
            }
        } catch (missing: NoSuchFileException) {
            log("[antigravity] another owner claimed the saved session (${SafeFailureText.render(missing)})\n")
            null
        } catch (failure: IOException) {
            log("[antigravity] resume record unavailable (${SafeFailureText.render(failure)})\n")
            null
        }
    }

    fun started() {
        completed = null
    }

    fun completed(key: String, heard: List<String>, session: String) {
        completed = file(key, heard)?.let { it to session }
    }

    fun release() {
        val (file, id) = completed ?: return
        completed = null
        try {
            // CREDENTIAL-WRITE-EXEMPT[2026-12-26]: a single chat ID for local resume. agy owns authentication.
            SecureFile.writeAtomic0600(file, id)
        } catch (failure: IOException) {
            log("[antigravity] could not save a completed session (${SafeFailureText.render(failure)})\n")
        }
    }
}
