// NEW: a head in front of the scripted provider that keeps its compaction answers in the store the test gives it, so
// two heads can share one folder as a retiring daemon and the next one do.
package splice.head.compact

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assertions.fail
import splice.core.auth.AuthDescription
import splice.core.auth.Credentials
import splice.core.auth.RefreshableAuthProvider
import splice.core.model.ModelCatalog
import splice.core.model.ModelEntry
import splice.core.turn.WatchdogBudget
import splice.dialect.anthropic.PassthroughProvider
import splice.dialect.anthropic.PassthroughQuirks
import splice.head.HeadDeps
import splice.head.HeadServer
import splice.head.awaitListening
import splice.head.headDeps
import splice.head.scripted.ClientReader
import splice.head.scripted.ClientRequest
import splice.head.scripted.ScriptedProvider
import splice.head.scripted.VirtualTime
import splice.upstream.ProviderLocations
import splice.upstream.ProviderName
import splice.upstream.ProviderTuning
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.time.Duration.Companion.hours

/** Claude Code's summarizer instruction, which makes a request a compaction (CompactClassifier). */
private const val COMPACTION_SYSTEM = "You are tasked with summarizing conversations for another agent."

private const val MODEL = "model"
private const val PREFIX = "claude-scripted--"
private const val WINDOW = 200_000L

/** How often a test looks again at a head's log, in real time, and how many looks make twenty seconds. */
private const val LOOK_AGAIN_MS = 10L
private const val MAX_LOOKS = 2_000

private object CompactionHeadAuth : RefreshableAuthProvider {
    override suspend fun credentials(): Credentials = Credentials.Bearer("scripted-token", "scripted-account")
    override suspend fun refresh(): Credentials = credentials()
    override suspend fun describe(): AuthDescription = AuthDescription(present = true, kind = "scripted")
}

/** One running head on [provider]: its own files in [dir], its elapsed time on [time], its answers in [recordings]. */
internal class CompactionHead private constructor(private val server: HeadServer, private val lines: List<String>) {
    /** How many recordings its replay holds in memory. */
    val held: Int get() = server.compactionReplay.held().size

    val port: Int get() = server.port

    val client: ClientReader = ClientReader(server.port, "$PREFIX$MODEL")

    /** Returns once [fragment] is in the head's log: a detached drive signals nothing else. */
    suspend fun awaitLog(fragment: String) {
        withContext(Dispatchers.Default) {
            repeat(MAX_LOOKS) {
                if (lines.any { fragment in it }) return@withContext
                delay(LOOK_AGAIN_MS)
            }
            fail<Unit>("the head never logged \"$fragment\":\n${lines.joinToString("\n")}")
        }
    }

    /** Sends [compaction], and hangs up once [text] of its answer arrived, so the turn goes on without its client. */
    suspend fun leaveMidway(compaction: ClientRequest, text: String) {
        val first = client.open(compaction)
        first.awaitText(text)
        first.hangUp()
        awaitLog("continues detached")
    }

    suspend fun stop() {
        client.close()
        server.stop()
    }

    companion object {
        fun compaction(session: String): ClientRequest =
            ClientRequest(session = session, extra = buildJsonObject { put("system", COMPACTION_SYSTEM) })

        suspend fun start(
            provider: ScriptedProvider,
            dir: Path,
            recordings: CompactionRecordings,
            time: VirtualTime,
        ): CompactionHead {
            val lines = CopyOnWriteArrayList<String>()
            val base = headDeps(
                Files.createDirectories(dir),
                log = { lines += it },
                seams = HeadDeps.HeadSeams(clock = time.elapsed),
            )
            val compaction = base.stores.compaction.copy(compactionRecordings = recordings)
            val server = HeadServer(
                PassthroughProvider(tuning(provider.baseUrl), PassthroughQuirks("scripted")),
                listenPort = 0,
                deps = base.copy(
                    stores = base.stores.copy(compaction = compaction),
                    policy = base.policy.copy(stopDrainMs = 0),
                ),
            )
            server.start()
            awaitListening(server.port)
            return CompactionHead(server, lines)
        }

        private fun tuning(baseUrl: String) = ProviderTuning(
            name = ProviderName(key = "scripted", label = "scripted"),
            catalog = ModelCatalog(
                discoveryPrefix = PREFIX,
                models = listOf(ModelEntry(MODEL, "Scripted", contextWindow = WINDOW)),
                defaultContextWindow = WINDOW,
            ),
            pinnedModel = MODEL,
            auth = CompactionHeadAuth,
            locations = ProviderLocations(baseUrl = baseUrl),
            watchdog = WatchdogBudget(12.hours, 12.hours, 12.hours),
        )
    }
}
