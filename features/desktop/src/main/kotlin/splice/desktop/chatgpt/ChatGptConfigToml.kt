// NEW: ChatGPT (Splice). What splice writes in the `config.toml` of the Codex home the ChatGPT app reads when
// `splice launch chatgpt-desktop` opens it: the provider the app talks to, which is the local gateway.
//
//   model_provider = "splice"
//   web_search = "disabled"
//
//   [model_providers.splice]
//   name = "Splice"
//   base_url = "http://127.0.0.1:<control port>/gateway/v1"
//   wire_api = "responses"
//   supports_websockets = false
//
//   [model_providers.splice.capabilities]
//   remote_compaction = "unsupported"
//
//   [model_providers.splice.auth]
//   command = "<state dir>/chatgpt-credential"
//
// The app writes this file too (its plugins, its MCP servers, what the person sets in its settings), so splice edits
// it in place: `model_provider` and the `[model_providers.splice]` tables are splice's and are written at each
// launch; every other line stays as it was. `web_search` is written only where the file sets none: the gateway sends
// a request to its provider as it came, and a provider that is not OpenAI refuses OpenAI's hosted search tool, so it
// starts off and stays the person's to change. No key is written: the entry names the command that prints it.
package splice.desktop.chatgpt

import kotlinx.serialization.json.JsonPrimitive
import splice.core.topology.toml.TomlKeys
import splice.topology.toml.TomlEmit
import splice.topology.toml.TomlTokens
import java.nio.file.Path

internal class ChatGptConfigToml {
    private val scan = TomlTokens()
    private val emit = TomlEmit(TomlKeys(TomlKeys.Controls.SHORT))

    /** [existing] with the app on the gateway at [baseUrl], whose key [credential] prints; the rest as it was. */
    public fun onGateway(existing: String, baseUrl: String, credential: Path): String {
        val top = ArrayList<String>()
        val tables = ArrayList<String>()
        var inTables = false
        var own = false
        var search = false
        scan.statements(existing.replace("\r\n", "\n")).forEach { statement ->
            val header = statement.header
            if (header != null) {
                inTables = true
                own = !statement.arrayTable && header.take(PROVIDER_PATH.size) == PROVIDER_PATH
            }
            when {
                own -> Unit
                inTables -> tables += statement.original
                statement.key == MODEL_PROVIDER -> Unit
                else -> {
                    if (statement.key == WEB_SEARCH) search = true
                    top += statement.original
                }
            }
        }
        val lead = listOfNotNull(
            row(MODEL_PROVIDER, JsonPrimitive(PROVIDER_ID)),
            row(WEB_SEARCH, JsonPrimitive(SEARCH_OFF)).takeUnless { search },
        )
        val parts = listOf(
            (lead + top.dropWhile(String::isBlank).dropLastWhile(String::isBlank)).joinToString("\n"),
            tables.dropLastWhile(String::isBlank).joinToString("\n"),
            provider(baseUrl, credential),
        )
        return parts.filter(String::isNotEmpty).joinToString("\n\n") + "\n"
    }

    private fun provider(baseUrl: String, credential: Path): String {
        val name = emit.key(PROVIDER_ID)
        return listOf(
            "[$MODEL_PROVIDERS.$name]",
            row("name", JsonPrimitive(PROVIDER_NAME)),
            row("base_url", JsonPrimitive(baseUrl)),
            row("wire_api", JsonPrimitive("responses")),
            // Responses over a WebSocket stays off unless the person turns it on in splice.
            row("supports_websockets", JsonPrimitive(false)),
            "",
            // The gateway has no `/responses/compact`: the app compacts a thread with an ordinary turn.
            "[$MODEL_PROVIDERS.$name.capabilities]",
            row("remote_compaction", JsonPrimitive("unsupported")),
            "",
            "[$MODEL_PROVIDERS.$name.auth]",
            row("command", JsonPrimitive(credential.toAbsolutePath().toString())),
        ).joinToString("\n")
    }

    private fun row(key: String, value: JsonPrimitive): String = emit.line(listOf(key), value).trimEnd('\n')
}

private const val MODEL_PROVIDER = "model_provider"
private const val WEB_SEARCH = "web_search"
private const val SEARCH_OFF = "disabled"
private const val MODEL_PROVIDERS = "model_providers"

// The provider entry's id in the file and the name the app shows for it.
private const val PROVIDER_ID = "splice"
private const val PROVIDER_NAME = "Splice"
private val PROVIDER_PATH = listOf(MODEL_PROVIDERS, PROVIDER_ID)
