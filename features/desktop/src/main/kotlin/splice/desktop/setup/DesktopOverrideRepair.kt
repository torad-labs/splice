package splice.desktop.setup

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import splice.core.util.SafeFailureText
import splice.storage.io.SecureFile
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat
import java.util.UUID

/** An explicit repair applies only to the same file bytes and the same PATCH, under the route's write lock. */
public class DesktopOverrideRepair(private val patch: String, private val approval: String?) {
    private var backup: Path? = null

    /** A conflict to return, or null to save using the normal validated writer. */
    public fun conflict(file: Path, problem: String?): JsonObject? {
        if (problem == null) {
            return if (approval == null) null else held("The file changed. Review the current settings before saving.")
        }
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
            return held("$problem. Can't back up $file as a regular file. Choose a regular file and retry.")
        }
        return try {
            val original = bytes(file)
            val token = token(file, original)
            if (approval != token) {
                val stale = if (approval == null) "" else "The file or requested edits changed. "
                held("$stale$problem. Keep the original or back it up and apply your edits to the defaults.", token)
            } else {
                val copy = file.resolveSibling("${file.fileName}.${UUID.randomUUID()}.bak")
                SecureFile.createNew0600(copy, original)
                backup = copy
                if (bytes(file).contentEquals(original)) {
                    null
                } else {
                    held("The file changed during backup. Review it again.")
                }
            }
        } catch (failure: IOException) {
            held("$problem. Could not back up and verify $file. ${SafeFailureText.render(failure)}")
        }
    }

    /** Include the backup location even if writing or publishing the new settings failed. */
    public fun report(body: JsonObject): JsonObject {
        val copy = backup ?: return body
        return JsonObject(body + ("backup" to JsonPrimitive(copy.toString())))
    }

    private fun held(why: String, token: String? = null): JsonObject = report(
        buildJsonObject {
            put("error", why)
            if (token != null) {
                put("repair", token)
                put("action", "Repeat this PATCH with ?repair=$token to back up the file and apply edits to defaults.")
            }
        },
    )

    private fun bytes(file: Path): ByteArray = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS).use {
        it.readAllBytes()
    }

    private fun token(file: Path, bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256")
        digest.update(file.toAbsolutePath().normalize().toString().toByteArray())
        digest.update(0.toByte())
        digest.update(patch.toByteArray())
        digest.update(0.toByte())
        return HexFormat.of().formatHex(digest.digest(bytes))
    }
}
