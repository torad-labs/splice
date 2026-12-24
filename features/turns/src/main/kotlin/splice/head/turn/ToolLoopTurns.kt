// Fix 4 of the Oct 27 Responses fixes: Claude Code sends one request for the person's prompt and one more for each
// tool result after it, each a new POST carrying the whole conversation, and together they are one turn. codex-rs keeps
// the turn state its backend returns for the whole turn (core/src/client.rs: ModelClientSession's turn_state, set once
// per turn) and starts the next prompt without one. This tells which earlier request a POST continues, so its
// TurnUpstreamHeaders joins that turn's.
//
// A conversation has one live turn: the one its latest prompt opened. A request continues it when it names the same
// conversation and carries the same prompt at the same place; a new prompt replaces it, and starts without a turn
// state. The conversation is the session, the dialect's conversation key and the subagent the request comes from: two
// subagents of one session whose first messages are identical share a conversation key by design
// (TurnScope.conversationKey), and Claude Code names each on its own requests (x-claude-code-agent-id, on every
// request of all 13 subagents in claudex's trace and on no main thread's).
//
// The prompt is the person's words, wherever Claude Code puts them: a user message that answers no tool call, and also
// one that answers a tool call and carries words beside it, which is how the client sends text a person types while a
// tool runs (the same trace: 29 distinct user messages carried a tool result and then a text
// block). The notes the client writes for the model ride as text blocks too and are never a message (ClientNotes), so a
// result with one beside it continues its turn. So does the answer to a call that loaded a skill, with the skill's
// instructions beside it.
//
// A request with no session, no conversation key or no prompt joins nothing (a bare curl, a head whose dialect keys no
// conversation). Nothing is dropped while it can still be continued, so the live turns grow with the conversations a
// head has seen since it started: two digests and a reference each, about half a kilobyte, against the 52
// conversations of that trace's 2 hours 42 minutes of heavy use.
package splice.head.turn

import splice.core.client.ClientNotes
import splice.core.client.SKILL_TOOL
import splice.core.parse.AnthropicTurnBody
import splice.core.turn.TurnMeta
import splice.core.turn.TurnUpstreamHeaders
import splice.core.wire.AnthropicMessage
import splice.core.wire.ContentBlock
import java.security.MessageDigest
import java.util.HexFormat

internal class ToolLoopTurns {
    private val notes = ClientNotes()

    /** Each conversation's live turn, by the digest of who owns it. */
    private val live = HashMap<String, LiveTurn>()

    /** [meta]'s request joins the Claude Code turn it continues, or opens one. Called before the request is sent.
     *  [agent] is the subagent Claude Code heads the request with, null for a session's main thread. */
    fun join(meta: TurnMeta, body: AnthropicTurnBody, agent: String?) {
        val owner = ownerOf(meta, agent) ?: return
        val prompt = promptOf(body) ?: return
        synchronized(live) {
            live[owner]?.takeIf { it.prompt == prompt }?.let { meta.upstreamHeaders.continues(it.headers) }
            live[owner] = LiveTurn(prompt, meta.upstreamHeaders)
        }
    }

    /** One conversation's live turn: the prompt that opened it, and the holder its requests share. */
    private data class LiveTurn(val prompt: String, val headers: TurnUpstreamHeaders)

    /** A digest of the session, the conversation and the subagent; null when the request names no conversation. */
    private fun ownerOf(meta: TurnMeta, agent: String?): String? {
        val ids = listOf(meta.scope.sessionId, meta.scope.conversationKey)
        return if (ids.any { it.isNullOrEmpty() }) null else digest(ids + agent.orEmpty())
    }

    /** A digest of the person's prompt and where it sits: kept in memory only, and never the words. */
    private fun promptOf(body: AnthropicTurnBody): String? {
        val messages = body.typed.messages
        val at = (messages.lastIndex downTo 0).firstOrNull { messages[it].role == "user" && opensATurn(messages, it) }
        return at?.let { digest(listOf("$it") + textsAndFiles(messages[it])) }
    }

    private fun digest(parts: List<String?>): String = HexFormat.of().formatHex(
        MessageDigest.getInstance("SHA-256").digest(parts.joinToString("\u0000").toByteArray(Charsets.UTF_8)),
    )

    /** What tells one prompt from another. Its JSON does not, since Claude Code writes one message in two ways: with
     *  its cache mark on the last block while the message is the newest, and from the next request on without it, a
     *  lone text then as a bare string. */
    private fun textsAndFiles(message: AnthropicMessage): List<String> = message.content.mapNotNull {
        when (it) {
            is ContentBlock.TextBlock -> it.text
            is ContentBlock.ImageBlock -> "${it.source}"
            is ContentBlock.DocumentBlock -> "${it.source}"
            is ContentBlock.ThinkingBlock, is ContentBlock.RedactedThinkingBlock, is ContentBlock.ToolUseBlock,
            is ContentBlock.ToolResultBlock, is ContentBlock.UnknownBlock,
            -> null
        }
    }

    /** Whether the user message at [at] is a prompt: it answers no tool call, or it carries the person's words beside
     *  one. Blank text and the client's own notes are no words of theirs, and neither are a skill's instructions. */
    private fun opensATurn(messages: List<AnthropicMessage>, at: Int): Boolean {
        val content = messages[at].content
        val answered = content.filterIsInstance<ContentBlock.ToolResultBlock>().map { it.toolUseId }
        val loadsSkill = messages.getOrNull(at - 1)?.content.orEmpty()
            .any { it is ContentBlock.ToolUseBlock && it.name == SKILL_TOOL && it.id in answered }
        return answered.isEmpty() || content.filterIsInstance<ContentBlock.TextBlock>()
            .any { if (loadsSkill) notes.isFromPerson(it.text) else !notes.only(it.text) }
    }
}
