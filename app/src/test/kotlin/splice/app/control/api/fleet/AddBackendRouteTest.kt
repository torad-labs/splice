// NEW: V4-220 item 3 — `splice add` from the console, over /api/add. Driven end to end: the real control
// server under the bearer, the real candidate/checks/write, the real key store PUT /api/keys writes, a
// local endpoint the checks reach over HTTP, and a head whose gate reports what V4-213's live rows carry,
// so the save's restart can be seen waiting for a compaction exactly as the console's restart button does.
// The config and the key store sit in a temp dir SPLICE_CONFIG names; no operator file is read. Nov 30, 2026 (0.7.0):
// heads are not supported, so a save writes `[providers.<key>]` alone and links no command; the head, wrapper and
// command-conflict assertions were rewritten here.
package splice.app.control.api.fleet

import com.sun.net.httpserver.HttpServer
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.expectSuccess
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.io.TempDir
import splice.accounts.signin.LoginFailure
import splice.accounts.signin.LoginPrompt
import splice.accounts.signin.LoginState
import splice.accounts.signin.LoginStatus
import splice.app.control.ControlAuth
import splice.app.control.ControlRuntime
import splice.app.control.ControlServer
import splice.app.control.HeadSources
import splice.app.control.ManagedHead
import splice.app.control.UsageWarning
import splice.app.control.UsageWarningSource
import splice.app.control.controlServerFor
import splice.app.control.fixture
import splice.core.auth.AuthDescription
import splice.core.auth.AuthProvider
import splice.core.head.GateHealth
import splice.core.head.GatePhase
import splice.core.head.GateSlot
import splice.core.head.Head
import splice.core.head.HeadHealth
import splice.core.terminal.TerminalOutput
import splice.core.testing.TestPorts
import splice.core.topology.ProviderConfig
import splice.core.topology.Topology
import splice.core.util.EnvReader
import splice.diagnostics.logs.HeadLogSource
import splice.head.compact.CompactView
import splice.head.compact.HeadCompactSource
import splice.lifecycle.restart.DaemonSupervised
import splice.onboarding.AddConsole
import splice.onboarding.AddSignIn
import splice.storage.config.ConfigService
import splice.storage.config.KeyStore
import splice.storage.config.KeyStorePath
import splice.storage.config.MgmtKey
import splice.storage.config.StatePaths
import splice.topology.TopologyLoader
import splice.usage.quota.HeadUsageSource
import splice.usage.quota.RateLimitView
import splice.usage.quota.UsageView
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

private const val TIMEOUT_MS = 10_000L
private const val POLL_MS = 25L
private const val SETTLE_MS = 1_500L

// AddRoutes answers an accepted save and only then drains, so a test that saves must see that drain land before it
// ends. One that ends first leaves the drain to arrive after the next test's reset, where it is counted as that test's.
private const val SAVE_DRAINS = "an accepted save drains the daemon once"
private const val HEAD_KEY = "claudex"
private const val TWO_MINUTES_MS = 120_000L

// The console holds this many open adds; one more closes the one nobody has touched for longest.
private const val OPEN_ADDS = 64

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class AddBackendRouteTest {

    private val url: String get() = "http://127.0.0.1:${control.listeningPort}"
    private val client = HttpClient(CIO) { expectSuccess = false }
    private val json = Json { ignoreUnknownKeys = true }
    private val drains = AtomicInteger()
    private val logged = CopyOnWriteArrayList<String>()
    private val signIns = CopyOnWriteArrayList<Triple<String, ProviderConfig, Topology>>()
    private val vars = ConcurrentHashMap<String, String>()
    private lateinit var control: ControlServer
    private lateinit var key: String
    private lateinit var endpoint: HttpServer
    private lateinit var tmp: Path

    /** What the head's gate reports as in flight right now; null is an idle gate. */
    @Volatile private var inFlight: GateSlot? = null

    /** What starting a sign-in waits for, on the daemon's thread. */
    @Volatile private var beforeSignIn: () -> Unit = {}
    private val signInStates = ConcurrentHashMap<String, LoginStatus>()

    private val env = EnvReader { vars[it] }
    private val config: Path get() = Path.of(vars.getValue("SPLICE_CONFIG"))

    @BeforeAll
    fun setUp(@TempDir tempDir: Path) {
        tmp = tempDir
        endpoint = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/v1") { exchange ->
                val body = if (exchange.requestURI.path == "/v1/models") """{"data":[{"id":"m"}]}""" else "{}"
                exchange.sendResponseHeaders(200, body.length.toLong())
                exchange.responseBody.use { it.write(body.toByteArray()) }
            }
            start()
        }
        val paths = StatePaths(baseOverride = tmp.resolve("state"))
        val mgmt = MgmtKey(paths)
        key = mgmt.get()
        control = controlServerFor(
            port = 0,
            heads = mapOf(HEAD_KEY to managedHead()),
            config = ConfigService(paths),
            runtime = ControlRuntime(shutdownDaemon = { drains.incrementAndGet() }),
            auth = ControlAuth(mgmtKey = mgmt, log = { logged += it }),
        )
        control.fixture.add = AddConsole(FakeSignIn(), env, TerminalOutput { })
        runBlocking { control.start() }
    }

    @AfterAll
    fun tearDown() {
        control.stop()
        endpoint.stop(0)
        client.close()
    }

    @BeforeEach
    fun reset(@TempDir tempDir: Path) {
        inFlight = null
        drains.set(0)
        logged.clear()
        signIns.clear()
        signInStates.clear()
        beforeSignIn = {}
        vars.clear()
        vars["SPLICE_CONFIG"] = tempDir.resolve("splice.toml").toString()
        control.fixture.keys = KeyStore(KeyStorePath.defaultPath(env))
        control.fixture.lifecycle.supervised = DaemonSupervised { true }
    }

    private val fw: String
        get() = """{"profile":"api-key","name":"fw","base_url":"http://127.0.0.1:${endpoint.address.port}/v1",""" +
            """"models":[{"id":"m","context_window":1000}]}"""

    @Test
    fun `the profiles are the catalogue, each with what the operator must still supply`() = runBlocking {
        val response = get("/api/add/profiles")
        assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
        val profiles = body(response)["profiles"]!!.jsonArray.map { it.jsonObject }
        val names = profiles.map { it["name"]!!.jsonPrimitive.content }
        assertTrue(names.containsAll(listOf("codex", "grok", "claude", "muse", "api-key")), "$names")
        val generic = profiles.single { it["name"]!!.jsonPrimitive.content == "api-key" }
        assertEquals(listOf("name", "base_url", "models"), generic["asks"]!!.jsonArray.map { it.jsonPrimitive.content })
        assertEquals("true", generic.getValue("requires_key").jsonPrimitive.content)
        val local = profiles.single { it["name"]!!.jsonPrimitive.content == "local" }
        assertEquals("api-key", local.getValue("auth_kind").jsonPrimitive.content)
        assertEquals("false", local.getValue("requires_key").jsonPrimitive.content)
        assertEquals(
            listOf("name", "base_url", "models"),
            local.getValue("asks").jsonArray.map { it.jsonPrimitive.content },
        )
    }

    @Test
    fun `a local model opens verifies and saves without asking for an api key`() = runBlocking {
        val requestJson = """{"profile":"local","name":"boreal",""" +
            """"base_url":"http://127.0.0.1:${endpoint.address.port}/v1",""" +
            """"models":[{"id":"m","context_window":1000}]}"""
        val store = KeyStore(KeyStorePath.defaultPath(env))
        val opened = post("/api/add", requestJson)
        assertEquals(HttpStatusCode.OK, opened.status, opened.bodyAsText())
        val view = body(opened)
        val id = view.getValue("id").jsonPrimitive.content
        assertEquals("none", view.getValue("sign_in_by").jsonPrimitive.content)
        assertEquals(JsonNull, view.getValue("key_env"))
        val login = post("/api/add/$id/login")
        assertEquals(HttpStatusCode.Conflict, login.status)
        assertTrue(error(login).contains("needs no sign-in"), error(login))
        assertNull(store.read("BOREAL_API_KEY"), "opening and verifying never write a key")
        assertEquals(HttpStatusCode.OK, post("/api/add/$id/verify").status)
        assertNull(store.read("BOREAL_API_KEY"))

        val saved = post("/api/add/$id/save")
        assertEquals(HttpStatusCode.OK, saved.status, saved.bodyAsText())
        assertEquals("local-runtime-no-auth", store.read("BOREAL_API_KEY"))
        val written = Files.readString(config)
        assertTrue("[providers.boreal]" in written && "[heads." !in written, written)
        assertEquals(1, drainsAfter(TIMEOUT_MS), SAVE_DRAINS)
    }

    @Test
    fun `an add under a provider already there puts its model on that provider`() = runBlocking {
        val held = """
            [providers.boreal]
            dialect = "openai-chat"
            base_url = "http://127.0.0.1:${endpoint.address.port}/v1"
            auth = { kind = "api-key", env = "BOREAL_API_KEY" }
            [[providers.boreal.models]]
            id = "older"
            context_window = 1000
        """.trimIndent() + "\n"
        Files.writeString(config, held)
        vars["BOREAL_API_KEY"] = "k"
        val request = """{"profile":"local","name":"boreal","models":[{"id":"m","context_window":2000}]}"""
        val opened = post("/api/add", request)
        assertEquals(HttpStatusCode.OK, opened.status, opened.bodyAsText())
        val saved = post("/api/add/${body(opened).getValue("id").jsonPrimitive.content}/save")
        assertEquals(HttpStatusCode.OK, saved.status, saved.bodyAsText())
        val written = Files.readString(config)
        assertTrue(written.startsWith(held), written)
        val models = TopologyLoader.parse(written).providers.getValue("boreal").models
        assertEquals(listOf("older" to 1000L, "m" to 2000L), models.map { it.id to it.contextWindow })
        assertEquals(1, drainsAfter(TIMEOUT_MS), SAVE_DRAINS)

        val again = post("/api/add", request)
        assertEquals(HttpStatusCode.Conflict, again.status)
        assertEquals("'boreal' already has the model 'm'.", error(again))
        assertEquals("models", body(again)["field"]?.jsonPrimitive?.content)
    }

    @Test
    fun `a local plan never replaces an operator-owned key`() = runBlocking {
        val name = "BOREAL_API_KEY"
        assertEquals(HttpStatusCode.OK, put("/api/keys/$name", """{"value":"operator-owned"}""").status)
        val requestJson = """{"profile":"local","name":"boreal",""" +
            """"base_url":"http://127.0.0.1:${endpoint.address.port}/v1",""" +
            """"models":[{"id":"m","context_window":1000}]}"""
        val id = body(post("/api/add", requestJson)).getValue("id").jsonPrimitive.content
        assertEquals(HttpStatusCode.OK, post("/api/add/$id/save").status)
        assertEquals("operator-owned", KeyStore(KeyStorePath.defaultPath(env)).read(name))
        assertEquals(1, drainsAfter(TIMEOUT_MS), SAVE_DRAINS)
    }

    @Test
    fun `a refused local save takes back only its own placeholder`() = runBlocking {
        val requestJson = """{"profile":"local","name":"boreal",""" +
            """"base_url":"http://127.0.0.1:${endpoint.address.port}/v1",""" +
            """"models":[{"id":"m","context_window":1000}]}"""
        val id = body(post("/api/add", requestJson)).getValue("id").jsonPrimitive.content
        Files.writeString(config, Files.readString(config) + "\n# another edit\n")
        val refused = post("/api/add/$id/save")
        assertEquals(HttpStatusCode.Conflict, refused.status, refused.bodyAsText())
        assertNull(KeyStore(KeyStorePath.defaultPath(env)).read("BOREAL_API_KEY"))
    }

    /** RED before V4-220 item 3: POST /api/add answered 404; the console could not add a backend. */
    @Test
    fun `an api-key backend signs in through the key store and saves through the restart's compaction wait`() =
        runBlocking {
            val opened = post("/api/add", fw)
            assertEquals(HttpStatusCode.OK, opened.status, opened.bodyAsText())
            val view = body(opened)
            val id = view["id"]!!.jsonPrimitive.content
            assertEquals("fw", view["key"]!!.jsonPrimitive.content)
            assertEquals("key", view["sign_in_by"]!!.jsonPrimitive.content)
            assertEquals("FW_API_KEY", view["key_env"]!!.jsonPrimitive.content)

            val login = post("/api/add/$id/login")
            assertEquals(HttpStatusCode.Conflict, login.status)
            assertEquals("'fw' reads its key from FW_API_KEY: set it on the Accounts page, then verify.", error(login))

            val unkeyed = post("/api/add/$id/verify")
            assertEquals(HttpStatusCode.Conflict, unkeyed.status, unkeyed.bodyAsText())
            assertEquals("The credential check failed: no credential for 'fw' (api-key).", error(unkeyed))

            assertEquals(HttpStatusCode.OK, put("/api/keys/FW_API_KEY", """{"value":"k"}""").status)
            val verified = post("/api/add/$id/verify")
            assertEquals(HttpStatusCode.OK, verified.status, verified.bodyAsText())
            val rows = body(verified)["checks"]!!.jsonArray.map {
                it.jsonObject["name"]!!.jsonPrimitive.content to it.jsonObject["ok"]!!.jsonPrimitive.content
            }
            assertEquals(
                listOf("credential" to "true", "base url" to "true", "models" to "true", "windows" to "true"),
                rows,
            )

            inFlight = GateSlot("b2e4d8f1 gpt-6-sol", true, GatePhase.STREAMING, TWO_MINUTES_MS, 0)
            val saved = post("/api/add/$id/save")
            assertEquals(HttpStatusCode.OK, saved.status, saved.bodyAsText())
            val result = body(saved)["saved"]!!.jsonObject
            val restart = result["restart"]!!.jsonObject
            assertEquals("waiting", restart["status"]!!.jsonPrimitive.content, saved.bodyAsText())
            val waitedOn = restart["compactions"]!!.jsonArray.single().jsonObject
            assertEquals(HEAD_KEY, waitedOn["head"]!!.jsonPrimitive.content)
            val written = Files.readString(config)
            assertTrue("[providers.fw]" in written && "[heads." !in written, written)

            // The same restart the console's button takes: its status shows the add's wait, and the drain
            // follows the compaction, not the save.
            assertEquals(0, drainsAfter(SETTLE_MS), "the save drained while a compaction was in flight")
            val phase = body(get("/api/daemon/restart"))["status"]!!.jsonPrimitive.content
            assertEquals("waiting", phase, "the save's restart is not the console restart's")
            inFlight = null
            assertEquals(1, drainsAfter(TIMEOUT_MS), "the drain follows the compaction's end")

            val again = post("/api/add/$id/save")
            assertEquals(HttpStatusCode.Conflict, again.status)
            assertEquals("'fw' is already saved.", error(again))
            val line = logged.singleOrNull { it.startsWith("[control] add fw: saved to ") }
            assertTrue(line?.endsWith("; restart waiting\n") == true, "$logged")
        }

    @Test
    fun `a save with nothing to wait for answers, then drains`() = runBlocking {
        vars["FW_API_KEY"] = "k"
        val id = body(post("/api/add", fw))["id"]!!.jsonPrimitive.content
        val saved = post("/api/add/$id/save")
        assertEquals(HttpStatusCode.OK, saved.status, saved.bodyAsText())
        val restart = body(saved)["saved"]!!.jsonObject["restart"]!!.jsonObject
        assertEquals("draining", restart["status"]!!.jsonPrimitive.content)
        assertEquals(1, drainsAfter(TIMEOUT_MS))
    }

    @Test
    fun `a daemon with no successor wired saves the provider and names restart refusal`() = runBlocking {
        vars["FW_API_KEY"] = "k"
        control.fixture.lifecycle.supervised = DaemonSupervised { false }
        val id = body(post("/api/add", fw))["id"]!!.jsonPrimitive.content
        val saved = post("/api/add/$id/save")
        assertEquals(HttpStatusCode.OK, saved.status, saved.bodyAsText())
        val restart = body(saved)["saved"]!!.jsonObject["restart"]!!.jsonObject
        assertEquals("refused", restart["status"]!!.jsonPrimitive.content)
        assertTrue(restart["error"]!!.jsonPrimitive.content.startsWith("nothing will restart this daemon"), "$restart")
        assertEquals(0, drainsAfter(SETTLE_MS))
        assertTrue("[providers.fw]" in Files.readString(config))
    }

    /** Two console forms open on one file: the first save's tables are never renamed over by the second. */
    @Test
    fun `a second form saved after the first refuses instead of dropping the first's provider`() = runBlocking {
        vars["FW_API_KEY"] = "k"
        vars["FX_API_KEY"] = "k"
        val first = body(post("/api/add", fw))["id"]!!.jsonPrimitive.content
        val fx = fw.replace("\"name\":\"fw\"", "\"name\":\"fx\"")
        val second = body(post("/api/add", fx))["id"]!!.jsonPrimitive.content
        assertEquals(HttpStatusCode.OK, post("/api/add/$first/save").status)
        val late = post("/api/add/$second/save")
        assertEquals(HttpStatusCode.Conflict, late.status, late.bodyAsText())
        assertEquals("$config changed while this add was open, so nothing was saved; open the add again.", error(late))
        val written = Files.readString(config)
        assertTrue("[providers.fw]" in written && "[providers.fx]" !in written, written)
        assertEquals(1, drainsAfter(TIMEOUT_MS), SAVE_DRAINS)
    }

    @Test
    fun `an oauth backend signs in with its candidate's own provider and topology`() = runBlocking {
        val id = body(post("/api/add", """{"profile":"codex","name":"cx"}"""))["id"]!!.jsonPrimitive.content
        val first = post("/api/add/$id/login")
        assertEquals(HttpStatusCode.OK, first.status, first.bodyAsText())
        val signIn = body(first)["sign_in"]!!.jsonObject
        assertEquals("waiting", signIn["state"]!!.jsonPrimitive.content)
        val (started, provider, topology) = signIns.single()
        assertEquals("cx", started)
        assertEquals("chatgpt-oauth", provider.auth.kind)
        assertTrue("cx" in topology.providers, "the flow must see the provider the add would write")
        assertEquals(HttpStatusCode.OK, post("/api/add/$id/login").status, "a second click answers the running flow")
        assertEquals(1, signIns.size)
    }

    // Cancel on an add's sign-in (Models page) ends the flow on the daemon and keeps the form.
    @Test
    fun `cancelling an add's sign-in answers the add with that sign-in ended, and the add stays open`() = runBlocking {
        val id = body(post("/api/add", """{"profile":"codex","name":"cx"}"""))["id"]!!.jsonPrimitive.content
        post("/api/add/$id/login")

        val cancelled = delete("/api/add/$id/login")

        assertEquals(HttpStatusCode.OK, cancelled.status, cancelled.bodyAsText())
        val signIn = body(cancelled)["sign_in"]!!.jsonObject
        assertEquals("failed", signIn["state"]!!.jsonPrimitive.content)
        assertEquals("cancelled", signIn["failure_kind"]!!.jsonPrimitive.content)
        assertEquals(HttpStatusCode.OK, get("/api/add/$id").status, "the add is still open")
        val again = body(post("/api/add/$id/login"))["sign_in"]!!.jsonObject
        assertEquals("waiting", again["state"]!!.jsonPrimitive.content, "Sign in after a cancel starts a new flow")
    }

    @Test
    fun `an add closed because too many are open ends its sign-in`() = runBlocking {
        val oldest = body(post("/api/add", """{"profile":"codex","name":"cx"}"""))["id"]!!.jsonPrimitive.content
        assertEquals(HttpStatusCode.OK, post("/api/add/$oldest/login").status)
        assertEquals(LoginState.WAITING, signInStates.values.single().state)

        repeat(OPEN_ADDS) { assertEquals(HttpStatusCode.OK, post("/api/add", fw).status) }

        assertEquals(HttpStatusCode.NotFound, get("/api/add/$oldest").status)
        assertEquals(LoginFailure.CANCELLED, signInStates.values.single().failureKind, "it still holds its port")
    }

    @Test
    fun `an add discarded while its sign-in starts ends that sign-in`() = runBlocking {
        val id = body(post("/api/add", """{"profile":"codex","name":"cx"}"""))["id"]!!.jsonPrimitive.content
        val starting = CountDownLatch(1)
        val release = CountDownLatch(1)
        beforeSignIn = {
            starting.countDown()
            release.await(TIMEOUT_MS, TimeUnit.MILLISECONDS)
        }
        val login = async { post("/api/add/$id/login") }
        while (starting.count > 0) delay(POLL_MS)
        val discard = async { delete("/api/add/$id") }
        withTimeoutOrNull(SETTLE_MS) { discard.join() }
        release.countDown()

        login.await()
        assertEquals(HttpStatusCode.OK, discard.await().status)
        assertEquals(LoginFailure.CANCELLED, signInStates.values.single().failureKind, "nobody can end it any more")
    }

    @Test
    fun `a verify beside a save never changes the model window that save writes`() = runBlocking {
        vars["FW_API_KEY"] = "k"
        val lists = AtomicInteger()
        val checking = CountDownLatch(1)
        val release = CountDownLatch(1)
        // The save asks for the list twice: once for the window to adopt, once to check it. Every later answer is the
        // verify's, with a smaller window.
        val threads = Executors.newCachedThreadPool()
        val served = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            executor = threads
            createContext("/v1") { exchange ->
                val asked = if (exchange.requestURI.path == "/v1/models") lists.incrementAndGet() else 0
                if (asked == 3) {
                    checking.countDown()
                    release.await(TIMEOUT_MS, TimeUnit.MILLISECONDS)
                }
                val window = if (asked <= 3) 100_000 else 32_000
                val body = """{"data":[{"id":"m","context_length":$window}]}"""
                exchange.sendResponseHeaders(200, body.length.toLong())
                exchange.responseBody.use { it.write(body.toByteArray()) }
            }
            start()
        }
        try {
            // Opening asks once.
            val request = """{"profile":"api-key","name":"fw","models":[{"id":"m"}],""" +
                """"base_url":"http://127.0.0.1:${served.address.port}/v1"}"""
            val id = body(post("/api/add", request))["id"]!!.jsonPrimitive.content
            val save = async { post("/api/add/$id/save") }
            while (checking.count > 0) delay(POLL_MS)
            val verify = async { post("/api/add/$id/verify") }
            withTimeoutOrNull(SETTLE_MS) { verify.join() }
            release.countDown()

            val saved = save.await()
            assertEquals(HttpStatusCode.OK, saved.status, saved.bodyAsText())
            val model = TopologyLoader.parse(Files.readString(config)).providers.getValue("fw").models.single()
            assertEquals(100_000L, model.contextWindow, "the save checked 100000 and wrote another window")
            verify.await()
            assertEquals(1, drainsAfter(TIMEOUT_MS), SAVE_DRAINS)
        } finally {
            release.countDown()
            served.stop(0)
            threads.shutdownNow()
        }
    }

    @Test
    fun `refusals carry their own sentence and the status that fits`() = runBlocking {
        assertEquals(HttpStatusCode.NotFound, post("/api/add", """{"profile":"nope"}""").status)
        val bare = post("/api/add", "{}")
        assertEquals(HttpStatusCode.BadRequest, bare.status)
        assertEquals("Name the profile to add.", error(bare))
        // A fresh home has no provider. Reserve this provider key explicitly to test the collision.
        Files.writeString(
            config,
            """
            [providers.openrouter]
            dialect = "openai-chat"
            base_url = "https://example.invalid/v1"
            auth = { kind = "api-key", env = "OPENROUTER_API_KEY" }
            """.trimIndent() + "\n",
        )
        val taken = post("/api/add", """{"profile":"openrouter"}""")
        assertEquals(HttpStatusCode.Conflict, taken.status, taken.bodyAsText())
        assertEquals("'openrouter' is already configured; pick another name.", error(taken))
        assertEquals("name", body(taken)["field"]?.jsonPrimitive?.content)
        val renamed = post("/api/add", """{"profile":"openrouter","name":"openrouter-second"}""")
        assertEquals(HttpStatusCode.OK, renamed.status, renamed.bodyAsText())
        assertEquals("openrouter-second", body(renamed).getValue("key").jsonPrimitive.content)
        val forwarded = post("/api/add", """{"profile":"claude"}""")
        val login = post("/api/add/${body(forwarded)["id"]!!.jsonPrimitive.content}/login")
        assertEquals(HttpStatusCode.Conflict, login.status)
        val forwardedLogin = "'claude' has no sign-in of its own: add a Claude account to it on the Accounts page."
        assertEquals(forwardedLogin, error(login))
        assertEquals(HttpStatusCode.NotFound, get("/api/add/no-such-id").status)
        val stranger = withTimeout(TIMEOUT_MS) { client.post("$url/api/add") { setBody(fw) } }
        assertEquals(HttpStatusCode.Unauthorized, stranger.status)
    }

    @Test
    fun `an older file's head commands no longer stand in the way of an add`() = runBlocking {
        val original = """
            [providers.openrouter]
            dialect = "openai-chat"
            base_url = "https://example.invalid/v1"
            auth = { kind = "api-key", env = "OPENROUTER_API_KEY" }
            [[providers.openrouter.models]]
            id = "m"
            context_window = 1000
            [heads.reserved]
            provider = "openrouter"
            port = 3101
            discovery_prefix = "reserved-"
            pinned_model = "m"
            [heads.reserved.claude]
            command = "claude"
        """.trimIndent() + "\n"
        Files.writeString(config, original)
        val opened = post("/api/add", """{"profile":"claude"}""")
        assertEquals(HttpStatusCode.OK, opened.status, opened.bodyAsText())
        assertEquals("claude", body(opened).getValue("key").jsonPrimitive.content)
        assertEquals(original, Files.readString(config), "opening an add writes nothing")
    }

    /** Records the flow a login would start and announces it waiting, as a browser flow does. */
    private inner class FakeSignIn : AddSignIn {
        override fun start(key: String, provider: ProviderConfig, topology: Topology): LoginStatus {
            beforeSignIn()
            signIns += Triple(key, provider, topology)
            val status = LoginStatus(
                "login-${signIns.size}",
                key,
                LoginState.WAITING,
                prompt = LoginPrompt(browserUrl = "https://auth"),
            )
            signInStates[status.id] = status
            return status
        }

        override fun poll(id: String): LoginStatus? = signInStates[id]

        override suspend fun cancel(id: String): LoginStatus? =
            signInStates[id]?.closed(LoginFailure.CANCELLED, "the sign-in was cancelled")
                ?.also { signInStates[id] = it }
    }

    private fun body(response: HttpResponse): JsonObject =
        runBlocking { json.parseToJsonElement(response.bodyAsText()).jsonObject }

    private fun error(response: HttpResponse): String = body(response)["error"]!!.jsonPrimitive.content

    private suspend fun drainsAfter(ms: Long): Int {
        val deadline = System.nanoTime() + ms * 1_000_000
        while (System.nanoTime() < deadline && drains.get() == 0) delay(POLL_MS)
        return drains.get()
    }

    private suspend fun post(path: String, body: String? = null): HttpResponse = withTimeout(TIMEOUT_MS) {
        awaitPort()
        client.post("$url$path") {
            header("Authorization", "Bearer $key")
            body?.let { setBody(it) }
        }
    }

    private suspend fun put(path: String, body: String): HttpResponse = withTimeout(TIMEOUT_MS) {
        client.put("$url$path") {
            header("Authorization", "Bearer $key")
            setBody(body)
        }
    }

    private suspend fun get(path: String): HttpResponse = withTimeout(TIMEOUT_MS) {
        awaitPort()
        client.get("$url$path") { header("Authorization", "Bearer $key") }
    }

    private suspend fun delete(path: String): HttpResponse = withTimeout(TIMEOUT_MS) {
        awaitPort()
        client.delete("$url$path") { header("Authorization", "Bearer $key") }
    }

    private fun managedHead(): ManagedHead = ManagedHead(
        head = object : Head {
            override val key: String = HEAD_KEY
            override val label: String = key
            override val port: Int = 0
            override suspend fun start() = Unit
            override suspend fun stop() = Unit
            override fun healthSnapshot(): HeadHealth {
                val live = listOfNotNull(inFlight)
                return HeadHealth(true, true, port, "test", gate = GateHealth(inflight = live.size, live = live))
            }
        },
        auth = object : AuthProvider {
            override suspend fun credentials() = null
            override suspend fun describe() = AuthDescription(false, "test", emptyMap())
        },
        sources = HeadSources(
            usage = HeadUsageSource { UsageView(0, 0, RateLimitView(null, null, null)) },
            compact = object : HeadCompactSource {
                override fun summary(tailN: Int): CompactView = CompactView(0, emptyMap(), emptyList())
            },
            logs = object : HeadLogSource {
                override fun tail(lines: Int): String = ""
                override fun path(): String = ""
            },
        ),
        usageWarning = UsageWarningSource { UsageWarning(warnPct = 80, warnTokens5h = 0) },
    )

    private suspend fun awaitPort() {
        val deadline = System.nanoTime() + TIMEOUT_MS * 1_000_000
        while (System.nanoTime() < deadline) {
            if (TestPorts.listening(control.listeningPort)) return
            delay(POLL_MS)
        }
        error("the control server never bound :${control.listeningPort}")
    }
}
