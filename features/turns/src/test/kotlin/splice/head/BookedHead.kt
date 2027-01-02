// A real head in front of the scripted provider, keeping its records where a test says. A test sends turns through it and
// then reads what they left: in a file, in the log, or in what the next daemon would load.
package splice.head

import org.junit.jupiter.api.Assertions.assertTrue
import splice.core.model.ModelCatalog
import splice.core.model.ModelEntry
import splice.core.turn.ReasoningDisplay
import splice.core.turn.WatchdogBudget
import splice.dialect.responses.ReasoningSettings
import splice.head.scripted.ClientReader
import splice.head.scripted.ClientRequest
import splice.head.scripted.ScriptedProvider
import splice.head.scripted.VirtualTime
import splice.head.scripted.reply
import splice.upstream.ProviderLocations
import splice.upstream.ProviderName
import splice.upstream.ProviderTuning
import kotlin.time.Duration.Companion.seconds

/** The model a booked head serves. */
internal const val BOOKED_MODEL = "booked-model"

/** The running head, as a test drives it. */
internal class BookedHead(val provider: ScriptedProvider, private val client: ClientReader) {
    /** One whole turn: the client's request, answered to its end. */
    suspend fun turn(request: ClientRequest = ClientRequest()) {
        val answer = client.send(request)
        assertTrue(answer.completed, answer.describe())
    }
}

/** Runs [test] on a head built from [deps] and stops the head, which settles every record it still owed. The provider
 *  answers "Done." for 12 input tokens and 5 output tokens until [test] scripts something else. */
internal suspend fun withBookedHead(deps: HeadDeps, test: suspend BookedHead.() -> Unit) {
    val time = VirtualTime(autoAdvance = true)
    val provider = ScriptedProvider(time)
    provider.start()
    provider.script(reply { responsesAnswer("Done.") })
    val head = HeadServer(
        provider = TestResponsesProvider(
            tuning = ProviderTuning(
                name = ProviderName(key = "booked", label = "booked"),
                catalog = ModelCatalog(
                    discoveryPrefix = "claude-booked--",
                    models = listOf(ModelEntry(BOOKED_MODEL, "Booked", contextWindow = 200_000)),
                    defaultContextWindow = 200_000,
                ),
                pinnedModel = BOOKED_MODEL,
                auth = SignedInAuth(),
                locations = ProviderLocations(baseUrl = provider.baseUrl),
                watchdog = WatchdogBudget(30.seconds, 30.seconds, 30.seconds),
            ),
            reasoning = ReasoningSettings(ReasoningDisplay.TEXT, false, "high", "detailed"),
        ),
        listenPort = 0,
        deps = deps,
    )
    try {
        head.start()
        awaitListening(head.port)
        ClientReader(head.port, "claude-booked--$BOOKED_MODEL").use { BookedHead(provider, it).test() }
    } finally {
        head.stop()
        provider.stop()
        time.close()
    }
}
