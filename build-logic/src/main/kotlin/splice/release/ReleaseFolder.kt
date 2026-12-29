// NEW: Dec 29, 2026: the folder a release is staged in, which SPLICE_RELEASE_DIST can name. Staging used to delete that
// folder whole, so a release pointed at a folder in use took every other file in it along.
package splice.release

import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermissions
import java.security.MessageDigest

/** The list of what a release holds, written last, so a folder without it holds no whole release. */
private const val SUMS = "sha256sums.txt"

/** The file every release has had, by which an earlier release's list is told from another program's. */
private const val LAUNCHER = "splice-launch"

// why: the release jars are read in pieces, so none of them is in the build's heap whole.
private const val PIECE = 1 shl 20

/** Puts a release in [folder] and removes the one it replaces. No other file there is touched. */
class ReleaseFolder(private val folder: File) {

    /** Copies [sources] under their asset names, [executable] ones to run, and writes their sums in the same order. */
    fun stage(sources: Map<String, File>, executable: Set<String>) {
        folder.mkdirs()
        (listOf(SUMS) + earlier() + sources.keys).forEach { Files.deleteIfExists(folder.resolve(it).toPath()) }
        val sums = sources.map { (asset, source) ->
            val staged = folder.resolve(asset)
            Files.copy(source.toPath(), staged.toPath(), StandardCopyOption.REPLACE_EXISTING)
            // Set outright, not inherited from the source or from this process's umask.
            val mode = if (asset in executable) "rwxr-xr-x" else "rw-r--r--"
            Files.setPosixFilePermissions(staged.toPath(), PosixFilePermissions.fromString(mode))
            "${sha256(staged)}  $asset\n"
        }
        folder.resolve(SUMS).writeText(sums.joinToString(""))
    }

    /** The assets of the release staged here before, as its own list names them. */
    private fun earlier(): List<String> {
        val list = folder.resolve(SUMS)
        val named = if (list.isFile) list.readLines().map { it.substringAfter("  ") } else emptyList()
        return if (LAUNCHER in named) named.filter { File(it).name == it } else emptyList()
    }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val piece = ByteArray(PIECE)
            generateSequence { input.read(piece).takeIf { it >= 0 } }.forEach { digest.update(piece, 0, it) }
        }
        return digest.digest().joinToString("") { byte -> "%02x".format(byte) }
    }
}
