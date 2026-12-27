// NEW: 2026-09-22 — the daemon-start half of model discovery: every head asked at once, and no answer
// ever costs a head its start. The endpoint is a fake HeadModelsSource; the cache is real, under a
// temporary state directory, because surviving a restart is the cache's whole job.
package splice.app.provider

import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.app.roster.HeldBeat
import splice.auth.HeadModelsSource
import splice.core.model.DiscoveredModel
import splice.core.model.ModelEntry
import splice.core.topology.AuthConfig
import splice.core.topology.Dialect
import splice.core.topology.ModelDiscoveryConfig
import splice.core.topology.ProviderConfig
import splice.core.util.ElapsedClock
import splice.core.util.LogSink
import splice.models.discovery.Discovery
import splice.models.list.RosterMiss
import splice.storage.config.StatePaths
import splice.upstream.Ticker
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

private const val LIST_URL = "https://api.example.test/v1/models"

class ModelRostersTest {

    private val provider = ProviderConfig(
        dialect = Dialect.OPENAI_CHAT,
        baseUrl = "https://api.example.test/v1",
        auth = AuthConfig("api-key", env = "TEST_API_KEY"),
    )
    private val lines = mutableListOf<String>()
    private val log = LogSink { synchronized(lines) { lines += it } }
    private val chat = listOf(DiscoveredModel("m-chat", contextWindow = 256_000), DiscoveredModel("m-2"))

    /** An endpoint that is down: asked again, it may answer. */
    private val down = Discovery.Unavailable(LIST_URL, "HTTP 503", RosterMiss.ENDPOINT)

    // These sources answer in-process at once, so the deadline only has to outlast a loaded machine: at 200 ms,
    // three of four heads missed it during the Oct 25 pre-push, while the source that never answers still costs
    // exactly one deadline.
    private fun rosters(
        tmp: Path,
        source: HeadModelsSource,
        deadline: Duration = 5.seconds,
        changed: CredentialChanged? = null,
    ) = ModelRosters(StatePaths(baseOverride = tmp), log, source, deadline = deadline, credentialChanged = changed)

    @Test
    fun `a head's answer is its roster, and is kept for the next start`(@TempDir tmp: Path) = runBlocking {
        val first = rosters(tmp, HeadModelsSource { _, _ -> Discovery.Found(LIST_URL, chat) })
        first.resolve(mapOf("xai" to provider))
        assertEquals(chat, first.forHead("xai"))
        assertEquals(emptyList<DiscoveredModel>(), first.forHead("unasked"))

        // The vendor is down at the next start: the picker keeps what it served last, so a session on
        // a discovered model survives the restart.
        val next = rosters(tmp, HeadModelsSource { _, _ -> down })
        next.resolve(mapOf("xai" to provider))
        assertEquals(chat, next.forHead("xai"))
        assertTrue(lines.any { "HTTP 503" in it && "published last, kept on disk since" in it }, "$lines")
    }

    @Test
    fun `a repriced row is quiet, and a changed list or a row it rules out is said`(@TempDir tmp: Path) = runBlocking {
        var models = listOf(DiscoveredModel("m-1", label = "First"))
        var ruledOut = 0
        val rosters = rosters(tmp, HeadModelsSource { _, _ -> Discovery.Found(LIST_URL, models, ruledOut) })
        rosters.resolve(mapOf("xai" to provider))
        models = listOf(DiscoveredModel("m-1", label = "First, repriced"))
        rosters.resolve(mapOf("xai" to provider))
        assertEquals(1, lines.count { "listed at" in it }, "a changed row under the same ids is quiet: $lines")
        models = models + DiscoveredModel("m-2")
        rosters.resolve(mapOf("xai" to provider))
        assertEquals(2, lines.count { "listed at" in it }, "$lines")
        ruledOut = 1
        rosters.resolve(mapOf("xai" to provider))
        val ruled = lines.any { "3 listed at" in it && "1 it marks unusable" in it }
        assertTrue(ruled, "a row it rules out is said: $lines")
    }

    @Test
    fun `a changed provider roster republishes the catalog even when credentials are unchanged`(@TempDir tmp: Path) =
        runBlocking {
            var models = chat
            val notices = mutableListOf<String>()
            val rosters = rosters(tmp, HeadModelsSource { _, _ -> Discovery.Found(LIST_URL, models) }) {
                notices += it
            }

            rosters.resolve(mapOf("xai" to provider))
            rosters.resolve(mapOf("xai" to provider))
            assertTrue(notices.isEmpty())
            models = chat + DiscoveredModel("m-new")
            rosters.resolve(mapOf("xai" to provider))

            assertEquals(listOf("xai"), notices)
            assertEquals(models, rosters.forHead("xai"))
        }

    // The operator reads this line to learn what joined the picker. It once said "385 discovered" for
    // an OpenRouter head whose filter let 294 join (2026-09-23), so the filter's share is named on it.
    // A model a declared row covers is in the picker whatever the filter says, so it is not counted as
    // kept out; the rows the endpoint itself rules out are counted, or they vanish from the line.
    @Test
    fun `the line counts what the endpoint listed and what stays out of the picker`(@TempDir tmp: Path) =
        runBlocking {
            val rosters = rosters(
                tmp,
                HeadModelsSource { key, _ -> Discovery.Found(LIST_URL, chat, ruledOut = if (key == "cx") 2 else 0) },
            )
            val filtered = provider.copy(discovery = ModelDiscoveryConfig(exclude = listOf("m-2")))
            val declared = filtered.copy(models = listOf(ModelEntry("m-2", contextWindow = 128_000)))
            rosters.resolve(mapOf("xai" to provider, "or" to filtered, "dec" to declared, "cx" to provider))
            assertTrue("[xai] models: 2 listed at $LIST_URL\n" in lines, "$lines")
            assertTrue("[or] models: 2 listed at $LIST_URL, 1 kept out by its discovery filter\n" in lines, "$lines")
            assertTrue("[dec] models: 2 listed at $LIST_URL\n" in lines, "$lines")
            assertTrue("[cx] models: 4 listed at $LIST_URL, 2 it marks unusable for a turn\n" in lines, "$lines")
        }

    @Test
    fun `no answer and nothing kept is the declared rows, said once with where it asked`(@TempDir tmp: Path) =
        runBlocking {
            val refused = Discovery.Unavailable(LIST_URL, "HTTP 401", RosterMiss.CREDENTIAL)
            val rosters = rosters(tmp, HeadModelsSource { _, _ -> refused })
            rosters.resolve(mapOf("xai" to provider))
            assertEquals(emptyList<DiscoveredModel>(), rosters.forHead("xai"))
            val said = "[xai] models: HTTP 401 (asked at $LIST_URL); " +
                "no list was kept, so the picker is splice.toml's rows\n"
            assertEquals(listOf(said), lines.filter { it.startsWith("[xai] models:") })
        }

    // 2026-09-23 (review): a moved endpoint, a corrupt file and an absent one all read "the picker is
    // splice.toml's rows", which left the operator to guess which of three fixes applied.
    @Test
    fun `a kept list from another endpoint is named, not used`(@TempDir tmp: Path) = runBlocking {
        rosters(tmp, HeadModelsSource { _, _ -> Discovery.Found(LIST_URL, chat) }).resolve(mapOf("xai" to provider))
        val moved = provider.copy(modelsUrl = "https://moved.example.test/models")
        val next = rosters(tmp, HeadModelsSource { _, _ -> down.copy(url = null) })
        next.resolve(mapOf("xai" to moved))
        assertEquals(emptyList<DiscoveredModel>(), next.forHead("xai"))
        assertTrue(lines.any { "the list kept was published at $LIST_URL" in it }, "$lines")
    }

    @Test
    fun `an endpoint that never answers costs one deadline, and the other heads are unaffected`(@TempDir tmp: Path) =
        runBlocking {
            val never = CountDownLatch(1)
            val rosters = rosters(
                tmp,
                HeadModelsSource { key, _ ->
                    if (key == "stuck") never.await()
                    Discovery.Found(LIST_URL, chat)
                },
                deadline = 1.seconds,
            )
            rosters.resolve(mapOf("stuck" to provider, "xai" to provider))
            assertEquals(emptyList<DiscoveredModel>(), rosters.forHead("stuck"))
            assertEquals(chat, rosters.forHead("xai"))
            val stuck = lines.single { it.startsWith("[stuck] models:") }
            assertTrue(stuck.startsWith("[stuck] models: no answer within") && "(asked at $LIST_URL)" in stuck, stuck)
        }

    @Test
    fun `an endpoint that did not answer is asked again a beat later, then less often, until it answers`(
        @TempDir tmp: Path,
    ) = runBlocking {
        val answers = ArrayDeque<Discovery>(listOf(down, down, Discovery.Found(LIST_URL, chat)))
        val beat = HeldBeat()
        val rosters = heldRosters(
            tmp,
            beat,
            HeadModelsSource { _, _ ->
                synchronized(answers) { answers.removeFirstOrNull() ?: Discovery.Found(LIST_URL, chat) }
            },
        )
        val heads = mapOf("xai" to provider)
        rosters.resolve(heads)
        val loop = launch { rosters.start(this, heads).join() }
        assertEquals(10_000L, beat.waiting(), "a missed endpoint is asked again one short beat later")
        assertEquals(20_000L, beat.beat(), "missed again, it waits twice as long")
        assertEquals(emptyList<DiscoveredModel>(), rosters.forHead("xai"))
        assertEquals(870_000L, beat.beat(), "once it answers, the next ask is the refresh")
        assertEquals(chat.map { it.id }, rosters.forHead("xai").map { it.id })
        loop.cancel()
    }

    @Test
    fun `an endpoint that stays down is asked a handful of times, then once per refresh`(@TempDir tmp: Path) =
        runBlocking {
            val beat = HeldBeat()
            val rosters = heldRosters(tmp, beat, HeadModelsSource { _, _ -> down })
            val heads = mapOf("xai" to provider)
            rosters.resolve(heads)
            val loop = launch { rosters.start(this, heads).join() }
            val waits = listOf(beat.waiting()) + List(8) { beat.beat() }
            assertEquals(
                listOf(10_000L, 20_000L, 40_000L, 80_000L, 160_000L, 320_000L, 270_000L, 900_000L, 900_000L),
                waits,
                "the retries double until the refresh, which asks every head, takes them over",
            )
            loop.cancel()
        }

    // Asked again a beat later, a signed-out head is refused again, a head with no list to ask for is still not asked,
    // and an endpoint that answers with no list answers the same: none of them is asked before the refresh. A sign-in
    // or a key reaches a signed-out head through the credential recheck, which rereads it every two seconds.
    @Test
    fun `a miss that asking again cannot fix is left to the refresh`(@TempDir tmp: Path) = runBlocking {
        val missed = mapOf(
            "signed-out" to Discovery.Unavailable(LIST_URL, "HTTP 401", RosterMiss.CREDENTIAL),
            "local" to Discovery.Unavailable(null, "a local runtime lists the file it loaded", RosterMiss.NOT_ASKED),
            "renamed" to Discovery.Unavailable(LIST_URL, "HTTP 404 from $LIST_URL", RosterMiss.NOT_A_LIST),
        )
        val beat = HeldBeat()
        val rosters = heldRosters(tmp, beat, HeadModelsSource { key, _ -> missed.getValue(key) })
        val heads = missed.keys.associateWith { provider }
        rosters.resolve(heads)
        val loop = launch { rosters.start(this, heads).join() }
        assertEquals(900_000L, beat.waiting(), "nothing a retry can fix: the timer sleeps to the refresh")
        assertEquals(900_000L, beat.beat(), "the refresh asks them all, and nothing is asked between refreshes")
        loop.cancel()
    }

    // A sign-in's first ask runs on the credential recheck or a turn's wait, not the timer, which may be asleep until
    // the refresh. A miss there ends that sleep, so the endpoint is asked again a beat after the miss, and the time
    // already slept still counts toward the refresh.
    @Test
    fun `an endpoint miss found while the timer sleeps is asked a beat later, and the refresh keeps its time`(
        @TempDir tmp: Path,
    ) = runBlocking {
        val now = AtomicLong(0L)
        val credential = AtomicReference<String?>(null)
        val answer = AtomicReference<Discovery>(Discovery.Found(LIST_URL, chat))
        val beat = HeldBeat()
        val credentialBeat = HeldBeat()
        val rosters = heldRosters(
            tmp,
            beat,
            CredentialSource(credential) { answer.get() },
            credentialBeat,
            ElapsedClock { now.get() },
        )
        val heads = mapOf("xai" to provider)
        rosters.resolve(heads)
        val loop = launch { rosters.start(this, heads).join() }
        try {
            // Bounded: a sleep the miss does not end waits for a beat this test never gives.
            withTimeout(10.seconds) {
                assertEquals(900_000L, beat.waiting(), "nothing live or missing: the timer sleeps to the refresh")
                credentialBeat.waiting()

                now.set(60_000L)
                answer.set(down)
                credential.set("signed-in")
                credentialBeat.beat()
                assertEquals(10_000L, beat.waiting(), "the recheck's miss ends the sleep: asked again a beat later")
                answer.set(Discovery.Found(LIST_URL, chat))
                assertEquals(830_000L, beat.beat(), "it answered, and the refresh still lands 15 minutes on")
                assertEquals(chat.map { it.id }, rosters.forHead("xai").map { it.id })
            }
        } finally {
            loop.cancel()
        }
    }

    // An OAuth head's credential key is a hash of its token, so a turn that waited on every change waited for a list
    // ask and a republish after each token renewal. Only a sign-in, where the head held no credential, is worth it.
    @Test
    fun `a turn waits for a sign-in's list, and leaves any other credential change to the recheck`(
        @TempDir tmp: Path,
    ) = runBlocking {
        val lists = mapOf("account-a" to listOf(DiscoveredModel("m-a")), "account-b" to listOf(DiscoveredModel("m-b")))
        val credential = AtomicReference<String?>(null)
        val rosters = rosters(
            tmp,
            CredentialSource(credential) {
                credential.get()?.let(lists::get)?.let { Discovery.Found(LIST_URL, it) }
                    ?: Discovery.Unavailable(LIST_URL, "HTTP 401", RosterMiss.CREDENTIAL)
            },
        )
        val heads = mapOf("codex" to provider)
        rosters.resolve(heads)
        assertEquals(emptyList<String>(), rosters.forHead("codex").map { it.id })

        credential.set("account-a")
        rosters.awaitCurrent("codex")
        assertEquals(listOf("m-a"), rosters.forHead("codex").map { it.id }, "the turn after a sign-in has its list")

        credential.set("account-b")
        rosters.awaitCurrent("codex")
        assertEquals(listOf("m-a"), rosters.forHead("codex").map { it.id }, "a switch does not hold the turn")
        rosters.recheck(heads)
        assertEquals(listOf("m-b"), rosters.forHead("codex").map { it.id }, "the recheck asks for the switch")
    }

    @Test
    fun `a start deletes the kept list of a request no provider is asked with now, and keeps the rest`(
        @TempDir tmp: Path,
    ) = runBlocking {
        val heads = mapOf("xai" to provider)
        rosters(tmp, KeyedSource("request-replaced-key", chat)).resolve(heads)
        val stopped = Ticker { false }
        val source = KeyedSource("request-current-key", chat)
        val next = ModelRosters(StatePaths(baseOverride = tmp), log, source, 5.seconds, stopped, stopped)
        next.resolve(heads)
        next.start(this, heads).join()

        val kept = Files.list(tmp).use { files ->
            files.map { it.fileName.toString() }.filter { it.endsWith("-models.json") }.toList()
        }
        assertEquals(listOf("request-current-key-models.json"), kept, "$lines")
    }

    /** A source whose every ask is filed under [cacheKey] and answers [models]. */
    private class KeyedSource(private val cacheKey: String, private val models: List<DiscoveredModel>) :
        HeadModelsSource {
        override fun discover(key: String, provider: ProviderConfig): Discovery =
            Discovery.Found(LIST_URL, models, cacheKey = cacheKey)

        override fun cacheKeys(key: String, provider: ProviderConfig): List<String> = listOf(cacheKey)
    }

    /** A source whose credential is [credential], asked for [answer]. */
    private class CredentialSource(
        private val credential: AtomicReference<String?>,
        private val answer: () -> Discovery,
    ) : HeadModelsSource {
        override fun discover(key: String, provider: ProviderConfig): Discovery = answer()

        override fun presenting(key: String, provider: ProviderConfig): String? = credential.get()
    }

    private fun heldRosters(
        tmp: Path,
        beat: HeldBeat,
        source: HeadModelsSource,
        credentialBeat: HeldBeat = HeldBeat(),
        clock: ElapsedClock = ElapsedClock { 0L },
    ) = ModelRosters(
        StatePaths(baseOverride = tmp),
        log,
        source,
        deadline = 5.seconds,
        ticker = beat,
        credentialTicker = credentialBeat,
        clock = clock,
    )

    @Test
    fun `a source that throws is that head's no-answer, never a failed start`(@TempDir tmp: Path) = runBlocking {
        val rosters = rosters(tmp, HeadModelsSource { _, _ -> error("credential file unreadable") })
        rosters.resolve(mapOf("xai" to provider))
        assertEquals(emptyList<DiscoveredModel>(), rosters.forHead("xai"))
        assertTrue(lines.any { it.startsWith("[xai] models: could not ask") }, "$lines")
    }
}
