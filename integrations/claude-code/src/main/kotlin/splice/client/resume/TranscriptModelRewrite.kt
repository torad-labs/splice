// NEW: V4-169 (2026-09-19) — the ONE place a transcript's assistant rows are moved onto a head's
// model. Extracted from ResumeAcrossHeads (V4-115), where it ran only on a COPY, because the shared
// transcript tree (V4-168) gave it two more callers that both rewrite IN PLACE: the `-r SESSION_ID`
// launch on a head that already sees the session through the shared tree, and the SessionStart
// resume hook, which is the only moment the daemon learns which session the picker or `-c` chose.
//
// WHY IT EXISTS. Claude Code restores a resumed session's model from the transcript and refuses one
// the head does not serve — "Session model <X> could not be restored", reason "is not in the
// availableModels allowlist" (verified in the 2.1.257 binary, V4-115). The allowlist is the head's
// own roster, written by the materializer, and it is RIGHT: another head's id does not belong in it.
// So the transcript is what moves, and only the rows that name a model — `message.model` of
// `type: assistant` rows — in the transcript itself and in every jsonl under its `<id>/` subdir.
//
// A row that moves loses its THINKING with its model. A thinking block is signed by the model that
// wrote it (or carries splice's `splice-synth-v1` stand-in when a head like Kimi signs nothing), and
// once the row claims the pinned model Claude Code replays that signature to an upstream that verifies
// it: Anthropic refuses the whole request, "Invalid signature in thinking block", on every turn.
// Claude Code strips thinking and retries on that error only when it arrives as an HTTP 400, and a
// head's stream has already answered 200, so the retag is the last moment the block is known to be
// foreign. A row that held only thinking keeps its place (its uuid is the next row's parentUuid) with
// the text block Claude Code itself writes when that recovery strips a message bare (kcr in 2.1.281,
// xmr in 2.1.282, wwr in 2.1.283, the same bytes), a shape it already loads, merges by message.id and
// replays.
//
// Rows are re-encoded only when they change, so history this head did not touch stays
// byte-identical; an unparseable line is history too and is never dropped. A read or write failure
// throws: half-rewritten history is precisely what leaves a resumed session on a model the head
// cannot serve, and each caller decides what a failure means for its own outcome.
//
// One row at a time (Oct 7): a pass reads the rows that move and a SHA-256 of the bytes, and only a
// file with a moving row is streamed into its staged replacement. The whole-file read this replaced held
// several copies of the text at once, and a 715 MB transcript failed the launch that resumed it. What one
// line is, and how an assistant row moves, is AssistantRowMove; this file is the transaction over a file.
package splice.client.resume

import splice.client.Keys
import splice.client.resume.originals.TranscriptOriginals
import splice.client.transcript.TranscriptLines
import splice.core.session.transcript.ModelMove
import splice.core.util.Cancellables
import splice.core.util.HandledFailures
import splice.core.util.JsonScalars
import splice.core.util.SafeFailureText
import splice.storage.config.StatePaths
import java.io.BufferedOutputStream
import java.io.IOException
import java.io.OutputStream
import java.nio.channels.Channels
import java.nio.channels.FileChannel
import java.nio.file.CopyOption
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.security.MessageDigest

/** Claude Code's transcript extension — the one declaration; ResumeAcrossHeads reads it too. */
public const val TRANSCRIPT_SUFFIX: String = ".jsonl"

/** Anthropic's model namespace: a row there is a model a client on its own login can restore. */

/** The key of an assistant message's id inside its `message` object. */
private const val MESSAGE_ID = "id"

/** Buffer between a rewrite's rows and its staged file. */
private const val WRITE_BUFFER_BYTES = 1 shl 20

/** What a rewrite puts in its staged file, written to the stream it is handed. */
public fun interface StagedRows {
    public operator fun invoke(out: OutputStream)
}

/** The two steps of a rewrite a test must fail deterministically: writing the new bytes and the swap. */
public interface TranscriptFs {
    public fun write(path: Path, rows: StagedRows)

    public fun move(source: Path, target: Path, vararg options: CopyOption)
}

private object ProcessTranscriptFs : TranscriptFs {
    /** The bytes are forced to disk before this returns: a rename can reach the disk before the data
     *  it names, so a crash after an unforced move could leave an empty transcript in the original's place. */
    override fun write(path: Path, rows: StagedRows) {
        FileChannel.open(path, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING).use { channel ->
            val out = BufferedOutputStream(Channels.newOutputStream(channel), WRITE_BUFFER_BYTES)
            rows(out)
            out.flush()
            channel.force(true)
        }
    }

    override fun move(source: Path, target: Path, vararg options: CopyOption) {
        Files.move(source, target, *options)
    }
}

public class TranscriptModelRewrite(
    private val fs: TranscriptFs = ProcessTranscriptFs,
    private val originals: TranscriptOriginals = TranscriptOriginals(StatePaths()),
) {

    private val rows = AssistantRowMove()

    /** Rewrite to [pinnedModel], without its thinking blocks (see the header), every assistant row
     *  whose `message.model` the head does NOT serve, in [transcript] and in every jsonl under its
     *  sibling `<id>/` subdir (the subagent transcripts and tool results Claude Code keeps beside
     *  it). A row on a model in [served] — the head's roster,
     *  the same list its `availableModels` allowlist is written from — is restored by Claude Code as
     *  it is, so it stays (v0.4.0 review: claude-splice's tree is the operator's main
     *  ~/.claude/projects, and moving its opus rows onto fable rewrote history for nothing). Returns
     *  the number of rows changed; throws [IOException] on the first file that could not be read or
     *  written. A null [served] is a head whose client picks its own models ([CallingRoster]). */
    public fun rewrite(transcript: Path, pinnedModel: String, served: Collection<String>?): Int =
        rewrite(transcript, CallingRoster(pinnedModel, served))

    /** [rewrite] with the calling head's [roster] deciding which rows stay and which model a moved row takes. */
    public fun rewrite(transcript: Path, roster: CallingRoster): Int = apply(transcript, roster, keepOriginal = true)

    /** [rewrite] on a copy splice has just made of another session (ResumeAcrossHeads, the cross-head `-r` copy): the
     *  session it was copied from is left as it was, so it is its own original and none is kept. */
    public fun rewriteCopy(transcript: Path, roster: CallingRoster): Int =
        apply(transcript, roster, keepOriginal = false)

    /** How many rows [rewrite] would change, read only: nothing is written, kept or recorded. */
    public fun pending(transcript: Path, roster: CallingRoster): Int {
        val (surveys, policy) = surveyed(transcript, roster)
        return surveys.sumOf { it.changed(policy) }
    }

    private fun apply(transcript: Path, roster: CallingRoster, keepOriginal: Boolean): Int {
        val (surveys, policy) = surveyed(transcript, roster)
        val rewritten = surveys.sumOf { it.changed(policy) }
        if (rewritten == 0) {
            if (keepOriginal) originals.rememberIfKept(transcript)
            return 0
        }
        if (keepOriginal) {
            // A subagent file this move leaves as it is gets no copy: the live file is still its original, and a later
            // move that changes it copies it first.
            val changing = surveys.drop(1).filter { it.changed(policy) > 0 }.map { it.path }
            originals.preserve(transcript, listOf(transcript) + changing)
            val preservedChanged = "Transcript changed while preserving its original; nothing was rewritten"
            surveys.forEach { ensureUnchanged(it, preservedChanged) }
        }
        surveys.forEach { publish(it, policy) }
        recordMove(transcript, surveys.first(), policy, roster, dropped = surveys.any { it.strips > 0 })
        return rewritten
    }

    /** [transcript] and every jsonl under its `<id>/` subdir, surveyed, and the policy [roster] makes of them. */
    private fun surveyed(transcript: Path, roster: CallingRoster): Pair<List<Survey>, RowPolicy> {
        val subdir = transcript.resolveSibling(transcript.fileName.toString().removeSuffix(TRANSCRIPT_SUFFIX))
        val children = if (Files.isDirectory(subdir, NOFOLLOW_LINKS)) jsonlUnder(subdir) else emptyList()
        val kept = roster.kept()
        val surveys = (listOf(transcript) + children).map { survey(it, kept) }
        return surveys to RowPolicy(roster.target(surveys.first().newestClaude), kept)
    }

    /** One pass over a file, as counts: how many rows a move takes and how many of those hold thinking, the last
     *  native Claude model an assistant row names, and the digest of the bytes read. No row is kept: the write
     *  decides each row again through the same [AssistantRowMove.moveOf], so memory does not grow with the file.
     *  [path] is what the rewrite was given; [file] is the file it names now, which every check and the
     *  replacement use. */
    private class Survey(val path: Path, val file: Path) {
        /** The id of the first moved assistant message that has one: where the session changed model. */
        var movedAt: String? = null
        var moves = 0
        var strips = 0
        var newestClaude: String? = null
        var digest = ByteArray(0)

        /** The rows a rewrite under [policy] changes: a moving row changes when it takes a model, or, with
         *  none to take, when it loses its thinking. */
        fun changed(policy: RowPolicy): Int = if (policy.target != null) moves else strips
    }

    /** A move that gave rows a model is recorded for the Sessions page, so the joint can be drawn where the session
     *  changed model, saying whether moved rows lost their thinking ([dropped]). A move that only stripped thinking
     *  changed no model and records nothing. */
    private fun recordMove(transcript: Path, main: Survey, policy: RowPolicy, roster: CallingRoster, dropped: Boolean) {
        val model = policy.target
        val at = main.movedAt
        if (model == null || at == null) return
        val session = transcript.fileName.toString().removeSuffix(TRANSCRIPT_SUFFIX)
        val move = ModelMove(at, model, roster.command, System.currentTimeMillis(), thinkingDropped = dropped)
        originals.moves.record(session, move)
    }

    private fun survey(path: Path, kept: KeptModel): Survey {
        val survey = Survey(path, readable(path) { path.toRealPath() })
        survey.digest = readable(survey.file) {
            TranscriptLines.read(survey.file) { row ->
                val shape = if (rows.mayMove(row)) rows.read(row.text()) else LineShape.NotAssistant
                if (shape is LineShape.Assistant) {
                    val model = JsonScalars.str(shape.message, Keys.MODEL)
                    if (NativeClaude.isModel(model)) survey.newestClaude = model
                }
                val move = rows.moveOf(shape, kept)
                if (move != null) {
                    survey.moves++
                    if (survey.movedAt == null) survey.movedAt = JsonScalars.str(move.assistant.message, MESSAGE_ID)
                    if (move.strips) survey.strips++
                }
            }
        }
        return survey
    }

    /** [read] of [file], a failure named as that file's: the one way a pass here reports a read. */
    private inline fun <T> readable(file: Path, read: () -> T): T = Cancellables.runCatchingCancellable(read)
        .getOrElse { cause -> throw IOException("$file unreadable (${SafeFailureText.render(cause)})") }

    private fun jsonlUnder(dir: Path): List<Path> = Files.walk(dir).use { stream ->
        val root = dir.toRealPath()
        stream.filter { it.fileName.toString().endsWith(TRANSCRIPT_SUFFIX) && Files.isRegularFile(it) }
            .map { file ->
                if (!file.toRealPath().startsWith(root)) {
                    throw IOException("Nested transcript resolves outside its session")
                }
                file
            }.toList()
    }

    private fun publish(survey: Survey, policy: RowPolicy) {
        if (survey.changed(policy) == 0) return
        Cancellables.runCatchingCancellable {
            if (!Files.isWritable(survey.file)) throw IOException("${survey.file} is read-only")
            replace(survey, policy)
        }
            .exceptionOrNull()
            ?.let { cause -> throw IOException("${survey.file} unwritable (${SafeFailureText.render(cause)})") }
    }

    /** [file]'s rows to [out]: a row a move takes is rewritten under [policy], every other row's bytes are kept as
     *  they were. Returns the digest of the bytes read, which the rewrite checks against its survey. */
    private fun writeRows(file: Path, policy: RowPolicy, out: OutputStream): ByteArray {
        // A flag, not a row count: a count wraps past 2^31 rows and would then drop the separator before each row.
        var first = true
        return TranscriptLines.read(file) { row ->
            if (!first) out.write('\n'.code)
            first = false
            val moved = if (rows.mayMove(row)) rows.rewritten(row.text(), policy) else null
            if (moved == null) out.write(row.bytes, 0, row.length) else out.write(moved.toByteArray(Charsets.UTF_8))
        }
    }

    /** V4-259: the new bytes go to a temp file beside the transcript, which is moved over it in one step,
     *  so a write that dies partway leaves the user's transcript exactly as it was; the temp file goes
     *  either way. The in-place write this replaced wrote through a link and refused a read-only file,
     *  and so does this: the file a link names is the one replaced, and a rename, which a read-only file
     *  does not stop, is not attempted on one. The file's permissions carry over to the new one. */
    private fun replace(survey: Survey, policy: RowPolicy) {
        val target = survey.file
        val staged = Files.createTempFile(target.parent, ".${target.fileName}.", ".tmp")
        Cancellables.runCatchingCancellable {
            HandledFailures.recordResult(
                Cancellables.runCatchingBestEffort {
                    Files.setPosixFilePermissions(staged, Files.getPosixFilePermissions(target))
                },
                "transcript_model_rewrite.preserve_posix_permissions",
            )
            val changedWhileStaging = "Transcript changed while staging its rewrite"
            var consumed = ByteArray(0)
            fs.write(staged) { out -> consumed = writeRows(target, policy, out) }
            // The staged bytes are the surveyed bytes only if the staging read consumed exactly those.
            if (!MessageDigest.isEqual(consumed, survey.digest)) throw IOException(changedWhileStaging)
            ensureUnchanged(survey, changedWhileStaging)
            fs.move(staged, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        }.onFailure { failure ->
            HandledFailures.recordResult(
                Cancellables.runCatchingBestEffort { Files.deleteIfExists(staged) },
                "transcript_model_rewrite.cleanup_staged",
            )
            throw failure
        }
    }

    /** Throws [changed] unless the path still names the file the survey resolved, and that file still holds the
     *  bytes the survey read. Every check of a rewrite goes through here, so each one reads the file a replacement
     *  would replace. */
    private fun ensureUnchanged(survey: Survey, changed: String) {
        val named = readable(survey.path) { survey.path.toRealPath() }
        val now = readable(survey.file) { TranscriptLines.digest(survey.file) }
        if (named != survey.file || !MessageDigest.isEqual(now, survey.digest)) throw IOException(changed)
    }
}
