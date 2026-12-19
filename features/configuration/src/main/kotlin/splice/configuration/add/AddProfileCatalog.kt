// Built-in provider profiles `splice add` knows, as DATA: wire dialect, auth kind, base URL, and vendor quirks.
// Built-in cloud providers discover their models live from their API — never hardcoded here. Only `local` and custom
// `api-key` endpoints accept/prompt manual `[[providers.*.models]]` rows.
package splice.configuration.add

private const val ANTHROPIC_PASSTHROUGH = "anthropic-passthrough"
private const val OPENAI_RESPONSES = "openai-responses"
private const val OPENAI_CHAT = "openai-chat"

/** Shared with AddProfiles.kt across the 2026-09-16 split. */
internal const val API_KEY = "api-key"

private val DEEPSEEK_BLOCKS = listOf(
    "text",
    "tool_reference",
    "image",
    "document",
    "server_tool_use",
    "tool_use",
    "tool_result",
    "web_search_tool_result",
    "thinking",
).joinToString { block -> "\"" + block + "\"" }

/** The vendor rows, one per auth-kind/dialect pair. A class rather than a top-level val so the
 *  catalogue has a name the wizard and `splice add` both reach for. */
internal class AddProfileCatalog {

    val rows: List<AddProfile> = listOf(
        AddProfile(
            name = "codex",
            baseUrl = "https://chatgpt.com/backend-api/codex",
            provider = AddProviderSpec(
                dialect = OPENAI_RESPONSES,
                authKind = "chatgpt-oauth",
            ),
            head = AddHeadSpec(key = "codex"),
            labels = AddLabels(summary = "ChatGPT subscription over the Responses API (browser sign-in)"),
            policy = AddModelPolicy(discoverModels = true),
            models = emptyList(),
        ),
        AddProfile(
            name = "grok",
            baseUrl = "https://api.x.ai/v1",
            provider = AddProviderSpec(
                dialect = OPENAI_RESPONSES,
                authKind = "grok-oauth",
                extra = listOf("""discovery = { exclude = ["grok-imagine-*"] }"""),
            ),
            head = AddHeadSpec(key = "grok"),
            labels = AddLabels(summary = "xAI SuperGrok subscription over the Responses API (browser sign-in)"),
            policy = AddModelPolicy(discoverModels = true),
            models = emptyList(),
        ),
        AddProfile(
            name = "kimi",
            baseUrl = "https://api.kimi.com/coding",
            provider = AddProviderSpec(
                dialect = ANTHROPIC_PASSTHROUGH,
                authKind = "kimi-oauth",
            ),
            head = AddHeadSpec(key = "kimi"),
            labels = AddLabels(summary = "Moonshot Kimi subscription over the Anthropic wire (device sign-in)"),
            policy = AddModelPolicy(discoverModels = true),
            models = emptyList(),
        ),
        AddProfile(
            name = "muse",
            baseUrl = "https://api.meta.ai/v1",
            provider = AddProviderSpec(
                dialect = OPENAI_RESPONSES,
                authKind = "muse-oauth",
                extra = listOf("""discovery = { exclude = ["sam-*", "muse-voice-*", "muse-image-*"] }"""),
            ),
            head = AddHeadSpec(key = "muse"),
            labels = AddLabels(summary = "Meta Muse subscription over the Responses wire (device sign-in)"),
            policy = AddModelPolicy(discoverModels = true),
            models = emptyList(),
        ),
        AddProfile(
            name = "deepseek",
            baseUrl = "https://api.deepseek.com/anthropic",
            provider = AddProviderSpec(
                dialect = ANTHROPIC_PASSTHROUGH,
                authKind = API_KEY,
                extra = listOf(
                    "# DeepSeek list their models at the API root, not under the /anthropic base this dials.",
                    "models_url = \"https://api.deepseek.com/models\"",
                    "[providers.$KEY_SLOT.quirks]",
                    "# Only the blocks DeepSeek's compatibility table marks Supported.",
                    "block_allowlist = [" + DEEPSEEK_BLOCKS + "]",
                    "# cache_control is ignored upstream, so sending it is pure wire weight.",
                    "strip_cache_control = true",
                    "# A truncated stream is resumed by re-POSTing with the partial answer appended.",
                    "reanchor_prefill = true",
                ),
            ),
            head = AddHeadSpec(key = "deepseek"),
            labels = AddLabels(summary = "DeepSeek over its Anthropic-format endpoint (API key)"),
            policy = AddModelPolicy(discoverModels = true),
            models = emptyList(),
        ),
        AddProfile(
            name = "openrouter",
            baseUrl = "https://openrouter.ai/api/v1",
            provider = AddProviderSpec(
                dialect = OPENAI_CHAT,
                authKind = API_KEY,
                extra = listOf("""discovery = { exclude = ["*:batch", "*:free"] }"""),
            ),
            head = AddHeadSpec(key = "openrouter"),
            labels = AddLabels(summary = "OpenRouter API-key route (many vendors, one key)"),
            policy = AddModelPolicy(discoverModels = true),
            models = emptyList(),
        ),
        AddProfile(
            name = "claude",
            baseUrl = "https://api.anthropic.com",
            provider = AddProviderSpec(
                dialect = ANTHROPIC_PASSTHROUGH,
                authKind = "client",
                extra = listOf("""extra_headers = { anthropic-version = "2023-06-01" }"""),
            ),
            head = AddHeadSpec(key = "claude"),
            labels = AddLabels(
                summary = "Anthropic, on your Claude Code sign-in or accounts added on splice's accounts page",
            ),
            policy = AddModelPolicy(clientRoster = true, discoverModels = true),
            models = emptyList(),
        ),
        AddProfile(
            name = "local",
            baseUrl = null,
            provider = AddProviderSpec(
                dialect = OPENAI_CHAT,
                authKind = API_KEY,
                requiresKey = false,
            ),
            head = AddHeadSpec(key = ""),
            labels = AddLabels(summary = "a local OpenAI-compatible model endpoint (no API key)"),
            policy = AddModelPolicy(listAuthoritative = false),
            models = emptyList(),
        ),
        AddProfile(
            name = "api-key",
            baseUrl = null,
            provider = AddProviderSpec(
                dialect = OPENAI_CHAT,
                authKind = API_KEY,
            ),
            head = AddHeadSpec(key = ""),
            labels = AddLabels(summary = "any OpenAI-compatible chat endpoint with an API key (OpenRouter, Fireworks)"),
            models = emptyList(),
        ),
    )
}
