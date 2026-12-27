package splice.provider.antigravity

import splice.core.topology.profile.GEMINI_FOLDER
import splice.core.util.LogSink
import splice.core.util.SafeFailureText
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.util.UUID

/** A transient password-store outage leaves a negative cache entry. Move only that marker aside,
 * only after ACP requested sign-in, and let a new agy consult its own store before any prompt. */
internal class AgyKeyring(home: Path, private val log: LogSink) {
    private val marker = home.resolve(GEMINI_FOLDER).resolve("antigravity-cli/cache/antigravity-keyring-unavailable")

    fun retry(): Boolean {
        if (!Files.isRegularFile(marker, LinkOption.NOFOLLOW_LINKS)) return false
        return try {
            Files.move(marker, marker.resolveSibling("splice-keyring-timeout-${UUID.randomUUID()}"))
            log("[antigravity] password store timed out, retrying startup\n")
            true
        } catch (missing: NoSuchFileException) {
            log("[antigravity] timeout marker already cleared (${SafeFailureText.render(missing)})\n")
            true
        } catch (failure: IOException) {
            log("[antigravity] password store retry unavailable (${SafeFailureText.render(failure)})\n")
            false
        }
    }
}
