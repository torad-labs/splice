// The Codex provider of a code-mode test: one model that runs in code mode, over a loopback backend.
package splice.app.provider

import splice.codemode.bridge.CodexCodeModeBridge
import splice.codemode.bridge.CodexCodeModeWiring
import splice.core.auth.AuthDescription
import splice.core.auth.Credentials
import splice.core.auth.RefreshableAuthProvider
import splice.core.model.ModelCatalog
import splice.core.model.ModelEntry
import splice.core.turn.ReasoningDisplay
import splice.core.turn.WatchdogBudget
import splice.core.util.LogSink
import splice.dialect.responses.ReasoningSettings
import splice.provider.codex.CodexProvider
import splice.upstream.ProviderLocations
import splice.upstream.ProviderName
import splice.upstream.ProviderTuning
import kotlin.time.Duration.Companion.seconds

internal fun codexCodeModeProvider(
    label: String,
    url: String,
    bridge: CodexCodeModeBridge,
    model: String = "gpt-5.6-sol",
    watchdog: WatchdogBudget = WatchdogBudget(10.seconds, 10.seconds, 30.seconds),
    log: LogSink = LogSink {},
): CodexProvider = CodexProvider(
    tuning = ProviderTuning(
        name = ProviderName(key = "codex", label = label),
        catalog = ModelCatalog(
            discoveryPrefix = "claude-codex--",
            models = listOf(ModelEntry(model, "Stream", contextWindow = 272_000)),
            defaultContextWindow = 272_000,
        ),
        pinnedModel = model,
        auth = object : RefreshableAuthProvider {
            override suspend fun credentials(): Credentials = Credentials.Bearer("test-token")
            override suspend fun refresh(): Credentials = credentials()
            override suspend fun describe(): AuthDescription = AuthDescription(true, "test")
        },
        locations = ProviderLocations(baseUrl = url),
        watchdog = watchdog,
    ),
    reasoning = ReasoningSettings(ReasoningDisplay.TEXT, false, null, null),
    codeMode = CodexCodeModeWiring(bridge = bridge, models = listOf(model)),
    log = log,
)
