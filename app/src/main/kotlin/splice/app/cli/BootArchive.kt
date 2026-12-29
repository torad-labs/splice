// NEW: the class archive a boot check leaves for the starts that follow it. The JVM reads splice's classes from the
// jar at every start; on a busy build machine (load 28) that was most of a 9.4 s daemon start, and 5.2 s with this
// archive. install.sh and `splice upgrade` name the file in SPLICE_BOOT_ARCHIVE, checking the release folder's own jar
// because Java 21 takes an archive only while that jar stays at its path, and the launcher hands it to java.
package splice.app.cli

import splice.core.util.HandledFailures
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING

/** Set by an installer to the file the checked daemon's class archive goes to. Unset, a check records none. */
internal const val SPLICE_BOOT_ARCHIVE: String = "SPLICE_BOOT_ARCHIVE"

internal class BootArchive(private val target: Path) {
    /** Puts the archive the child wrote at [recorded] in place, whole. Without one the next start only takes longer, so
     *  a failure is recorded and the check's own verdict stands. */
    fun keep(recorded: Path) {
        if (!Files.isRegularFile(recorded)) return
        val beside = target.resolveSibling("${target.fileName}.${ProcessHandle.current().pid()}")
        try {
            Files.copy(recorded, beside, REPLACE_EXISTING)
            Files.move(beside, target, ATOMIC_MOVE, REPLACE_EXISTING)
        } catch (failure: IOException) {
            HandledFailures.record("cli.boot_archive.keep", failure)
            dropPart(beside)
        }
    }

    private fun dropPart(beside: Path) {
        try {
            Files.deleteIfExists(beside)
        } catch (failure: IOException) {
            HandledFailures.record("cli.boot_archive.drop_part", failure)
        }
    }
}
