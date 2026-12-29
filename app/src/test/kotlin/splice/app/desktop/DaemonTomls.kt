// The splice.toml blocks several daemon tests boot from.
package splice.app.desktop

import java.nio.file.Files
import java.nio.file.Path

/** One Anthropic provider at [base], its key in [key], and the one head on it, which serves Claude Opus 5.5. */
internal fun anthropicHeadToml(controlPort: Int, headPort: Int, base: String, key: Path): String = """
    [daemon]
    control_port = $controlPort

    [providers.anthropic]
    dialect = "anthropic-passthrough"
    base_url = "$base"
    auth = { kind = "api-key", file = "${key.toString().replace("\\", "/")}" }
    [[providers.anthropic.models]]
    id = "claude-opus-5-5"
    context_window = 200000

    [heads.anthropic]
    provider = "anthropic"
    port = $headPort
    discovery_prefix = "claude-anthropic--"
    pinned_model = "claude-opus-5-5"
    claude = { command = "claude-anthropic" }
""".trimIndent()

/** The chat provider [name] that [server] answers as, serving `<name>-1`, its key in a file it writes under [tmp]. */
internal fun chatProviderToml(tmp: Path, name: String, server: FormatProvider): String {
    val file = tmp.resolve("$name.json").also { Files.writeString(it, """{"api_key":"fixture-$name"}""") }
    return """
        [providers.$name]
        dialect = "openai-chat"
        base_url = "${server.baseUrl}"
        auth = { kind = "api-key", file = "${file.toString().replace("\\", "/")}" }
        [[providers.$name.models]]
        id = "$name-1"
        context_window = 200000
    """.trimIndent()
}
