package splice.topology

import splice.core.topology.Topology

/** splice.toml with the one provider `openrouter`, and lines of a test's own at the end of its table. */
internal object OpenRouterTopology {
    fun parsed(extra: String): Topology = TopologyLoader.parse(
        """
        [providers.openrouter]
        dialect = "openai-chat"
        base_url = "https://openrouter.ai/api/v1"
        auth = { kind = "api-key", env = "OPENROUTER_API_KEY" }
        $extra
        """.trimIndent(),
    )
}
