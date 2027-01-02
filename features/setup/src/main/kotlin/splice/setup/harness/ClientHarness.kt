// NEW: the coding harnesses other than Claude Code that run on the gateway, in one place (Jan 2, 2027). A client
// harness is a program a person types into, which asks a gateway for its turns: OpenCode, Pi, Codex CLI. It is not
// `features/harness`, which is Splice's own loop that answers a tool the gateway offers. Each entry says which API the
// program speaks, where its config lives, how that config points it at a gateway, and what is known not to work.
// `splice harness` prints this, and whatever writes a harness's config reads the same entry. The facts were read off
// each program's own requests against a local recorder, at the version `tested` names.
package splice.setup.harness

import splice.core.config.UserHome
import splice.core.util.EnvReader
import java.nio.file.Path

/** The API a client harness asks a gateway in, and the route under `/gateway/v1` that answers it. */
internal enum class ClientApi(val wire: String, val title: String, val route: String) {
    CHAT_COMPLETIONS("chat-completions", "OpenAI Chat Completions", "/chat/completions"),
    RESPONSES("responses", "OpenAI Responses", "/responses"),
}

/** Where a harness keeps the file that names its providers: under the folder [variable] names when it names one,
 *  else in [home] under the person's home. Both are the harness's own rule, read from its documentation and a run. */
internal class HarnessConfigPlace(
    val variable: String,
    private val under: String,
    private val home: String,
    private val file: String,
) {
    /** The file as [env] places it. A [variable] no path can spell names nothing. */
    fun path(env: EnvReader): Path {
        val base = UserHome.dir(env)
        val moved = env(variable)?.takeIf(String::isNotBlank)?.let { UserHome.declared(it, base) }
        return (moved?.resolve(under) ?: base.resolve(home)).resolve(file)
    }
}

/** A coding harness a person can point at the gateway. [id] is the name `splice harness` takes and the command
 *  looked for on PATH, [tested] the version whose requests these facts were read from, [pointed] how its config names
 *  a gateway, and [limits] what is known not to work. */
internal enum class ClientHarness(
    val id: String,
    val title: String,
    val api: ClientApi,
    val tested: String,
    val config: HarnessConfigPlace,
    val pointed: String,
    val limits: List<String>,
) {
    OPENCODE(
        id = "opencode",
        title = "OpenCode",
        api = ClientApi.CHAT_COMPLETIONS,
        tested = "1.19.6",
        config = HarnessConfigPlace("XDG_CONFIG_HOME", "opencode", ".config/opencode", "opencode.json"),
        pointed = "a provider under `provider` that uses `@ai-sdk/openai-compatible`, with `options.baseURL` the " +
            "gateway's address and `options.apiKey` a `{file:...}` reference to the key",
        limits = listOf(
            "It never asks a gateway for its models. It offers the models its config lists, each with the context " +
                "window written there, so a model the gateway gains later is not offered until the config names it.",
            "It asks for a title for each new conversation in a request of its own, which is a turn like any other.",
        ),
    ),
    PI(
        id = "pi",
        title = "Pi",
        api = ClientApi.CHAT_COMPLETIONS,
        tested = "1.12.0",
        config = HarnessConfigPlace("PI_CODING_AGENT_DIR", "", ".pi/agent", "models.json"),
        pointed = "a provider under `providers` with `api` set to `openai-completions`, `baseUrl` the gateway's " +
            "address and `apiKey` a `!command` that prints the key",
        limits = listOf(
            "It never asks a gateway for its models. It offers the models its config lists, each with the context " +
                "window written there, so a model the gateway gains later is not offered until the config names it.",
        ),
    ),
    CODEX(
        id = "codex",
        title = "Codex CLI",
        api = ClientApi.RESPONSES,
        tested = "0.180.0",
        config = HarnessConfigPlace("CODEX_HOME", "", ".codex", "config.toml"),
        pointed = "a `[model_providers.<id>]` table with `base_url` the gateway's address and " +
            "`wire_api = \"responses\"`, its key printed by the command under `[model_providers.<id>.auth]`",
        limits = listOf(
            "It speaks OpenAI Responses only, which the gateway answers for a ChatGPT sign-in and for a provider " +
                "set up with `dialect = \"openai-responses\"`. A model of any other provider is refused by name.",
            "Its config file is shared with the ChatGPT desktop app. `model_provider` at the top of that file " +
                "moves the app as well as the command line, so the gateway is named per run or in a profile.",
        ),
    ),
}
