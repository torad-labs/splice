package splice.core.client

/** Private local headers never cross a provider boundary. */
public object LocalLaunchHeaders {
    /** The daemon-local session id a local launch sends on native chat requests. */
    public const val SESSION: String = "x-splice-session-id"

    /** Every `x-splice-*` name is splice-local: consumed here or by a mode, never forwarded upstream. */
    public fun privateHeader(name: String): Boolean = name.startsWith("x-splice-", ignoreCase = true)

    /** Local headers a mode's turn observer may see: splice's own and Claude Code's session and subagent ids. */
    public fun lifecycleHeader(name: String): Boolean = privateHeader(name) ||
        name.equals(SESSION_HEADER, true) || name.equals(AGENT_HEADER, true) ||
        name.equals(PARENT_AGENT_HEADER, true)
}
