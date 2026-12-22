// The door's model catalog and Claude Desktop's model list kept in step with the logins the door serves, on fixture
// providers whose login and catalog build the test turns: a login that drifts with no credential change is published
// at the next credential beat on a door nothing reads, `/api/models` reads through the same check as the door's own
// lists, a catalog that cannot be built is said once and leaves the door on the catalog before until a provider
// signs in or out, and a publication whose caller hangs up midway still runs to its end.
package splice.app.desktop

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsText
import io.ktor.server.application.ApplicationCall
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import io.ktor.server.routing.routing
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assertions.fail
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.app.control.ClaudeLink
import splice.app.control.ControlAuth
import splice.app.control.DaemonWrap
import splice.app.control.DesktopRoutes
import splice.app.control.FixturePorts
import splice.app.control.mount.ModelsMount
import splice.app.models.PoolCatalogRosters
import splice.app.provider.ModelRosters
import splice.app.provider.ServedProvider
import splice.app.provider.ServingProviders
import splice.app.roster.HeldBeat
import splice.auth.EndpointModels
import splice.client.desktop.DesktopAppConfig
import splice.core.model.ModelCatalog
import splice.core.model.ModelEntry
import splice.core.topology.Topology
import splice.core.usage.QuotaFull
import splice.core.util.EnvReader
import splice.core.util.LogSink
import splice.desktop.ProviderLogin
import splice.desktop.setup.DesktopAppLibrary
import splice.head.GatewayTurn
import splice.models.roster.DeclaredHeads
import splice.storage.config.MgmtKey
import splice.storage.config.StatePaths
import splice.upstream.LifecycleScope
import splice.usage.quota.HeadUsageSource
import splice.usage.quota.UsageView
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

internal class DoorCatalogDriftTest {
    @TempDir
    lateinit var tmp: Path

    @Test
    fun `a login that drifts on a door nothing reads leaves Desktop's list at the next credential beat`() = door {
        assertEquals(setOf(XAI, ALT), desktopModels())
        alt.signedIn = false
        credentialBeat.beat()
        awaitUntil("Desktop's list leaves the provider signed out") { desktopModels() == setOf(XAI) }
        assertEquals(setOf("xai"), catalogProviders())
        assertEquals(listOf(XAI), doorModels())
    }

    @Test
    fun `a login that comes back on a door nothing reads joins Desktop's list at the next credential beat`() = door {
        alt.signedIn = false
        credentialBeat.beat()
        awaitUntil("Desktop's list leaves the provider signed out") { desktopModels() == setOf(XAI) }
        alt.signedIn = true
        // Beat on while waiting, as the daemon's beat does: one that lands while the last republish finishes asks
        // for none, and the next one asks.
        awaitUntil("Desktop's list takes the provider back") {
            credentialBeat.beat()
            desktopModels() == setOf(XAI, ALT)
        }
        assertEquals(setOf("xai", "xai-alt"), catalogProviders())
    }

    @Test
    fun `api models serves the catalog of the providers signed in now, as the door's lists do`() = door {
        assertEquals(setOf("xai", "xai-alt"), catalogProviders())
        alt.signedIn = false
        // No beat and no read of the door's lists: /api/models alone notices.
        awaitUntil("/api/models leaves the provider signed out") { catalogProviders() == setOf("xai") }
        awaitUntil("Desktop's list leaves it too") { desktopModels() == setOf(XAI) }
    }

    @Test
    fun `a catalog that cannot be built is said once and asks for no other until a provider signs in or out`() = door {
        alt.faulty = true
        xai.signedIn = false
        // Twice, as two credential changes would ask: the same failure is one line.
        daemon.republish()
        daemon.republish()
        repeat(READS) {
            doorModels()
            catalogProviders()
            credentialBeat.beat()
        }
        assertEquals(1, logged.count { CATALOG_FAILURE in it }, logged.toString())
        assertEquals(0, logged.count { DRIFT in it }, logged.toString())
        // The door and Desktop's list go on with the catalog before, holding only the provider signed in.
        assertEquals(listOf(ALT), doorModels())
        assertEquals(setOf(ALT), desktopModels())
        assertEquals(setOf("xai", "xai-alt"), catalogProviders())

        alt.faulty = false
        xai.signedIn = true
        awaitUntil("a provider signing in publishes again") {
            credentialBeat.beat()
            desktopModels() == setOf(XAI, ALT)
        }
        assertEquals(setOf("xai", "xai-alt"), catalogProviders())
        assertEquals(1, logged.count { CATALOG_FAILURE in it }, logged.toString())
    }

    @Test
    fun `a publication whose caller hangs up midway still reaches the catalog and Desktop's list`() = door {
        alt.signedIn = false
        val build = xai.holdNextBuild()
        // Asked as a turn waiting on a new credential's list asks, and that turn's client hangs up while the catalog
        // is being built.
        val caller = republishFromCall()
        assertTrue(withContext(Dispatchers.IO) { build.entered.await(WAIT_MS, TimeUnit.MILLISECONDS) })
        caller.cancel()
        build.released.countDown()
        awaitUntil("the catalog and Desktop's list leave the provider signed out") {
            credentialBeat.beat()
            catalogProviders() == setOf("xai") && desktopModels() == setOf(XAI)
        }
        assertEquals(listOf(XAI), doorModels())
    }

    @Test
    fun `a catalog read that started before a publication finished does not trigger an extra republish`() = door {
        val staleRead = alt.holdNextLogin()
        val reading = scope.launch { doorModels() }
        assertTrue(withContext(Dispatchers.IO) { staleRead.entered.await(WAIT_MS, TimeUnit.MILLISECONDS) })

        // While the reader holds the pre-change state, alt signs out and a publication runs to completion.
        alt.signedIn = false
        val buildsBefore = xai.builds.get()
        daemon.republish()
        assertEquals(buildsBefore + 1, xai.builds.get(), "one publication for the sign-out")

        // Release the stale reader: its pre-publication snapshot must not schedule an extra identical republish.
        staleRead.released.countDown()
        reading.join()
        assertEquals(0, logged.count { DRIFT in it }, logged.toString())
        assertEquals(buildsBefore + 1, xai.builds.get(), "no extra identical republish from the stale read")
        assertEquals(setOf("xai"), catalogProviders())
    }

    @Test
    fun `a catalog read overlapping an in-flight publication does not trigger an extra identical republish`() = door {
        alt.signedIn = false
        val inFlight = alt.holdNextLogin()
        val buildsBefore = xai.builds.get()
        val publishing = republishFromCall()
        assertTrue(withContext(Dispatchers.IO) { inFlight.entered.await(WAIT_MS, TimeUnit.MILLISECONDS) })

        // Before the in-flight publication updates builtFrom, a read sees alt signed out vs the old baseline.
        doorModels()
        inFlight.released.countDown()
        publishing.join()
        assertEquals(setOf(XAI), desktopModels())
        assertEquals(setOf("xai"), catalogProviders())

        // A later real sign-in only runs once any drift check from the overlapping read has settled and cleared
        // drifting: total builds must be 2 (the sign-out publication + the sign-in drift), never 3.
        alt.signedIn = true
        awaitUntil("a later sign-in publishes once the overlapping check has settled") {
            credentialBeat.beat()
            desktopModels() == setOf(XAI, ALT) && catalogProviders() == setOf("xai", "xai-alt")
        }
        assertEquals(1, logged.count { DRIFT in it }, logged.toString())
        assertEquals(buildsBefore + 2, xai.builds.get(), "no extra identical republish from the overlapping read")
    }

    private fun door(block: suspend DriftDoor.() -> Unit) = runBlocking {
        val door = DriftDoor(tmp)
        try {
            door.open()
            door.block()
        } finally {
            door.close()
        }
    }
}

/** A daemon's Desktop part on two providers, with Claude Desktop's configuration applied on the door, the credential
 *  beat held by the test, and the door's routes and `/api/models` served over HTTP. */
private class DriftDoor(tmp: Path) {
    private val home = Files.createDirectories(tmp.resolve("home"))
    private val vars = mapOf("HOME" to home.toString(), "XDG_CONFIG_HOME" to tmp.resolve("config").toString())
    private val env = EnvReader { vars[it] }
    private val paths = StatePaths(baseOverride = tmp.resolve("state"), envReader = env, homeDir = home)
    private val keys = MgmtKey(paths)
    private val app = DesktopAppConfig(env, osName = "Linux")
    private val configFile = app.file(CONFIG_ID)
    private val json = Json { ignoreUnknownKeys = true }
    private val client = HttpClient(CIO) { expectSuccess = false }
    val scope = LifecycleScope(Dispatchers.Default)
    private val hourly = HeldBeat()
    val credentialBeat = HeldBeat()

    /** Every line the daemon would write to its log. */
    val logged = CopyOnWriteArrayList<String>()

    val daemon = DaemonDesktop(
        Topology(),
        paths,
        log = LogSink { logged += it },
        library = DesktopAppLibrary(app, managedPaths = emptyList()),
        background = scope,
    )
    val xai = TurnedProvider("xai", ModelEntry("grok-4.7", contextWindow = 128_000, discovered = true))
    val alt = TurnedProvider("xai-alt", ModelEntry("grok-4.7", contextWindow = 96_000, discovered = true))
    private val server = embeddedServer(Netty, host = "127.0.0.1", port = 0) {
        val ports = FixturePorts().also {
            it.desktop = daemon
            it.declaredHeads = DeclaredHeads { emptyMap() }
        }
        val guard = ControlAuth(keys, log = {}).guard()
        routing {
            DesktopRoutes(ports, guard, ClaudeLink(DaemonWrap { null })).register(this)
            ModelsMount(emptyMap(), ports, guard).register(this)
        }
    }
    private var baseUrl = ""
    private var terminalKey = ""

    suspend fun open() {
        // Claude Desktop's own configuration, applied, on the door: where the daemon writes its model list.
        Files.createDirectories(app.library)
        Files.writeString(app.meta, """{"appliedId":"$CONFIG_ID","entries":[{"id":"$CONFIG_ID","name":"splice"}]}""")
        Files.writeString(configFile, """{"inferenceProvider":"gateway","inferenceGatewayBaseUrl":"$DOOR"}""")
        val rosters = ModelRosters(
            paths,
            LogSink {},
            EndpointModels(env),
            ticker = hourly,
            credentialTicker = credentialBeat,
            credentialChanged = { daemon.republish() },
        )
        daemon.open(
            providers = ServingProviders { listOf(xai, alt) },
            desktopOnly = ServingProviders { emptyList() },
            controlPort = CONTROL_PORT,
            rosters = rosters,
            poolRosters = PoolCatalogRosters(emptyMap()) { null },
        )
        daemon.opened?.claude?.toDoor(null)
        terminalKey = daemon.opened?.claude?.key?.get().orEmpty()
        rosters.start(scope, emptyMap(), credentialBeat = daemon::checkLogins)
        hourly.waiting()
        credentialBeat.waiting()
        server.start(wait = false)
        baseUrl = "http://127.0.0.1:${server.engine.resolvedConnectors().first().port}"
    }

    /** A republish asked from a call its caller can hang up on (a turn waiting on a new credential's list, a console
     *  refresh), as that call's own job. */
    fun republishFromCall(): Job = scope.launch { daemon.republish() }

    /** The model names Claude Desktop's applied configuration lists (`inferenceModels`), read at its launch. */
    fun desktopModels(): Set<String> {
        val config = json.parseToJsonElement(Files.readString(configFile)).jsonObject
        val models = config["inferenceModels"]?.jsonArray.orEmpty()
        return models.mapTo(LinkedHashSet()) { it.jsonObject.getValue("name").jsonPrimitive.content }
    }

    /** The ids the terminal's `GET /door/v1/models` lists. */
    suspend fun doorModels(): List<String> {
        val answer = client.get("$baseUrl/door/v1/models") { header("Authorization", "Bearer $terminalKey") }
        assertEquals(200, answer.status.value, answer.bodyAsText())
        return parsed(answer.bodyAsText()).getValue("data").jsonArray.map { it.jsonObject.str("id") }
    }

    /** The providers whose models `GET /api/models` serves as the published catalog. */
    suspend fun catalogProviders(): Set<String> {
        val answer = client.get("$baseUrl/api/models") { header("Authorization", "Bearer ${keys.get()}") }
        assertEquals(200, answer.status.value, answer.bodyAsText())
        return parsed(answer.bodyAsText()).getValue("models").jsonArray.mapTo(sortedSetOf()) {
            it.jsonObject.str("provider")
        }
    }

    /** Polls [done] with a deadline, never a sleep for a duration (kt-tests-no-wall-clock). */
    suspend fun awaitUntil(what: String, done: suspend () -> Boolean) {
        withTimeoutOrNull(WAIT_MS) { while (!done()) delay(POLL_MS) } ?: fail<Unit>("never within ${WAIT_MS}ms: $what")
    }

    suspend fun close() {
        scope.coroutineContext.job.cancelAndJoin()
        server.stop(100, 500)
        client.close()
    }

    private fun parsed(body: String): JsonObject = json.parseToJsonElement(body).jsonObject

    private fun JsonObject.str(key: String): String = getValue(key).jsonPrimitive.content
}

/** A provider the door serves, whose login and whose catalog build the test turns. */
private class TurnedProvider(override val key: String, model: ModelEntry) : ServedProvider {
    override val catalog = ModelCatalog("claude-$key--", listOf(model), defaultContextWindow = 32_000)
    override val usesLogin = true
    override val tiers: Map<String, String> = emptyMap()
    override val pinnedModel: String? = null
    override val dialect: String? = null
    override val usage = HeadUsageSource { UsageView(0, 0, null) }
    override val forwardsClientAuth = false
    override val maxRequestBytes = 0
    override val requestReadTimeoutMs = 0L

    @Volatile
    var signedIn = true

    /** A fault in the catalog's build: only a publication reads this provider's reasoning setting. */
    @Volatile
    var faulty = false

    /** How many times a catalog publication has built this provider's entry. */
    val builds = AtomicInteger()

    /** Set, the next build of the catalog waits here once it has begun, until the test lets it go. */
    @Volatile
    private var held: BuildGate? = null

    /** Set, the next [login] call waits here before returning, once, until the test lets it go. */
    @Volatile
    private var heldLogin: BuildGate? = null

    /** The next build of the catalog, held inside once it has begun until [BuildGate.released] counts down. */
    fun holdNextBuild(): BuildGate = BuildGate().also { held = it }

    /** The next [login] call, held before returning until [BuildGate.released] counts down (cleared after one hold). */
    fun holdNextLogin(): BuildGate = BuildGate().also { heldLogin = it }

    override val reasoningEffort: Boolean?
        get() {
            builds.incrementAndGet()
            held?.let { build ->
                held = null
                build.entered.countDown()
                check(build.released.await(WAIT_MS, TimeUnit.MILLISECONDS)) { "the held build was never let go" }
            }
            return if (faulty) error("a fault in the catalog build") else null
        }

    override fun quotaFull(): QuotaFull? = null

    override suspend fun login(): ProviderLogin {
        val ready = signedIn
        val gate = heldLogin
        if (gate != null) {
            heldLogin = null
            gate.entered.countDown()
            withContext(Dispatchers.IO) {
                check(gate.released.await(WAIT_MS, TimeUnit.MILLISECONDS)) { "the held login was never let go" }
            }
        }
        return if (ready) ProviderLogin.Ready else ProviderLogin.Missing("signed out")
    }

    override suspend fun serve(call: ApplicationCall, turn: GatewayTurn) = error("the drift test serves no turn")

    override suspend fun countTokens(call: ApplicationCall, turn: GatewayTurn) = error("the drift test counts no turn")
}

/** Where a held catalog build stands: [entered] once it has begun, and it goes on once [released] counts down. */
private class BuildGate {
    val entered = CountDownLatch(1)
    val released = CountDownLatch(1)
}

private const val CONFIG_ID = "5d1c2b3a-4e5f-4a6b-8c7d-0e1f2a3b4c5d"
private const val CONTROL_PORT = 3096
private const val DOOR = "http://127.0.0.1:$CONTROL_PORT/door"
private const val XAI = "claude-xai--4.7"
private const val ALT = "claude-xai-alt--4.7"

// The two lines the daemon's log says: a catalog that could not be built, and a door read off its catalog.
private const val CATALOG_FAILURE = "the model catalog was not published again"
private const val DRIFT = "signed in now differs from the published catalog"

// Reads and beats after a failed build: each asked for another publication while the build kept the old providers.
private const val READS = 3

// How long a test waits for what a republish writes, and how often it looks.
private const val WAIT_MS = 10_000L
private const val POLL_MS = 20L
