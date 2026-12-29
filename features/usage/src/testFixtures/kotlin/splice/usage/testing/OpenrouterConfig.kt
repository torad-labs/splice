package splice.usage.testing

import java.nio.file.Files
import java.nio.file.Path

/** A splice.toml that declares one `openrouter` provider and one head of the same name. */
object OpenrouterConfig {
    /** Writes the file fresh under [directory] and returns its path, the value SPLICE_CONFIG takes. */
    fun write(directory: Path): Path {
        val config = directory.resolve("splice.toml")
        Files.writeString(
            config,
            """
            [providers.openrouter]
            dialect = "openai-chat"
            base_url = "https://example.invalid/v1"
            auth = { kind = "api-key", env = "OPENROUTER_API_KEY" }
            [heads.openrouter]
            provider = "openrouter"
            port = 3101
            discovery_prefix = "claude-openrouter--"
            pinned_model = "m"
            """.trimIndent() + "\n",
        )
        return config
    }
}
