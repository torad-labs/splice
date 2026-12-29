// NEW: Oct 12, 2026 — the primary transcripts under each root's projects folder, split out of
// TranscriptHistoryIndex.kt: what is in each folder, which files are trusted, and what each one holds.
package splice.client.transcript

import splice.core.session.transcript.SessionHistoryRoot
import splice.core.util.SafeFailureText
import java.io.IOException
import java.nio.file.DirectoryIteratorException
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.NotDirectoryException
import java.nio.file.Path

private val SESSION_FILE = Regex(
    "[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}\\.jsonl",
)

/** What one scan has found so far: the sessions, and what could not be read. */
internal class HistoryScanState {
    val sessions = linkedMapOf<String, HistoryFacts>()
    val errors = mutableListOf<String>()
}

internal class TranscriptTreeReader(
    private val state: HistoryScanState,
    private val transcriptFacts: TranscriptFactsCache.Pass,
) {
    private val seenProjects = mutableSetOf<Path>()

    fun read(root: SessionHistoryRoot) {
        val projects = root.dir.resolve("projects")
        when (val read = readProjects(projects, root.head)) {
            // An uncreated projects tree is no evidence of a lost history file.
            is TreeRead.Absent -> Unit
            is TreeRead.Failed -> state.errors += "$projects: ${SafeFailureText.render(read.error)}"
            is TreeRead.Done -> Unit
        }
    }

    private fun readProjects(projects: Path, head: String?): TreeRead = try {
        val canonical = projects.toRealPath()
        if (!seenProjects.add(canonical)) return TreeRead.Done
        Files.newDirectoryStream(projects).use { folders ->
            folders.forEach { inspectFolder(it, canonical, head) }
        }
        TreeRead.Done
    } catch (failure: NoSuchFileException) {
        TreeRead.Absent(failure)
    } catch (error: IOException) {
        TreeRead.Failed(error)
    } catch (partway: DirectoryIteratorException) {
        // A listing that fails after it began; what it named before that is kept.
        TreeRead.Failed(partway.cause ?: IOException(partway))
    }

    private fun inspectFolder(folder: Path, projects: Path, head: String?) {
        when (val read = readFolder(folder, projects, head)) {
            // A file at the top of projects is no project folder.
            is FolderRead.NotDirectory -> Unit
            is FolderRead.Failed -> state.errors += "$folder: ${SafeFailureText.render(read.error)}"
            is FolderRead.Done -> Unit
        }
    }

    private fun readFolder(folder: Path, projects: Path, head: String?): FolderRead = try {
        if (!insideProjects(folder, projects)) return FolderRead.Done
        Files.newDirectoryStream(folder).use { entries ->
            entries.forEach { inspectFile(it, projects, head) }
        }
        FolderRead.Done
    } catch (failure: NotDirectoryException) {
        FolderRead.NotDirectory(failure)
    } catch (error: IOException) {
        FolderRead.Failed(error)
    } catch (partway: DirectoryIteratorException) {
        FolderRead.Failed(partway.cause ?: IOException(partway))
    }

    private sealed class TreeRead {
        data object Done : TreeRead()

        data class Absent(val failure: NoSuchFileException) : TreeRead()

        data class Failed(val error: IOException) : TreeRead()
    }

    private sealed class FolderRead {
        data object Done : FolderRead()

        data class NotDirectory(val failure: NotDirectoryException) : FolderRead()

        data class Failed(val error: IOException) : FolderRead()
    }

    /** A real directory directly under projects is inside it without resolving; a link is resolved. */
    private fun insideProjects(folder: Path, projects: Path): Boolean =
        EntryStat(folder, followLinks = false).isDirectory ||
            folder.toRealPath().startsWith(projects)

    /** One stat of the entry tells what it is. A plain file in a folder that is inside projects is inside it, so its
     *  facts are held by its stamp; a link is followed and read each time, as it always was. */
    private fun inspectFile(file: Path, projects: Path, head: String?) {
        val name = file.fileName.toString()
        try {
            val attrs = EntryStat(file, followLinks = false)
            when {
                attrs.isSymbolicLink -> inspectLink(file, projects, head)
                attrs.isRegularFile && SESSION_FILE.matches(name) -> heldTranscript(file, attrs, head)
            }
        } catch (error: IOException) {
            state.errors += "$file: ${SafeFailureText.render(error)}"
        }
    }

    private fun inspectLink(file: Path, projects: Path, head: String?) {
        val name = file.fileName.toString()
        if (!Files.isDirectory(file) && SESSION_FILE.matches(name)) readTranscript(file, projects, head)
    }

    private fun heldTranscript(file: Path, attrs: EntryStat, head: String?) {
        val stamp = TranscriptStamp(attrs.size, attrs.modifiedMs, attrs.identity)
        val known = transcriptFacts.lookup(file, stamp)
            ?: factsOf(file).also { transcriptFacts.remember(file, stamp, it) }
        record(file, attrs.modifiedMs, known, head)
    }

    private fun factsOf(file: Path): TranscriptFacts {
        val metadata = TranscriptMetadata.read(file)
        return TranscriptFacts(metadata?.first, metadata?.second)
    }

    private fun record(file: Path, modified: Long, known: TranscriptFacts, head: String?) {
        val id = file.fileName.toString().removeSuffix(".jsonl")
        val facts = state.sessions.getOrPut(id) { HistoryFacts(id) }
        if (!facts.hasTranscript || modified >= (facts.transcriptAt ?: 0L)) {
            facts.transcriptAt = modified
            facts.transcriptName = known.name
            facts.project = facts.project ?: known.cwd
            if (head != null) facts.head = head
        }
        facts.hasTranscript = true
    }

    private fun trustedPrimary(file: Path, projects: Path): Boolean =
        Files.isRegularFile(file) && file.toRealPath().startsWith(projects)

    private fun readTranscript(file: Path, projects: Path, head: String?) {
        try {
            if (!trustedPrimary(file, projects)) return
            record(
                file,
                Files.getLastModifiedTime(file).toMillis(),
                factsOf(file),
                head,
            )
        } catch (error: IOException) {
            state.errors += "$file: ${SafeFailureText.render(error)}"
        }
    }
}
