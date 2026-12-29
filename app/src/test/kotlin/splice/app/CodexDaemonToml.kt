package splice.app

import java.nio.file.Path

private const val CODEX_QUIRKS = "{ store = false, account_id_header = true, cache_key = \"first-message-hash\", " +
    "summary_field = true, zstd_request_body = true }"

/** The splice.toml of a daemon with one codex head, `claudex`, on a ChatGPT login. */
internal object CodexDaemonToml {
    fun of(controlPort: Int, headPort: Int, baseUrl: String, authFile: Path): String = """
        [daemon]
        control_port = $controlPort

        [providers.codex]
        dialect = "openai-responses"
        base_url = "$baseUrl"
        auth = { kind = "chatgpt-oauth", file = "${authFile.toString().replace("\\", "/")}" }
        quirks = $CODEX_QUIRKS

        [[providers.codex.models]]
        id = "gpt-5.6-sol"
        label = "Sol"
        context_window = 272000

        [heads.claudex]
        provider = "codex"
        port = $headPort
        discovery_prefix = "claude-codex--"
        pinned_model = "gpt-5.6-sol"
    """.trimIndent()
}
