// The head these tests prepare turns on: Sol over the Responses dialect on one bearer login, at an address nothing
// listens on, because none of them sends a request upstream.
package splice.head

import splice.core.auth.ForeignHostLog
import splice.core.failure.HeadVoice
import splice.core.turn.ReasoningDisplay
import splice.core.turn.WatchdogBudget
import splice.core.version.ClientVersionTracker
import splice.dialect.responses.ReasoningSettings
import splice.head.admission.AdmissionResponses
import splice.head.turn.TurnPreparation
import splice.upstream.ProviderLocations
import splice.upstream.ProviderName
import splice.upstream.ProviderTuning
import splice.upstream.retry.InflightGate
import splice.upstream.transport.UpstreamClient
import java.nio.file.Path
import kotlin.time.Duration.Companion.seconds

internal fun preparedSolProvider(): TestResponsesProvider = TestResponsesProvider(
    tuning = ProviderTuning(
        name = ProviderName(key = "codex", label = "claudex"),
        catalog = solCatalog(),
        pinnedModel = "gpt-5.6-sol",
        auth = TestLoginAuth(),
        locations = ProviderLocations(baseUrl = "http://127.0.0.1"),
        watchdog = WatchdogBudget(5.seconds, 3.seconds, 30.seconds),
    ),
    reasoning = ReasoningSettings(ReasoningDisplay.TEXT, false, "high", "detailed"),
)

/** Deps with room for one turn at a time and a one-second upstream timeout. */
internal fun onePermitDeps(tmp: Path, seams: HeadDeps.HeadSeams = HeadDeps.HeadSeams()): HeadDeps = headDeps(
    tmp = tmp,
    upstream = UpstreamClient(totalTimeoutMs = 1_000),
    gate = InflightGate({ 1 }),
    seams = seams,
)

/** Turn preparation as the head wires it, reporting the client versions it sees to [versions]. */
internal fun turnPreparation(tmp: Path, versions: ClientVersionTracker): TurnPreparation {
    val deps = onePermitDeps(tmp, HeadDeps.HeadSeams(clientVersions = versions))
    return TurnPreparation(
        preparedSolProvider(),
        deps,
        RequestBodyReader(deps.policy.requestReadTimeoutMs),
        AnthropicBodyParse(),
        ClientAuth(
            deps,
            AdmissionResponses(HeadVoice("scripted", loginCommand = null)),
            ForeignHostLog("the test head", deps.log),
        ),
    )
}
