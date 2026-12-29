package splice.core.client

/**
 * The header a session splice launched proves itself in, on a head that forwards the caller's own login.
 * The name carries no "key", "token" or "auth": Claude Code copies a custom header whose name reads as a credential onto
 * requests it sends Anthropic itself, and the turn key must not go.
 */
public const val LAUNCH_PROOF_HEADER: String = "x-splice-launch-proof"

/** The header a session started by one provider's own command (`claude-grok`, a door command) names that provider in
 *  (ANTHROPIC_CUSTOM_HEADERS carries it), so the gateway keeps the session's own calls on it. */
public const val LAUNCH_PROVIDER_HEADER: String = "x-splice-launch-provider"

/** The header a launched session names its CLAUDE_CODE_MAX_CONTEXT_TOKENS in (ANTHROPIC_CUSTOM_HEADERS carries it), so
 *  every request says the window the process that sent it divides an env-governed id's count by. */
public const val CLIENT_WINDOW_HEADER: String = "x-splice-client-window"
