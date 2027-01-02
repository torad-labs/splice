// NEW: LAN share (docs/specs/lan-share.md). The header Claude Code names a request's session in, read by the turn path
// (admission and a turn's session) and by the LAN share listener (the login a session is pinned to), so one spelling
// serves both.
package splice.core.client

/** Claude Code's own name for the session a request belongs to. */
public const val SESSION_HEADER: String = "x-claude-code-session-id"

/** Claude Code's own name for the subagent a request comes from; absent on a session's main thread. Two subagents of
 *  one session can open with identical words, which a conversation key cannot tell apart (fix 4, Oct 27). */
public const val AGENT_HEADER: String = "x-claude-code-agent-id"

/** Claude Code's own name for the agent that started the subagent a request comes from; absent on a session's main
 *  thread, like [AGENT_HEADER]. */
public const val PARENT_AGENT_HEADER: String = "x-claude-code-parent-agent-id"

/** Claude Code's own word for what a request is, one of its gateway hint headers (Claude Code 2.1.273 and later,
 *  code.claude.com/docs/en/llm-gateway-protocol): `main` for a turn of the main conversation, `subagent` and
 *  `workflow` for an agent's, `compaction` for the request that summarizes a conversation, and
 *  [REQUEST_CLASS_AUXILIARY] for a side request. A session sends it to an address that is not Anthropic's only when its
 *  environment sets `CLAUDE_CODE_GATEWAY_HINT_HEADERS=1`, which a splice launch on the gateway does. */
public const val REQUEST_CLASS_HEADER: String = "x-claude-code-request-class"

/** The [REQUEST_CLASS_HEADER] of a request Claude Code makes beside a conversation: a session title, a prompt hook's
 *  check, a fetched page's summary, a classifier. */
public const val REQUEST_CLASS_AUXILIARY: String = "auxiliary"
