package splice.app.control.wake

import splice.app.control.LIMIT_ERROR
import splice.core.session.transcript.SessionTranscripts
import splice.core.session.transcript.TranscriptLookup
import splice.core.session.transcript.TranscriptMessage
import splice.core.session.transcript.TranscriptRole
import splice.core.util.Cancellables
import splice.core.util.LogSafe
import splice.core.util.LogSink
import splice.core.util.SafeFailureText
import splice.sessions.http.TranscriptRoots
import splice.sessions.registry.SessionRecord
import splice.storage.config.ConfigService
import java.util.concurrent.ConcurrentHashMap

// why: a limited session that others keep writing to gains two messages a try; this many reach the work before them.
private const val TAIL = 40

/** A sentence that asks something, wherever it stands: "I will wait for your answer." often follows it. */
private val QUESTION = Regex("""\?[*_`)"'\]]*(\s|$)""")

/** Quoted code, where a question mark asks nobody. */
private val CODE = Regex("""```.*?(```|$)|`[^`\n]*`""", RegexOption.DOT_MATCHES_ALL)

/** The notes Claude Desktop puts before what the person typed. */
private val REMINDERS = Regex("""^(\s*<system-reminder>.*?</system-reminder>)+""", RegexOption.DOT_MATCHES_ALL)

/** Openings of the prompts a program writes in the person's place: tagged notices and bracketed job reports. */
private val PROGRAM_PROMPT = setOf('<', '[')

/** The error a conversation ends on. */
internal data class LimitStop(
    val atMs: Long,
    val words: LimitWords,
    val model: String?,
    /** The error cut a turn right after a tool it had called. */
    val midWork: Boolean,
    /** The last thing the session said asked something, and only programs wrote to it since. */
    val asksPerson: Boolean,
    /** Its newest ordinary answer before the error; null when none is near enough to see or its time is wrong. */
    val answeredAtMs: Long?,
    /** The error's text when it does not read as a plan limit: only splice's own request row can say that it is one. */
    val unknown: String? = null,
)

/** An ordinary answer: which model gave it, and when. */
internal data class LastAnswer(val model: String?, val atMs: Long)

/** A plan limit the session met, whether or not it went on since. */
internal data class MetLimit(
    val model: String?,
    val atMs: Long,
    val resetMs: Long?,
    /** Every time it was turned away since the ordinary answer before this limit, this one last. */
    val tries: List<Long> = listOf(atMs),
)

/** The end of one conversation: the error it stopped at, if it did, its newest ordinary answer and its newest limit. */
internal data class ConversationEnd(val stop: LimitStop?, val answered: LastAnswer?, val refused: MetLimit? = null)

/** Reads how a session's own conversation ends. A subagent's limit never shows here, so it cannot pass for the
 *  session's own; null when the conversation cannot be read, which is no evidence of a limit. */
internal class LimitTail(
    private val config: ConfigService,
    private val transcripts: SessionTranscripts,
    private val roots: TranscriptRoots,
    private val log: LogSink,
    private val text: LimitText = LimitText(),
) : ConversationEnds {
    private data class Kept(val stamp: String, val end: ConversationEnd?)

    private val kept = ConcurrentHashMap<String, Kept>()

    /** The sessions whose conversation could not be read at the last look, each logged once. */
    private val unreadable = ConcurrentHashMap.newKeySet<String>()

    /** One conversation that cannot be read says nothing, and is no reason to pass over the others. */
    override fun read(record: SessionRecord): ConversationEnd? {
        val id = record.sessionId?.takeIf { config.getConfig().transcriptView } ?: return null
        return Cancellables.runCatchingCancellable { end(id, record) }
            .onSuccess { unreadable.remove(id) }
            .getOrElse { failure ->
                if (unreadable.add(id)) {
                    val why = SafeFailureText.render(failure)
                    log("[session-wake] the conversation of ${LogSafe.str(id)} cannot be read: ${LogSafe.str(why)}")
                }
                null
            }
    }

    override fun keepOnly(sessions: Set<String>) {
        kept.keys.retainAll(sessions)
        unreadable.retainAll(sessions)
    }

    /** A conversation that has not changed since the last look costs one file stat. */
    private fun end(id: String, record: SessionRecord): ConversationEnd? {
        val trees = roots.treesFor(record.head)
        val stamp = transcripts.stamp(id, trees, record.process.cwd)
        kept[id]?.takeIf { it.stamp == stamp }?.let { return it.end }
        val page = transcripts.pageBefore(id, trees, null, TAIL, record.process.cwd)
        val end = (page as? TranscriptLookup.Found)?.page?.messages?.let(::end)
        if (stamp != null) kept[id] = Kept(stamp, end)
        return end
    }

    private fun end(messages: List<TranscriptMessage>): ConversationEnd {
        val answer = messages.lastOrNull(::ordinary)
        return ConversationEnd(
            stop(messages),
            answer?.ts?.let { LastAnswer(answer.source.model, it) },
            refusal(messages),
        )
    }

    private fun refusal(messages: List<TranscriptMessage>): MetLimit? {
        val at = messages.indexOfLast { words(it) != null }
        val limit = messages.getOrNull(at)
        val atMs = limit?.ts ?: return null
        val answered = messages.subList(0, at).indexOfLast(::ordinary)
        val tries = messages.subList(answered + 1, at + 1).filter { words(it) != null }.mapNotNull { it.ts }
        return MetLimit(model(messages, at), atMs, words(limit)?.resetMs, tries)
    }

    private fun stop(messages: List<TranscriptMessage>): LimitStop? {
        val at = messages.indexOfLast(::closes)
        val last = messages.getOrNull(at)
        val atMs = last?.ts ?: return null
        if (messages.drop(at + 1).any { movedOn(it, atMs) }) return null
        val worked = messages.subList(0, at).indexOfLast { it.role == TranscriptRole.TOOL || ordinary(it) }
        val since = messages.subList(worked + 1, at + 1).filter { it.role != TranscriptRole.SYSTEM || closes(it) }
        val before = messages.getOrNull(worked)
        val words = words(last)
        return LimitStop(
            atMs = atMs,
            words = words ?: LimitWords(resetMs = null),
            model = model(messages, at),
            midWork = cut(before, since),
            asksPerson = waits(before, since),
            answeredAtMs = answeredAt(messages.subList(0, at + 1)),
            unknown = last.text.takeIf { words == null },
        )
    }

    /** An error that follows the newest answer and is stamped before it says that the clock was set back between them.
     *  That answer would read as newer than a wake that came after it, so its time counts for nothing. */
    private fun answeredAt(messages: List<TranscriptMessage>): Long? {
        val answer = messages.indexOfLast(::ordinary)
        val atMs = messages.getOrNull(answer)?.ts ?: return null
        return atMs.takeIf { messages.drop(answer + 1).none { closes(it) && (it.ts ?: atMs) < atMs } }
    }

    /** An ordinary answer ends a turn, and the reader does not show a job's notice that began the next one. Only a
     *  tool's call or result right [before] the error says that the turn was still running. */
    private fun cut(before: TranscriptMessage?, since: List<TranscriptMessage>): Boolean =
        before != null && ofATool(before) && closes(since.first())

    private fun waits(before: TranscriptMessage?, since: List<TranscriptMessage>): Boolean =
        before != null && asked(before) && since.none(::fromPerson)

    /** The model the error names, else the one that answered last before it: a client does not always name it. */
    private fun model(messages: List<TranscriptMessage>, at: Int): String? =
        messages[at].source.model ?: messages.subList(0, at).lastOrNull(::ordinary)?.source?.model

    private fun words(message: TranscriptMessage): LimitWords? = when (message.role) {
        TranscriptRole.SYSTEM ->
            message.takeIf(::isError)?.let { text.error(it.text, it.ts ?: 0) }
        TranscriptRole.ASSISTANT -> text.reply(message.text, message.ts ?: 0)
        TranscriptRole.USER, TranscriptRole.TOOL, TranscriptRole.PEER -> null
    }

    private fun isError(message: TranscriptMessage): Boolean =
        message.role == TranscriptRole.SYSTEM && message.text.startsWith(LIMIT_ERROR, ignoreCase = true)

    private fun closes(message: TranscriptMessage): Boolean = isError(message) || words(message) != null

    private fun ordinary(message: TranscriptMessage): Boolean =
        message.role == TranscriptRole.ASSISTANT && words(message) == null

    private fun ofATool(message: TranscriptMessage): Boolean =
        message.role == TranscriptRole.TOOL || message.toolUse.result != null

    /** The client writes a stopped prompt back after the error but stamps it before, so "after" is by time. A stop by
     *  the person is a system message with a kind; the client's own notes are not a next step. */
    private fun movedOn(message: TranscriptMessage, limitMs: Long): Boolean = when (message.role) {
        TranscriptRole.SYSTEM -> message.source.kind != null
        TranscriptRole.USER, TranscriptRole.ASSISTANT, TranscriptRole.TOOL, TranscriptRole.PEER ->
            message.ts?.let { it > limitMs } ?: true
    }

    private fun asked(message: TranscriptMessage): Boolean =
        !ofATool(message) && QUESTION.containsMatchIn(message.text.replace(CODE, ""))

    private fun fromPerson(message: TranscriptMessage): Boolean =
        message.role == TranscriptRole.USER &&
            message.text.replace(REMINDERS, "").trimStart().firstOrNull()?.let { it !in PROGRAM_PROMPT } == true
}
