// A `-r` copy of a session while it is made (ResumeAcrossHeads). The transcript, its `<id>/` subdir and the model move
// are done in a dotted directory beside where the session goes, which no picker lists, and take their names there only
// when all of it is whole, the transcript last. A daemon that halts partway therefore leaves no session on another
// head's model, and what the folder already held for the session is untouched until the copy is ready.
package splice.client.resume

import splice.core.util.Cancellables
import splice.core.util.HandledFailures
import splice.core.util.LogSink
import splice.core.util.SafeFailureText
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.util.UUID

/** Session [sessionId] being copied into the project directory [folder]. */
internal class StagedCopy(private val folder: Path, private val sessionId: String, private val log: LogSink) {
    private val stage = folder.resolve(".$sessionId.splice-copy")

    /** Where the copy's transcript and its subdir are written, named and placed as the session's own are. */
    val transcript: Path = stage.resolve(sessionId + TRANSCRIPT_SUFFIX)
    val subdir: Path = stage.resolve(sessionId)

    /** The transcript once [publish]ed. */
    val into: Path = folder.resolve(sessionId + TRANSCRIPT_SUFFIX)

    /** An empty stage: what a halted copy of the session left there goes first. */
    fun open() {
        clear()
        Files.createDirectories(stage)
    }

    /** The whole copy under the session's own names. A subdir [folder] already holds for the session is renamed beside
     *  it and kept, never merged into, and is back in its place when the copy cannot be published. */
    fun publish() {
        val published = folder.resolve(sessionId)
        if (!Files.isDirectory(subdir, NOFOLLOW_LINKS)) return place()
        val held = Files.exists(published, NOFOLLOW_LINKS)
        val kept = folder.resolve("$sessionId.before-splice-${UUID.randomUUID()}")
        if (held) Files.move(published, kept)
        try {
            Files.move(subdir, published)
            place()
        } catch (failure: IOException) {
            putBack(published, kept.takeIf { held })
            throw failure
        }
        if (held) log("[resume] the files $folder already held for session $sessionId are kept in ${kept.fileName}\n")
    }

    /** The stage and all it holds taken away: nothing after a publish, the unfinished copy after a failure. */
    fun discard() {
        HandledFailures.recordResult(Cancellables.runCatchingBestEffort { clear() }, "staged_copy.discard")
    }

    private fun place() {
        Files.move(transcript, into, REPLACE_EXISTING, ATOMIC_MOVE)
    }

    private fun putBack(published: Path, kept: Path?) {
        val undone = Cancellables.runCatchingCleanup {
            if (Files.exists(published, NOFOLLOW_LINKS)) Files.move(published, subdir)
            if (kept != null) Files.move(kept, published)
        }
        undone.exceptionOrNull()?.let { cause ->
            log("[resume] $published could not be put back (${SafeFailureText.render(cause)}); it is kept in $kept\n")
        }
    }

    private fun clear() {
        if (!Files.exists(stage, NOFOLLOW_LINKS)) return
        Files.walk(stage).use { stream -> stream.sorted(Comparator.reverseOrder()).forEach(Files::delete) }
    }
}
