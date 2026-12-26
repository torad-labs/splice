package splice.core.client

/** Splice's internal continuity identity within a client session, independent of upstream routing and prompt cache. */
public object AgentConversationKey {
    /** Main-thread keys retain their established identity; subagents qualify the opening with their own id. */
    public fun of(opening: String, agentId: String?): String =
        if (agentId.isNullOrEmpty()) opening else "$opening$AGENT_MARK$agentId"

    /** Whether [key], built by [of], belongs to a subagent rather than its session's main thread. */
    public fun subagent(key: String): Boolean = AGENT_MARK in key
}

// The separator [AgentConversationKey.of] writes between a subagent's opening and its id.
private const val AGENT_MARK: String = "\u0000agent\u0000"
