// NEW: Oct 10, 2026 — where a session changed model, kept so the Sessions page can draw the joint.
//
// A move (TranscriptModelRewrite) rewrites the model of every assistant row it moves to the new command's model, so the
// transcript alone no longer says where the session changed. Each move that gives rows a model is recorded here: the
// session, the message it moved at (the first moved assistant message that carries an id, which survives the rewrite
// because the rewrite changes a row's model and thinking, never its message id), the model rows moved to, the command
// (the head's key) that moved them, whether their thinking was dropped, and when. One owner-only file per session holds
// its moves, oldest first.
//
// A MOVE MADE WITH CONTINUE ON ALSO NAMES WHAT IT LEFT (Oct 11, the transcript's move mark): the command and the
// model it ran on, and the moment it was pressed (SessionContinue, [moved]). Its launch's rewrite has written its
// move by then, which this completes; a move between two commands that serve the model rewrites nothing and is
// recorded here alone.
package splice.client.resume

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.longOrNull
import splice.client.Keys
import splice.core.session.transcript.ModelMove
import splice.core.util.HandledFailures
import splice.core.util.SafeFailureText
import splice.storage.io.SecureFile
import java.io.IOException
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path

private val sessionIdShape = Regex("[A-Za-z0-9_-]{1,128}")
private const val MOVED_MESSAGE = "message_id"
private const val HEAD_COMMAND = "command"
private const val MOVED_AT = "moved_at"
private const val FROM_COMMAND = "from_command"
private const val FROM_MODEL = "from_model"
private const val THINKING_DROPPED = "thinking_dropped"

// why: a session id never holds a dot, so this file can never be another session's moves
private const val TRIED_SUFFIX = ".unmoved.json"

public class ModelMoves(private val dir: Path) {
    /** Adds [move] to [sessionId]'s record. A session id that is no id records nothing. */
    public fun record(sessionId: String, move: ModelMove): Unit = synchronized(this) {
        if (!sessionIdShape.matches(sessionId)) return
        write(sessionId, of(sessionId) + move)
    }

    /** Continue on's [move] of [session], which names what it left: it completes the move its launch recorded
     *  since the press at [since] onto the same command, or is kept as its own move when that launch moved no row. */
    public fun moved(session: String, move: ModelMove, since: Long = move.movedAt): Unit = synchronized(this) {
        if (!sessionIdShape.matches(session)) return
        val all = of(session)
        val launched = all.lastOrNull()?.takeIf {
            it.fromCommand == null && it.command == move.command && it.movedAt >= since
        }
        // the model picked names the move; the launch may have moved leftover rows onto another one (p176)
        val kept = launched?.copy(
            model = move.model.ifBlank { launched.model },
            movedAt = move.movedAt,
            fromCommand = move.fromCommand,
            fromModel = move.fromModel,
        )
        write(session, if (kept == null) all + move else all.dropLast(1) + kept)
    }

    /** [session]'s move onto [command] did not come back, so the mark its launch wrote is dropped: the session went
     *  on where it was, and a mark left standing would name the model it never reached ever after. Only a launch's own
     *  mark from [since] on is dropped; a move that came back earlier is kept. The
     *  attempt itself is kept at [since]: splice ended the client for it, and the /exit it typed is in the
     *  conversation with no mark to sit under. */
    public fun unmoved(session: String, command: String, since: Long): Unit = synchronized(this) {
        if (!sessionIdShape.matches(session)) return
        val tried = triedAt(session)
        if (since !in tried) {
            val body = JsonArray((tried + since).map(::JsonPrimitive)).toString()
            SecureFile.writeAtomic0600(dir.resolve("$session$TRIED_SUFFIX"), body)
        }
        val all = of(session)
        val launched = all.lastOrNull()?.takeIf {
            it.fromCommand == null && it.command == command && it.movedAt >= since
        } ?: return
        write(session, all - launched)
    }

    /** When [sessionId]'s moves that did not come back were pressed, oldest first; none for a session never tried. */
    public fun triedAt(sessionId: String): List<Long> {
        if (!sessionIdShape.matches(sessionId)) return emptyList()
        val text = try {
            Files.readString(dir.resolve("$sessionId$TRIED_SUFFIX"))
        } catch (failure: NoSuchFileException) {
            HandledFailures.record("model_moves.tried_at_absent", failure)
            return emptyList()
        } catch (failure: IOException) {
            throw IOException("cannot read the moves of $sessionId: ${SafeFailureText.render(failure)}", failure)
        }
        return Json.parseToJsonElement(text).jsonArray.mapNotNull { it.jsonPrimitive.longOrNull }
    }

    private fun write(sessionId: String, all: List<ModelMove>) {
        val body = JsonArray(
            all.map { kept ->
                buildJsonObject {
                    kept.messageId?.let { put(MOVED_MESSAGE, JsonPrimitive(it)) }
                    put(Keys.MODEL, JsonPrimitive(kept.model))
                    kept.command?.let { put(HEAD_COMMAND, JsonPrimitive(it)) }
                    put(MOVED_AT, JsonPrimitive(kept.movedAt))
                    kept.fromCommand?.let { put(FROM_COMMAND, JsonPrimitive(it)) }
                    kept.fromModel?.let { put(FROM_MODEL, JsonPrimitive(it)) }
                    if (kept.thinkingDropped) put(THINKING_DROPPED, JsonPrimitive(true))
                }
            },
        )
        SecureFile.writeAtomic0600(dir.resolve("$sessionId.json"), body.toString())
    }

    /** The moves recorded for [sessionId], oldest first; none for a session that was never moved. */
    public fun of(sessionId: String): List<ModelMove> {
        val file = dir.resolve("$sessionId.json")
        // A session never moved has no file, and /api/sessions asks this twice for every row: one stat answers it, where a
        // read that failed built a NoSuchFileException each time (Oct 13).
        if (!sessionIdShape.matches(sessionId) || !Files.exists(file)) return emptyList()
        val text = try {
            Files.readString(file)
        } catch (failure: NoSuchFileException) {
            HandledFailures.record("model_moves.of_absent", failure)
            return emptyList()
        } catch (failure: IOException) {
            throw IOException("cannot read the model moves of $sessionId: ${SafeFailureText.render(failure)}", failure)
        }
        return Json.parseToJsonElement(text).jsonArray.map { moveOf(it.jsonObject) }
    }

    private fun moveOf(row: JsonObject): ModelMove = ModelMove(
        messageId = row[MOVED_MESSAGE]?.jsonPrimitive?.content,
        model = row.getValue(Keys.MODEL).jsonPrimitive.content,
        command = row[HEAD_COMMAND]?.jsonPrimitive?.content,
        movedAt = row[MOVED_AT]?.jsonPrimitive?.longOrNull ?: row.getValue(MOVED_AT).jsonPrimitive.long,
        fromCommand = row[FROM_COMMAND]?.jsonPrimitive?.content,
        fromModel = row[FROM_MODEL]?.jsonPrimitive?.content,
        thinkingDropped = row[THINKING_DROPPED]?.jsonPrimitive?.booleanOrNull == true,
    )
}
