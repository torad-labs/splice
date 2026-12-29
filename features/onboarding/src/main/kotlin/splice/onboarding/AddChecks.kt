// NEW: v0.4.0 FEATURES.md §1 — the checks `splice add` runs BEFORE it writes anything — the
// candidate TOML parses, the credential is present, the base URL answers, the chosen models are
// listed where the dialect publishes a list — and the ONE optional live turn the operator can ask
// for. Network goes through one seam so the command is tested without a socket.
package splice.onboarding

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import splice.accounts.status.CredentialPresence
import splice.core.json.SpliceJson
import splice.core.model.ListedRows
import splice.core.model.ListedWindows
import splice.core.model.ModelEntry
import splice.core.terminal.TerminalOutput
import splice.core.topology.AuthKind
import splice.core.topology.AuthKindRegistry
import splice.core.topology.Dialect
import splice.core.topology.ProviderConfig
import splice.core.topology.Topology
import splice.core.topology.catalog.ModelListHeaders
import splice.core.util.Cancellables
import splice.core.util.EnvReader
import splice.core.util.HandledFailures
import splice.core.wire.HttpStatus
import splice.oauth.StoredCredential
import splice.topology.TopologyLoader
import java.nio.file.Path

private const val HTTP_OK = 200
private const val LIVE_MAX_TOKENS = 8

/** Where the three runtimes v0.4.0 names serve their OpenAI-compatible API by default: Ollama, LM Studio, vLLM. */
private val LOCAL_RUNTIME_ENDPOINTS = listOf(
    "http://localhost:11434/v1",
    "http://localhost:1234/v1",
    "http://localhost:8000/v1",
)

/** [output] takes the one line an unreadable credential file raises (CredentialPresence, DR-70). */
internal class AddChecks(
    output: TerminalOutput,
    private val http: AddHttp = JdkAddHttp(),
    private val localRows: LocalRuntimeRows = LocalRuntimeRows { _, _, _ -> LocalRowsAnswer() },
) {
    private val json = SpliceJson.ignoreUnknown
    private val presence = CredentialPresence(output)
    private val credentialFile = AddCredentialFile(json)
    private val credentials = StoredCredential(json)

    /** Replaces assumed [DEFAULT_WINDOW] values on undeclared `--model id` rows when the endpoint reports a smaller
     *  served window, so omitting `:window` adopts what the server actually serves instead of refusing. */
    fun adoptUndeclaredWindows(c: AddCandidate, profiles: AddProfiles, env: EnvReader): AddCandidate {
        if (c.undeclaredWindowIds.isEmpty()) return c
        val known = servedModels(c, env) as? ListedModels.Listed ?: return c
        val models = c.resolved.models.map { adopted(it, known) }
        if (models == c.resolved.models) return c
        val resolved = c.resolved.copy(models = models)
        val appended = if (c.extending) {
            profiles.modelsToml(resolved, c.key)
        } else {
            profiles.toml(resolved, c.key, c.family)
        }
        val file = c.file.copy(appended = appended)
        val topology = parses(file.text)
            .onFailure { HandledFailures.record("add_checks.adopt_window_parse", it) }
            .getOrNull() ?: return c
        return c.copy(
            file = file,
            topology = topology,
            provider = topology.providers.getValue(c.key),
            resolved = resolved,
        )
    }

    /** [model] at the window the endpoint serves, when nobody declared one and that is smaller. */
    private fun adopted(model: AddModel, known: ListedModels.Listed): AddModel {
        if (model.windowDeclared) return model
        val served = known.ceiling(model.id) ?: known.window(model.id) ?: return model
        return if (served in 1L until model.contextWindow) model.copy(contextWindow = served) else model
    }

    /** The models the endpoint lists, with the windows a local runtime reports for the rows [c] adds. */
    private fun servedModels(c: AddCandidate, env: EnvReader): ListedModels {
        val local = c.resolved.provider.authKind == API_KEY && !c.resolved.provider.requiresKey
        val keyEnv = c.provider.auth.effectiveApiKeyEnv(c.key)
        val checkEnv = if (local) {
            EnvReader { name -> if (name == keyEnv) RUNTIME_KEY_PLACEHOLDER else env(name) }
        } else {
            env
        }
        val listed = listedModels(c.provider, c.key, checkEnv)
        if (!local && !c.provider.isLocal) return listed
        val undeclared = c.undeclaredWindowIds
        val probeRows = c.rows.associate { row ->
            val declared = c.provider.declaredWindowFor(row.id, c.provider.contextWindow)
            row.id to declared.takeIf { row.id !in undeclared }
        }
        val runtime = localRows(c.provider, credentials.bearer(c.provider, c.key, checkEnv), probeRows)
        return listed.withServed(runtime.windows)
    }

    /** Every check an add runs before it writes, in the order they print; [live] adds the one turn.
     *  V4-220: one list for the CLI and the console, so neither can save past a check the other runs. */
    fun all(c: AddCandidate, live: Boolean, env: EnvReader): List<AddCheck> {
        val local = c.resolved.provider.authKind == API_KEY && !c.resolved.provider.requiresKey
        val keyEnv = c.provider.auth.effectiveApiKeyEnv(c.key)
        // Local runtimes need no operator key. Checks present only the non-secret placeholder,
        // never a real key the operator may have stored under the same env name.
        val checkEnv = if (local) {
            EnvReader { name -> if (name == keyEnv) RUNTIME_KEY_PLACEHOLDER else env(name) }
        } else {
            env
        }
        val listed = listedModels(c.provider, c.key, checkEnv)
        // A runtime on this machine is asked whatever the profile, as boot asks it (ProviderConfig.isLocal).
        val runtime = if (local || c.provider.isLocal) {
            // The provider's own context_window is served over every row, so it is the window the runtime must allow.
            val windows = c.rows.associate { it.id to c.provider.declaredWindowFor(it.id, c.provider.contextWindow) }
            localRows(c.provider, credentials.bearer(c.provider, c.key, checkEnv), windows)
        } else {
            LocalRowsAnswer()
        }
        val refused = runtime.refused.entries.joinToString("; ") { (id, why) -> "$id: $why" }
        return listOf(credential(c, env), reachable(c.provider.baseUrl)) + AddModelChecks.rows(
            c.resolved.policy.clientRoster,
            modelsListed(c.models, listed, c.resolved.policy.listAuthoritative),
            modelWindows(c.rows, listed.withServed(runtime.windows), runtime.unchecked),
        ) + listOfNotNull(
            refused.ifEmpty { null }?.let { AddCheck("local runtime", false, "the runtime refuses $it") },
            runtime.unchecked?.let { AddCheck("local runtime", true, "rows not checked: $it") },
            if (live) AddModelChecks.liveCheck(this, c, listed, checkEnv) else null,
        )
    }

    /** The well-known local runtime endpoints that answer a model list right now, in the order they are probed.
     *  A runtime the operator started elsewhere is not found; it still takes --base-url. */
    fun localEndpoints(): List<String> =
        LOCAL_RUNTIME_ENDPOINTS.filter { http("GET", "$it/models", emptyMap(), null)?.status == HTTP_OK }

    /** The candidate file must parse as a topology before anyone is asked to sign in. */
    fun parses(text: String): Result<Topology> = Cancellables.runCatchingCancellable { TopologyLoader.parse(text) }

    /** A local runtime does not ask the operator for a key; save stores its non-secret placeholder. */
    fun credential(c: AddCandidate, env: EnvReader): AddCheck =
        if (c.resolved.provider.authKind == API_KEY && !c.resolved.provider.requiresKey) {
            AddCheck("credential", true, "local runtime needs no operator key")
        } else {
            credential(c.key, c.provider, env)
        }

    /** Present AND usable: an OAuth file must carry token material the daemon could serve or refresh. A head that
     *  forwards the person's own Claude login holds no credential, and says so: it read "present" until Nov 11, 2026,
     *  on a machine where nobody had signed in. */
    fun credential(key: String, provider: ProviderConfig, env: EnvReader): AddCheck {
        val kind = provider.auth.kind
        if (kind == AuthKind.Client.wire) return AddCheck("credential", true, FORWARDED_LOGIN)
        val problem = when {
            !presence.configured(key, provider, env) -> "no credential for '$key' ($kind)"
            AuthKindRegistry.isOAuth(kind) -> oauthPath(provider)?.let { credentialFile.problem(it, kind) }
            else -> null
        }
        val oauth = AuthKindRegistry.isOAuth(kind)
        val usable = if (problem == null && oauth) "usable (unexpired or refreshable)" else "present"
        return AddCheck("credential", problem == null, problem ?: usable)
    }

    /** [StoredCredential] owns where a kind keeps its file (2026-09-22), so this check and
     *  `splice models`' bearer lookup cannot drift into two answers. */
    private fun oauthPath(provider: ProviderConfig): Path? = credentials.pathFor(provider)

    /** Any HTTP answer counts — an unauthenticated 401 still proves the endpoint is there. V4-266: so
     *  the line says that, not the status, which beside a green tick read as a failure (a 403). */
    fun reachable(baseUrl: String): AddCheck {
        val reply = http("GET", baseUrl, emptyMap(), null)
        val detail = if (reply != null) "reachable at $baseUrl" else "nothing answers at $baseUrl"
        val silent = AddFinding(AddCause.NO_ANSWER, at = baseUrl).takeIf { reply == null }
        return AddCheck("base url", reply != null, detail, silent)
    }

    /** The endpoint's model list where the dialect publishes one and splice can read it: openai-chat and openai-responses
     *  (the Codex backend with its client_version query, or an API-key endpoint), at the one URL `splice models` asks.
     *  A passthrough head on a login forwards the person's own, so splice holds nothing to ask with; one on an API key
     *  (DeepSeek) is asked with that key. A list the endpoint cannot serve is [ListedModels.Unreadable]; on
     *  openai-responses it does not stop the add. */
    fun listedModels(provider: ProviderConfig, key: String, env: EnvReader): ListedModels {
        val passthrough = provider.dialect == Dialect.ANTHROPIC_PASSTHROUGH
        if (provider.auth.kind == AuthKind.Client.wire) return ListedModels.NoCredential
        // A server with no model list is normal, and the person typed the models themselves, so a missing or
        // unreadable list never stops an add. Only a key the server refuses on an openai-chat
        // or an API-key passthrough endpoint does: the key would fail the first request too.
        val refusesCredential = provider.dialect == Dialect.OPENAI_CHAT || passthrough
        val url = provider.rosterUrl
        // Asked as `splice models` and the daemon ask it: an Anthropic list for its largest page (Dialect.listPage),
        // with the key where the dialect carries it and the provider's own extra_headers winning (ModelListHeaders).
        val headers = ModelListHeaders.presenting(provider, credentials.bearer(provider, key, env))
        val reply = http("GET", provider.dialect.listPage(url), headers, null)
        return when {
            reply == null -> ListedModels.Unreadable(
                "nothing answers at $url",
                blocking = false,
                AddFinding(AddCause.NO_ANSWER, at = url),
            )
            reply.status != HTTP_OK -> ListedModels.Unreadable(
                "HTTP ${reply.status} from $url",
                blocking = refusesCredential && reply.status in listOf(HttpStatus.UNAUTHORIZED, HttpStatus.FORBIDDEN),
                AddFinding(AddCause.HTTP_STATUS, reply.status, url),
            )
            else -> parsedList(reply.body, url, provider.dialect)
        }
    }

    /** The list as discovery reads it (ListedRows, ListedWindows): under either envelope, `{"data": [...]}` or the
     *  Codex backend's `{"models": [...]}`, or a bare array. A body that holds no list, or rows none of which has an
     *  id, is no list rather than an endpoint listing nothing, which would refuse every entered model as unlisted. */
    private fun parsedList(body: String, url: String, dialect: Dialect): ListedModels {
        val noList = ListedModels.Unreadable(
            "$url did not answer with a model list",
            blocking = false,
            AddFinding(AddCause.NO_LIST, at = url),
        )
        return Cancellables.runCatchingCancellable { ListedRows.of(json.parseToJsonElement(body)) }.fold(
            onSuccess = { rows -> rows?.let { listed(it, dialect) } ?: noList },
            onFailure = { noList },
        )
    }

    /** The [rows]' ids, the other names each answers to (its `aliases`, and the undated one [dialect] lists it under)
     *  and the windows each states; null when there are rows and none has an id. */
    private fun listed(rows: List<JsonObject>, dialect: Dialect): ListedModels.Listed? {
        val named = rows.mapNotNull { row -> ListedRows.id(row)?.let { it to row } }
        if (rows.isNotEmpty() && named.isEmpty()) return null
        val ids = named.map { it.first }
        val windows = named.mapNotNull { (id, row) -> ListedWindows.context(row)?.takeIf { it > 0 }?.let { id to it } }
        val maxima = named.mapNotNull { (id, row) -> ListedWindows.max(row)?.let { id to it } }
        val aliases = named.flatMap { (id, row) ->
            ListedRows.aliases(row, dialect).filter { it !in ids }.map { it to id }
        }
        return ListedModels.Listed(ids, windows.toMap(), aliases.distinctBy { it.first }.toMap(), maxima.toMap())
    }

    fun modelsListed(models: List<String>, listed: ListedModels, authoritative: Boolean = true): AddCheck =
        AddModelChecks.listed(models, listed, authoritative)

    fun modelWindows(models: List<ModelEntry>, listed: ListedModels, unchecked: String? = null): AddCheck =
        AddModelChecks.windows(models, listed, unchecked)

    /** The console's direct check supports openai-chat with a splice-held key only.
     *  The CLI instead checks the installed command after saving, through AddPorts.liveTurn. */
    fun liveTurn(provider: ProviderConfig, key: String, model: String, env: EnvReader): AddCheck {
        val bearer = apiKey(provider, key, env)
        if (provider.dialect != Dialect.OPENAI_CHAT || bearer == null) {
            val why = "no live turn is possible for ${provider.dialect} without a splice-held key"
            return AddCheck("live turn", false, why)
        }
        val body = buildJsonObject {
            put("model", model)
            put("max_tokens", LIVE_MAX_TOKENS)
            put(
                "messages",
                buildJsonArray {
                    add(
                        buildJsonObject {
                            put("role", "user")
                            put("content", "Reply with the single word pong.")
                        },
                    )
                },
            )
        }
        val sent = mapOf("Authorization" to "Bearer $bearer")
        val reply = http("POST", provider.baseUrl.trimEnd('/') + "/chat/completions", sent, body.toString())
        val detail = reply?.let { "HTTP ${it.status} (${it.body.length} characters)" } ?: "no answer from the endpoint"
        val finding = reply?.let { AddFinding(AddCause.HTTP_STATUS, it.status) } ?: AddFinding(AddCause.NO_ANSWER)
        return AddCheck("live turn", reply?.status == HTTP_OK, detail, finding.takeIf { reply?.status != HTTP_OK })
    }

    /** [StoredCredential] owns this too (2026-09-22), for the same reason [oauthPath] delegates. */
    private fun apiKey(provider: ProviderConfig, key: String, env: EnvReader): String? =
        credentials.apiKey(provider, key, env)
}

/** What the credential check says of a provider whose models run on the Claude logins splice may use. */
private const val FORWARDED_LOGIN =
    "none in splice.toml: the gateway reads your Claude Code login from ~/.claude and serves accounts added to splice"
