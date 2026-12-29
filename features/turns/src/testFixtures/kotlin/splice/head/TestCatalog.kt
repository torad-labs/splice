package splice.head

import splice.core.model.ModelCatalog
import splice.core.model.ModelEntry

/** A fresh catalog of the one model most head tests serve: Sol behind the `claude-codex--` prefix, both windows 272,000. */
public fun solCatalog(): ModelCatalog = ModelCatalog(
    discoveryPrefix = "claude-codex--",
    models = listOf(ModelEntry("gpt-5.6-sol", "Sol", contextWindow = 272_000)),
    defaultContextWindow = 272_000,
)
