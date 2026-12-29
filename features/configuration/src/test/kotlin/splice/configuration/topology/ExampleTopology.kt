package splice.configuration.topology

/** A splice.toml with one provider and one head on it. The head's table is last, so a setting appended here is its. */
internal val exampleTopology = """
    [providers.ex]
    dialect = "openai-chat"
    base_url = "https://api.example.com/v1"
    auth = { kind = "api-key", env = "EX_KEY" }

    [[providers.ex.models]]
    id = "m1"
    context_window = 128000

    [heads.ex]
    provider = "ex"
    port = 8801
    discovery_prefix = "ex/"
    pinned_model = "m1"
""".trimIndent() + "\n"
