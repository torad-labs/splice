// NEW: desktop-antigravity (docs/specs/desktop-antigravity.md). One home for the life of the scratch folder every run
// of agy gets: made here or said why not ([AgyFolders.make]), handed out as the folder agy starts in and writes its
// standard error into, taken back when that run ends ([AgyScratch.remove]), which leaves a word behind if it will not
// go. The two who run agy — [AgyLaunch] for Desktop's sessions, [AgyModels] for the roster — had each kept their own
// near-equal copy.
package splice.provider.antigravity

import splice.core.util.LogSink
import splice.core.util.SafeFailureText
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.deleteRecursively

/** The scratch folder one run of agy works in: [path] while there is one, [reason] saying why there is none otherwise. */
internal class AgyScratch(val path: Path?, val reason: String = "") {
    /** Ends this run's share of the folder: it is removed now, said to [log] when it stays behind. */
    @OptIn(ExperimentalPathApi::class)
    fun remove(log: LogSink) {
        try {
            path?.deleteRecursively()
        } catch (failure: IOException) {
            log("[antigravity] scratch cleanup failed (${SafeFailureText.render(failure)})\n")
        }
    }
}

/** How a run of agy gets its scratch folder: made on asking, or said why none came. */
internal class AgyFolders {
    /** Recreate the same empty, private workspace after a clean close. Never open or remove an existing
     * path, including a symlink, a crashed owner's leftovers or a folder that another process still uses. */
    fun reserve(identity: String, log: LogSink): AgyScratch {
        val parent = Path.of(System.getProperty("java.io.tmpdir"))
        if ("posix" !in parent.fileSystem.supportedFileAttributeViews()) return make()
        val owner = PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------"))
        return try {
            marked(Files.createDirectory(parent.resolve(SPLICE_AGY_PREFIX + identity), owner))
        } catch (failure: IOException) {
            log("[antigravity] using isolated temporary workspace (${SafeFailureText.render(failure)})\n")
            make()
        }
    }

    /** The folder made now, for the one run that asked. */
    fun make(): AgyScratch = try {
        marked(Files.createTempDirectory(SPLICE_AGY_PREFIX))
    } catch (noFolder: IOException) {
        AgyScratch(null, "agy's scratch folder could not be made (${SafeFailureText.render(noFolder)})")
    }

    /** Only a directory just created by us reaches here. Never start a child in an unmarked workspace. */
    private fun marked(folder: Path): AgyScratch {
        try {
            Files.createFile(folder.resolve(".seatd-no-mirror"))
        } catch (failure: IOException) {
            Files.delete(folder)
            throw failure
        }
        return AgyScratch(folder)
    }
}

/** What names the scratch folders splice makes for agy, among everything else in the temporary folder. */
private const val SPLICE_AGY_PREFIX = "splice-agy-"
