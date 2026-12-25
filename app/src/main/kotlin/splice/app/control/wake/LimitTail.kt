package splice.app.control.wake

import splice.core.session.transcript.SessionTranscripts
import splice.core.session.transcript.TranscriptLookup
import splice.core.session.transcript.TranscriptMessage
import splice.core.session.transcript.TranscriptRole
import splice.sessions.http.TranscriptRoots
import splice.sessions.registry.SessionRecord
import splice.storage.config.ConfigService
import java.util.concurrent.ConcurrentHashMap

// why: a limited session that others keep writing to gains two messages a try; this many reach the work before them.
private const val TAIL = 40

// why: the reader pages the client's own error records as system messages opening with these words.
private const val ERROR = "API error"

/** Punctuation a question can close with after its mark. */
private val AFTER_QUESTION = setOf('*', '_', '`', ')', '"', '\'', ' ', '\n')

/** The notes Claude Desktop puts before what the person typed. */
private val REMINDERS = Regex("""^(\s*<system-reminder>.*?</system-reminder>)+""", RegexOption.DOT_MATCHES_ALL)

/** Openings of the prompts a program writes in the person's place: tagged notices and bracketed job reports. */
private val PROGRAM_PROMPT = setOf('<', '[')

/** The plan limit a conversation ends on. */
internal data class LimitStop(
    val atMs: Long,
    val words: LimitWords,
    /** Gemini's client says its limit in the model's own voice; every other client marks it as an error. */
    val gemini: Boolean,
    val model: String?,
    /** The limit cut a turn that had already called a tool or said something. */
    val midWork: Boolean,
    /** The last thing the session said was a question, and only programs wrote to it since. */
    val asksPerson: Boolean,
    /** Its newest ordinary answer before the limit; null when none is near enough to see. */
    val answeredAtMs: Long?,
)

/** An ordinary answer: which model gave it, and when. */
internal data class Answered(val model: String?, val atMs: Long)

/** The end of one conversation: the limit it stopped at, if it did, and its newest ordinary answer. */
internal data class ConversationEnd(val stop: LimitStop?, val answered: Answered?)

/** Reads how a session's own conversation ends. A subagent's limit never shows here, so it cannot pass for the
 *  session's own; null when the conversation cannot be read, which is no evidence of a limit. */
internal class LimitTail(
    private val config: ConfigService,
    private val transcripts: SessionTranscripts,
    private val roots: TranscriptRoots,
    private val text: LimitText = LimitText(),
) : ConversationEnds {
    private data class Kept(val stamp: String, val end: ConversationEnd?)

    private val kept = ConcurrentHashMap<String, Kept>()

    /** A conversation that has not changed since the last look costs one file stat. */
    override fun read(record: SessionRecord): ConversationEnd? {
        val id = record.sessionId?.takeIf { config.getConfig().transcriptView } ?: return null
        val trees = roots.treesFor(record.head)
        val stamp = transcripts.stamp(id, trees, record.process.cwd)
        kept[id]?.takeIf { it.stamp == stamp }?.let { return it.end }
        val page = transcripts.pageBefore(id, trees, null, TAIL, record.process.cwd)
        val end = (page as? TranscriptLookup.Found)?.page?.messages?.let(::end)
        if (stamp != null) kept[id] = Kept(stamp, end)
        return end
    }

    override fun keepOnly(sessions: Set<String>) {
        kept.keys.retainAll(sessions)
    }

    private fun end(messages: List<TranscriptMessage>): ConversationEnd {
        val answer = messages.lastOrNull(::ordinary)
        return ConversationEnd(stop(messages), answer?.ts?.let { Answered(answer.source.model, it) })
    }

    private fun stop(messages: List<TranscriptMessage>): LimitStop? {
        val at = messages.indexOfLast { words(it) != null }
        val limit = messages.getOrNull(at)
        val atMs = limit?.ts ?: return null
        val words = words(limit) ?: return null
        if (messages.drop(at + 1).any { movedOn(it, atMs) }) return null
        val worked = messages.subList(0, at).indexOfLast { it.role == TranscriptRole.TOOL || ordinary(it) }
        val since = messages.subList(worked + 1, at + 1)
            .filter { it.role != TranscriptRole.SYSTEM || words(it) != null }
        val midWork = worked >= 0 && words(since.first()) != null
        return LimitStop(
            atMs = atMs,
            words = words,
            gemini = limit.role == TranscriptRole.ASSISTANT,
            model = limit.source.model,
            midWork = midWork,
            asksPerson = !midWork && asked(messages.getOrNull(worked)) && since.none(::fromPerson),
            answeredAtMs = messages.subList(0, at).lastOrNull(::ordinary)?.ts,
        )
    }

    private fun words(message: TranscriptMessage): LimitWords? = when (message.role) {
        TranscriptRole.SYSTEM ->
            message.takeIf { it.text.startsWith(ERROR, ignoreCase = true) }?.let { text.error(it.text, it.ts ?: 0) }
        TranscriptRole.ASSISTANT -> text.reply(message.text, message.ts ?: 0)
        TranscriptRole.USER, TranscriptRole.TOOL, TranscriptRole.PEER -> null
    }

    private fun ordinary(message: TranscriptMessage): Boolean =
        message.role == TranscriptRole.ASSISTANT && words(message) == null

    /** The client writes a stopped prompt back after the error but stamps it before, so "after" is by time. A stop by
     *  the person and another error are system messages; the client's own notes are not a next step. */
    private fun movedOn(message: TranscriptMessage, limitMs: Long): Boolean = when (message.role) {
        TranscriptRole.SYSTEM -> message.source.kind != null || message.text.startsWith(ERROR, ignoreCase = true)
        TranscriptRole.USER, TranscriptRole.ASSISTANT, TranscriptRole.TOOL, TranscriptRole.PEER ->
            message.ts?.let { it > limitMs } ?: true
    }

    private fun asked(message: TranscriptMessage?): Boolean =
        message?.role == TranscriptRole.ASSISTANT && message.text.trimEnd { it in AFTER_QUESTION }.endsWith('?')

    private fun fromPerson(message: TranscriptMessage): Boolean =
        message.role == TranscriptRole.USER &&
            message.text.replace(REMINDERS, "").trimStart().firstOrNull()?.let { it !in PROGRAM_PROMPT } == true
}
