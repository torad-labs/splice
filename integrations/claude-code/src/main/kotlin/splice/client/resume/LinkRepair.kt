package splice.client.resume

import splice.core.terminal.TerminalOutput
import splice.core.util.SafeFailureText
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat
import java.util.UUID

public const val LINK_REPAIR_OPTION: String = "--back-up-and-link"

/** A local choice for a regular file where the Claude command or a shared tree would go.
 * The caller sees both paths. An intervening replacement invalidates approval. */
public class LinkRepair {
    public fun offer(file: Path, target: Path? = null): String {
        val original = file.toAbsolutePath()
        val destination = target?.toAbsolutePath() ?: original
        ineligible(original, destination)?.let { return it }
        val token = try {
            stamp(original, destination)
        } catch (failure: IOException) {
            return "Cannot inspect $file for backup: ${SafeFailureText.render(failure)}"
        }
        return "To keep the original beside the link and connect it, run " +
            "splice claude $LINK_REPAIR_OPTION ${quote(original)} ${quote(destination)} $token"
    }

    public fun apply(args: List<String>, out: TerminalOutput): Int {
        if (args.size != LINK_REPAIR_ARGUMENTS) {
            out.line("Use splice claude $LINK_REPAIR_OPTION <file> <target> <approval> from the latest report.")
            return LINK_REPAIR_USAGE
        }
        return try {
            repair(Path.of(args[0]), Path.of(args[1]), args[2], out)
        } catch (failure: IOException) {
            out.line("Link repair could not finish: ${SafeFailureText.render(failure)}")
            LINK_REPAIR_FAILED
        }
    }

    /** Why [file] cannot be backed up and linked to [target], or null when it can. */
    private fun ineligible(file: Path, target: Path): String? {
        val names = if (file == target) setOf("claude") else setOf("sessions", "projects")
        return when {
            !Files.isRegularFile(file, NOFOLLOW_LINKS) -> "Only a regular file can be backed up here."
            file.fileName.toString() !in names || file.fileName != target.fileName ->
                "Only claude, sessions and projects can be linked, each to a destination of its own name."
            file != target && !Files.isDirectory(target, NOFOLLOW_LINKS) ->
                "$target is not a folder, so $file cannot be linked to it."
            else -> null
        }
    }

    private fun matches(file: Path, target: Path, token: String): Boolean =
        file.isAbsolute && target.isAbsolute && ineligible(file, target) == null && stamp(file, target) == token

    private fun repair(file: Path, target: Path, token: String, out: TerminalOutput): Int {
        if (!matches(file, target, token)) {
            out.line("The file or its destination changed. The original is intact. ${offer(file, target)}")
            return LINK_REPAIR_FAILED
        }
        val saved = file.resolveSibling("${file.fileName}.before-splice-${UUID.randomUUID()}")
        Files.move(file, saved)
        try {
            if (!Files.isRegularFile(saved, NOFOLLOW_LINKS) || stamp(saved, target, file) != token) {
                throw IOException("The file or its destination changed while preparing the link.")
            }
            val destination = if (file == target) saved else target
            Files.createSymbolicLink(file, destination)
            out.line("Linked $file to $destination. The original is at $saved.")
        } catch (failure: IOException) {
            out.line("The original was saved at $saved. Restoring it if $file is still free.")
            if (Files.notExists(file, NOFOLLOW_LINKS)) Files.move(saved, file)
            throw failure
        }
        return 0
    }

    private fun quote(path: Path): String = "'" + path.toString().replace("'", "'\\''") + "'"

    private fun stamp(file: Path, target: Path, original: Path = file): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val attributes = Files.readAttributes(file, "basic:fileKey", NOFOLLOW_LINKS)["fileKey"]
        val destination = if (original == target) {
            attributes
        } else {
            Files.readAttributes(target, "basic:fileKey", NOFOLLOW_LINKS)["fileKey"]
        }
        digest.update("$original\u0000$target\u0000${attributes}\u0000$destination".toByteArray())
        Files.newInputStream(file, NOFOLLOW_LINKS).use { input ->
            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                digest.update(buffer, 0, read)
            }
        }
        return HexFormat.of().formatHex(digest.digest())
    }
}

private const val LINK_REPAIR_ARGUMENTS = 3
private const val LINK_REPAIR_USAGE = 2
private const val LINK_REPAIR_FAILED = 1
