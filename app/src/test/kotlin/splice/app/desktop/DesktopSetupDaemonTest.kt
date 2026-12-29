// `splice desktop on` sets Claude Desktop up itself, end to end on a daemon over a fixture home: splice's configuration
// in Desktop's 3P library, applied, naming a credential helper that prints the desktop key, with no key in the library
// and nothing changed in the terminal's settings; Desktop's requests (the key as x-api-key, the root probe, discovery)
// answered; and `off` putting the library back as it was, the configuration the person had applied included.
package splice.app.desktop

import com.sun.net.httpserver.HttpServer
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.patch
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.app.Daemon
import splice.client.desktop.DesktopAppConfig
import splice.core.auth.RefreshAttempt
import splice.core.config.UserHome
import splice.core.testing.TestPorts
import splice.core.util.EnvReader
import splice.desktop.record.DesktopKey
import splice.desktop.setup.SIDE_BY_SIDE_CONFIG_ID
import splice.desktop.testing.DesktopFixtures
import splice.head.awaitListening
import splice.setup.testing.BesideDesktop
import splice.storage.config.MgmtKey
import splice.storage.config.StatePaths
import splice.topology.TopologyLoader
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** An Anthropic Messages provider that lists one model. */
private class OneModelProvider {
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    private val pool = Executors.newCachedThreadPool()
    val baseUrl get() = "http://127.0.0.1:${server.address.port}"

    init {
        server.executor = pool
        server.createContext("/") { ex ->
            val _ = ex.requestBody.readBytes()
            val body = """{"data":[{"id":"claude-opus-5-5","display_name":"Claude Opus 5.5"}]}""".toByteArray()
            ex.responseHeaders.add("Content-Type", "application/json")
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }
        server.start()
    }

    fun stop() {
        server.stop(0)
        pool.shutdownNow()
    }
}

class DesktopSetupDaemonTest {
    private val client = HttpClient(CIO) {
        followRedirects = false
        install(HttpTimeout) { requestTimeoutMillis = 30_000 }
    }
    private val json = Json { ignoreUnknownKeys = true }
    private val controlPort = TestPorts.reserve()
    private val headPort = TestPorts.reserve()

    @Test
    fun `on sets Desktop up with nothing to paste, and off puts back exactly what was there`(@TempDir tmp: Path) {
        val home = Files.createDirectories(tmp.resolve("home"))
        val settings = Files.createDirectories(home.resolve(".claude")).resolve("settings.json")
        Files.writeString(settings, """{"model":"claude-opus-5-5","env":{"FOO":"1"}}""")
        val xdg = tmp.resolve("config").toString()
        // The daemon's environment: Desktop's configuration under the fixture home, never the person's.
        val fixture = mapOf(
            "HOME" to home.toString(),
            "XDG_CONFIG_HOME" to xdg,
        )
        val fixtureEnv = EnvReader { fixture[it] }
        val library = Files.createDirectories(DesktopAppConfig(fixtureEnv).library)
        // The person's own configuration, applied, which `on` stands in for and `off` puts back.
        val theirs = "0b7e3c1a-1111-4c2d-9e8f-123456789abc"
        val meta = """{"appliedId":"$theirs","entries":[{"id":"$theirs","name":"Work Bedrock"}]}"""
        Files.writeString(library.resolve("_meta.json"), meta)
        Files.writeString(library.resolve("$theirs.json"), """{"inferenceProvider":"bedrock"}""")
        withDaemon(tmp, home, fixtureEnv) { statePaths, mgmt ->
            on(mgmt, library, theirs, statePaths)
            desktopAsks(statePaths, mgmt, library)
            off(mgmt, library, meta, theirs, statePaths)
        }
        assertEquals("""{"model":"claude-opus-5-5","env":{"FOO":"1"}}""", Files.readString(settings))
    }

    @Test
    fun `default POST api desktop on sets up isolated claude-splice gateway without touching primary Claude-3p`(
        @TempDir tmp: Path,
    ) {
        val home = Files.createDirectories(tmp.resolve("home"))
        val xdg = Files.createDirectories(tmp.resolve("config"))
        val fixture = mapOf(
            "HOME" to home.toString(),
            "XDG_CONFIG_HOME" to xdg.toString(),
            "SPLICE_STATE_DIR" to tmp.resolve("state").toString(),
        )
        val fixtureEnv = EnvReader { fixture[it] }
        withDaemon(tmp, home, fixtureEnv) { statePaths, mgmt ->
            val answer = post(mgmt, "/api/desktop/on", """{}""")
            assertTrue(answer.str("said").contains("Claude (Splice) gateway mode is on"), answer.toString())
            assertFalse(Files.exists(DesktopAppConfig(fixtureEnv).library), "primary Claude-3p must stay untouched")
            val desktopHome = DesktopAppConfig(fixtureEnv).library.parent.parent
            assertIsolatedGatewayConfig(desktopHome, statePaths)
            assertIsolatedRelaunchAndOff(mgmt, desktopHome, statePaths)
        }
    }

    @Test
    fun `native gateway starts without seatd and keeps the user's bypass mode and hooks`(@TempDir tmp: Path) {
        val fixture = NativeGatewayHome(tmp)
        fixture.withManagedFolder {
            withDaemon(tmp, fixture.home, fixture.env) { paths, mgmt ->
                post(mgmt, "/api/desktop/on", "{}")
                assertIsolatedGatewayConfig(fixture.desktopHome, paths)
                fixture.assertProfile(wrapped = false)
                assertIsolatedRelaunchAndOff(mgmt, fixture.desktopHome, paths)
                fixture.select("managed")
                post(mgmt, "/api/desktop/on", "{}")
                fixture.assertProfile(wrapped = true)
                post(mgmt, "/api/desktop/off")
                fixture.select("native")
                fixture.adminWrapper()
                post(mgmt, "/api/desktop/on", "{}")
                fixture.assertProfile(wrapped = true)
            }
        }
    }

    @Test
    fun `a sibling Desktop on a configuration of its own is not Claude (Splice)`(@TempDir tmp: Path) {
        val home = Files.createDirectories(tmp.resolve("home"))
        val xdg = Files.createDirectories(tmp.resolve("config"))
        val fixture = mapOf(
            "HOME" to home.toString(),
            "XDG_CONFIG_HOME" to xdg.toString(),
            "SPLICE_STATE_DIR" to tmp.resolve("state").toString(),
        )
        val theirs = "0b7e3c1a-1111-4c2d-9e8f-123456789abc"
        val sibling = Files.createDirectories(xdg.resolve("work/Claude-3p/configLibrary"))
        Files.writeString(
            sibling.resolve("_meta.json"),
            """{"appliedId":"$theirs","entries":[{"id":"$theirs","name":"Work Bedrock"}]}""",
        )
        Files.writeString(sibling.resolve("$theirs.json"), """{"inferenceProvider":"bedrock"}""")
        withDaemon(tmp, home, EnvReader { fixture[it] }) { _, mgmt ->
            post(mgmt, "/api/desktop/on")
            assertEquals("side_by_side", get(mgmt, "/api/desktop").str("mode"))
            assertTrue(xdg.resolve("claude-splice").toFile().deleteRecursively())
            assertNotEquals("side_by_side", get(mgmt, "/api/desktop").str("mode"))
        }
    }

    @Test
    fun `on is refused, saying why, when a file stands where Desktop's folder goes`(@TempDir tmp: Path) {
        val home = Files.createDirectories(tmp.resolve("home"))
        val xdg = Files.createDirectories(tmp.resolve("config"))
        val fixture = mapOf(
            "HOME" to home.toString(),
            "XDG_CONFIG_HOME" to xdg.toString(),
            "SPLICE_STATE_DIR" to tmp.resolve("state").toString(),
        )
        val inTheWay = Files.writeString(xdg.resolve("Claude-3p"), "theirs")
        withDaemon(tmp, home, EnvReader { fixture[it] }) { _, mgmt ->
            val answer = client.post("http://127.0.0.1:$controlPort/api/desktop/on") {
                header("Authorization", "Bearer $mgmt")
                setBody("""{"replace_default":true}""")
            }
            assertEquals(409, answer.status.value, answer.bodyAsText())
            assertTrue("$inTheWay is not a folder" in answer.bodyAsText(), answer.bodyAsText())
            assertEquals("theirs", Files.readString(inTheWay))
            assertEquals("off", get(mgmt, "/api/desktop").str("mode"))
        }
    }

    // Dec 9, 2026, on the published 0.7.1: with a gateway configuration of the person's own applied in the regular
    // app, a default `on` set Claude (Splice) up and `GET /api/desktop` went on answering mode "other", "so it does not
    // use splice". Mutant: ask the regular app's library before the profile beside it.
    @Test
    fun `Claude (Splice) is on beside a regular app that applies the person's own configuration, left as it was`(
        @TempDir tmp: Path,
    ) {
        val home = Files.createDirectories(tmp.resolve("home"))
        val xdg = Files.createDirectories(tmp.resolve("config"))
        val fixture = mapOf(
            "HOME" to home.toString(),
            "XDG_CONFIG_HOME" to xdg.toString(),
            "SPLICE_STATE_DIR" to tmp.resolve("state").toString(),
        )
        val fixtureEnv = EnvReader { fixture[it] }
        val library = Files.createDirectories(DesktopAppConfig(fixtureEnv).library)
        val theirs = "0b7e3c1a-1111-4c2d-9e8f-123456789abc"
        val meta = """{"appliedId":"$theirs","entries":[{"id":"$theirs","name":"Work Bedrock"}]}"""
        Files.writeString(library.resolve("_meta.json"), meta)
        Files.writeString(library.resolve("$theirs.json"), """{"inferenceProvider":"bedrock"}""")
        withDaemon(tmp, home, fixtureEnv) { _, mgmt ->
            assertEquals("other", get(mgmt, "/api/desktop").str("mode"))
            val answer = post(mgmt, "/api/desktop/on", """{}""")
            assertTrue(answer.str("said").contains("Claude (Splice) gateway mode is on"), answer.toString())
            val on = get(mgmt, "/api/desktop")
            assertEquals("side_by_side", on.str("mode"))
            assertTrue(on.str("mode_said").contains("your regular Claude Desktop stays untouched"), on.toString())
            assertEquals(meta, Files.readString(library.resolve("_meta.json")))
            assertEquals("""{"inferenceProvider":"bedrock"}""", Files.readString(library.resolve("$theirs.json")))
            post(mgmt, "/api/desktop/off")
            // Off again, the regular app's own configuration is what there is to say of Desktop.
            val off = get(mgmt, "/api/desktop")
            assertEquals("other", off.str("mode"))
            assertEquals("Work Bedrock", off.str("other"))
            assertEquals(meta, Files.readString(library.resolve("_meta.json")))
        }
    }

    @Test
    fun `a Desktop policy change reaches a side-by-side Desktop and asks for a reopen until it asks the door`(
        @TempDir tmp: Path,
    ) {
        val home = Files.createDirectories(tmp.resolve("home"))
        val fixture = mapOf(
            "HOME" to home.toString(),
            "XDG_CONFIG_HOME" to Files.createDirectories(tmp.resolve("config")).toString(),
            "SPLICE_STATE_DIR" to tmp.resolve("state").toString(),
        )
        val fixtureEnv = EnvReader { fixture[it] }
        // Claude (Splice) set up on the door before the daemon starts, as `splice launch claude-desktop` leaves it.
        val profile = BesideDesktop(fixtureEnv).prepareProfile("http://127.0.0.1:$controlPort/door")
        val configFile = profile.resolve("Claude-3p/configLibrary/$SIDE_BY_SIDE_CONFIG_ID.json")
        withDaemon(tmp, home, fixtureEnv) { statePaths, mgmt ->
            // What the Desktop that is open now loaded at its launch, and goes on sending until it is reopened.
            val open = requestHeaders(configFile)
            val answer = patch(
                mgmt,
                "/api/desktop/policy",
                """{"desktopHome":"simple","codeDefaultPermissionMode":"default",""" +
                    """"mcpPersistentAlwaysAllowEnabled":true,"autoModeClassifierModel":"claude-opus-5-5"}""",
            )
            assertEquals("true", answer.str("restart_required"), answer.toString())
            val applied = json.parseToJsonElement(Files.readString(configFile)).jsonObject
            assertEquals("simple", applied.str("desktopHome"))
            assertEquals("manual", applied.str("codeDefaultPermissionMode"))
            assertEquals("true", applied.str("mcpPersistentAlwaysAllowEnabled"))
            assertEquals("claude-opus-5-5", applied.str("autoModeClassifierModel"))
            assertEquals("true", get(mgmt, "/api/desktop/policy").str("restart_required"), "it stays until a reopen")

            discovered(statePaths, open)
            assertEquals("true", get(mgmt, "/api/desktop/policy").str("restart_required"), "still the one before")
            assertEquals("false", get(mgmt, "/api/desktop").str("relaunched"))
            discovered(statePaths, requestHeaders(configFile))
            assertEquals("false", get(mgmt, "/api/desktop/policy").str("restart_required"), "reopened, it asked")
            // The next change is a revision of its own, which the Desktop reopened for this one has not loaded.
            val reopened = requestHeaders(configFile)
            patch(mgmt, "/api/desktop/policy", """{"desktopHome":"standard"}""")
            discovered(statePaths, reopened)
            assertEquals("true", get(mgmt, "/api/desktop/policy").str("restart_required"))
            discovered(statePaths, requestHeaders(configFile))
            assertMalformedPolicyUnchanged(mgmt, statePaths.desktopPolicyOverridesFile, configFile)
        }
    }

    @Test
    fun `side-by-side launch populates inferenceModels via daemon publish`(@TempDir tmp: Path) {
        val home = Files.createDirectories(tmp.resolve("home"))
        val xdg = Files.createDirectories(tmp.resolve("config"))
        val binDir = Files.createDirectories(tmp.resolve("bin"))
        val claudeBin = binDir.resolve("claude-desktop").also { Files.writeString(it, "#!/bin/sh\n") }
        assertTrue(claudeBin.toFile().setExecutable(true))
        val macBin = Files.createDirectories(home.resolve("Applications/Claude.app/Contents/MacOS"))
            .resolve("Claude")
            .also { Files.writeString(it, "#!/bin/sh\n") }
        assertTrue(macBin.toFile().setExecutable(true))
        val fixture = mapOf(
            "HOME" to home.toString(),
            "XDG_CONFIG_HOME" to xdg.toString(),
            "SPLICE_STATE_DIR" to tmp.resolve("state").toString(),
            "SPLICE_CONTROL_PORT" to controlPort.toString(),
            "PATH" to binDir.toString(),
        )
        val fixtureEnv = EnvReader { fixture[it] }
        withDaemon(tmp, home, fixtureEnv) { statePaths, _ ->
            val sideBySide = BesideDesktop(fixtureEnv, daemonUp = true)
            assertEquals(0, sideBySide.launch())
            assertTrue(sideBySide.errors.isEmpty(), sideBySide.errors.toString())
            assertEquals(1, sideBySide.launched.size)
            val configFile = sideBySide.profileDir.resolve("Claude-3p/configLibrary/$SIDE_BY_SIDE_CONFIG_ID.json")
            val written = json.parseToJsonElement(Files.readString(configFile)).jsonObject
            val models = written.getValue("inferenceModels").jsonArray.map { it.jsonObject.str("name") }
            assertEquals(listOf("claude-opus-5-5"), models)

            val desktopKey = DesktopKey(statePaths.desktopKeyFile) {}.get()
            val listed = client.get("http://127.0.0.1:$controlPort/door/v1/models") {
                header("x-api-key", desktopKey)
                header("x-splice-desktop", "app")
            }
            assertEquals(200, listed.status.value, listed.bodyAsText())
        }
    }

    private fun withDaemon(
        tmp: Path,
        home: Path,
        fixtureEnv: EnvReader,
        block: suspend (StatePaths, String) -> Unit,
    ) {
        val provider = OneModelProvider()
        try {
            fixtureHome(home, tmp) {
                runBlocking {
                    val statePaths = StatePaths(baseOverride = tmp.resolve("state"), envReader = fixtureEnv)
                    val mgmt = MgmtKey(statePaths).get()
                    val key = tmp.resolve("anthropic.json")
                        .also { Files.writeString(it, """{"api_key":"sk-fixture"}""") }
                    val daemon = Daemon(
                        topology = TopologyLoader.parse(toml(provider.baseUrl, key)),
                        statePaths = statePaths,
                        log = {},
                        refreshCall = { _, _ -> RefreshAttempt.Denied("test-denied") },
                    )
                    daemon.start()
                    try {
                        awaitListening(controlPort, headPort)
                        block(statePaths, mgmt)
                    } finally {
                        daemon.stop()
                    }
                }
            }
        } finally {
            provider.stop()
            client.close()
        }
    }

    private suspend fun on(mgmt: String, library: Path, theirs: String, statePaths: StatePaths) {
        val answer = post(mgmt, "/api/desktop/on", """{"replace_default":true}""")
        assertTrue("Without seatd" in answer.str("said"), answer.toString())
        assertTrue(answer.str("said").contains("It replaces Work Bedrock while splice is on"), answer.toString())
        val meta = json.parseToJsonElement(Files.readString(library.resolve("_meta.json"))).jsonObject
        val ours = meta.str("appliedId")
        assertTrue(ours != theirs)
        assertEquals(listOf(theirs, ours), meta.getValue("entries").jsonArray.map { it.jsonObject.str("id") })
        val written = json.parseToJsonElement(Files.readString(library.resolve("$ours.json"))).jsonObject
        assertEquals("gateway", written.str("inferenceProvider"))
        assertEquals("http://127.0.0.1:$controlPort/door", written.str("inferenceGatewayBaseUrl"))
        val headers = written.getValue("inferenceCustomHeaders").jsonObject
        assertEquals(setOf("x-splice-desktop", "x-splice-desktop-config"), headers.keys)
        assertEquals("app", headers.str("x-splice-desktop"))
        // No key anywhere in the library: the helper Desktop runs prints it.
        val desktopKey = DesktopKey(statePaths.desktopKeyFile) {}.get()
        Files.list(library).use { files -> files.forEach { assertFalse(desktopKey in Files.readString(it), "$it") } }
        val helper = Path.of(written.str("inferenceCredentialHelper"))
        assertTrue(helper.isAbsolute && Files.isExecutable(helper))
        val run = ProcessBuilder(helper.toString()).redirectErrorStream(false).start()
        val printed = run.inputStream.bufferedReader().readText().trim()
        assertTrue(run.waitFor(60, TimeUnit.SECONDS))
        assertEquals(desktopKey, printed)
    }

    /** Claude Desktop's own requests: the root probe, and discovery with the key as x-api-key in app mode. */
    private suspend fun desktopAsks(statePaths: StatePaths, mgmt: String, library: Path) {
        val root = client.get("http://127.0.0.1:$controlPort/")
        assertEquals(200, root.status.value)
        assertEquals("splice", root.bodyAsText())
        val browser = client.get("http://127.0.0.1:$controlPort/") { header("Accept", "text/html") }
        assertEquals(302, browser.status.value)
        assertEquals("app", get(mgmt, "/api/desktop").str("mode"))
        assertEquals("false", get(mgmt, "/api/desktop").str("relaunched"))
        val ours = json.parseToJsonElement(Files.readString(library.resolve("_meta.json"))).jsonObject.str("appliedId")
        val listed = discovered(statePaths, requestHeaders(library.resolve("$ours.json")))
        val ids = json.parseToJsonElement(listed).jsonObject.getValue("data").jsonArray
            .map { it.jsonObject.str("id") }
        assertEquals(listOf("claude-opus-5-5"), ids)
        val state = get(mgmt, "/api/desktop")
        assertEquals("true", state.str("relaunched"))
        assertEquals("true", state.str("picker_current"))
        features(state)
    }

    /** What of Desktop works on splice, by mode (df-features): what Desktop turns off in app mode is named with
     *  Desktop as the reason, SSH is out because the door is loopback-only, an Anthropic head answers the server web
     *  tools, and a key head that reports no plan windows is named for the usage meter. */
    private fun features(state: JsonObject) {
        val features = state.getValue("features").jsonArray.map { it.jsonObject }
        fun of(name: String, mode: String) = features.single { it.str("name") == name && it.str("mode") == mode }
        assertEquals(32, features.size, "sixteen features in each of the two modes")
        assertEquals("partly", of("your Claude Code sessions", "app").str("state"))
        assertTrue(of("your Claude Code sessions", "app").str("reason").contains("import prompt"))
        assertEquals("partly", of("projects", "app").str("state"))
        assertTrue(of("projects", "app").str("reason").contains("projectsEnabled"))
        assertEquals("unavailable", of("fast mode", "app").str("state"))
        assertTrue(of("fast mode", "app").str("reason").contains("Desktop"))
        assertTrue(of("SSH sessions", "standard").str("reason").contains("127.0.0.1"))
        assertEquals("works", of("web search and fetch", "app").str("state"))
        assertEquals("unavailable", of("usage display", "app").str("state"))
        assertTrue(of("usage display", "app").str("reason").startsWith("no plan windows come from anthropic,"))
    }

    private suspend fun off(mgmt: String, library: Path, meta: String, theirs: String, statePaths: StatePaths) {
        val answer = post(mgmt, "/api/desktop/off")
        assertTrue(answer.str("said").contains("taken out of Claude Desktop"), answer.toString())
        assertEquals(meta, Files.readString(library.resolve("_meta.json")))
        val left = Files.list(library).use { files -> files.map { it.fileName.toString() }.sorted().toList() }
        assertEquals(listOf("$theirs.json", "_meta.json").sorted(), left)
        assertFalse(Files.exists(statePaths.stateDir.resolve("desktop-credential")))
        // Their own configuration is applied again, so Desktop opens on it, not on splice.
        val state = get(mgmt, "/api/desktop")
        assertEquals("other", state.str("mode"))
        assertEquals("Work Bedrock", state.str("other"))
    }

    private fun assertIsolatedGatewayConfig(desktopHome: Path, statePaths: StatePaths) {
        val isolatedLib = desktopHome.resolve("claude-splice/Claude-3p/configLibrary")
        val meta = json.parseToJsonElement(Files.readString(isolatedLib.resolve("_meta.json"))).jsonObject
        assertEquals(SIDE_BY_SIDE_CONFIG_ID, meta.str("appliedId"))
        val written = json.parseToJsonElement(
            Files.readString(isolatedLib.resolve("$SIDE_BY_SIDE_CONFIG_ID.json")),
        ).jsonObject
        assertEquals("gateway", written.str("inferenceProvider"))
        assertEquals("http://127.0.0.1:$controlPort/door", written.str("inferenceGatewayBaseUrl"))
        assertEquals("3p", written.str("deploymentMode"))
        val models = written.getValue("inferenceModels").jsonArray.map { it.jsonObject.str("name") }
        assertEquals(listOf("claude-opus-5-5"), models)
        val helper = Path.of(written.str("inferenceCredentialHelper"))
        assertTrue(helper.isAbsolute && Files.isExecutable(helper))
        val desktopKey = DesktopKey(statePaths.desktopKeyFile) {}.get()
        val run = ProcessBuilder(helper.toString()).redirectErrorStream(false).start()
        val printed = run.inputStream.bufferedReader().readText().trim()
        assertTrue(run.waitFor(60, TimeUnit.SECONDS))
        assertEquals(desktopKey, printed)
    }

    private suspend fun assertIsolatedRelaunchAndOff(mgmt: String, desktopHome: Path, statePaths: StatePaths) {
        assertEquals("side_by_side", get(mgmt, "/api/desktop").str("mode"))
        assertEquals("false", get(mgmt, "/api/desktop").str("relaunched"))
        assertEquals("null", get(mgmt, "/api/desktop").str("mcp_servers_loaded"), "no start of it has been seen")
        val isolatedLib = desktopHome.resolve("claude-splice/Claude-3p/configLibrary")
        discovered(statePaths, requestHeaders(isolatedLib.resolve("$SIDE_BY_SIDE_CONFIG_ID.json")))
        val activeState = get(mgmt, "/api/desktop")
        assertEquals("true", activeState.str("relaunched"))
        assertEquals("true", activeState.str("picker_current"))
        assertEquals("true", activeState.str("mcp_servers_loaded"))
        val rotated = post(mgmt, "/api/desktop/rotate-key").str("said")
        assertTrue("credential helper gives it the new key" in rotated, rotated)
        post(mgmt, "/api/desktop/off")
        assertEquals("off", get(mgmt, "/api/desktop").str("mode"))
        assertFalse(Files.exists(desktopHome.resolve("Claude-3p")))
    }

    /** The headers every request of a Desktop that loads [configFile] carries. */
    private fun requestHeaders(configFile: Path): Map<String, String> =
        json.parseToJsonElement(Files.readString(configFile)).jsonObject
            .getValue("inferenceCustomHeaders").jsonObject.mapValues { it.value.jsonPrimitive.content }

    /** Claude Desktop's model discovery, with its key as x-api-key and the headers [carried]; what the door answered. */
    private suspend fun discovered(statePaths: StatePaths, carried: Map<String, String>): String {
        val desktopKey = DesktopKey(statePaths.desktopKeyFile) {}.get()
        val listed = client.get("http://127.0.0.1:$controlPort/door/v1/models") {
            header("x-api-key", desktopKey)
            carried.forEach { (name, value) -> header(name, value) }
        }
        val text = listed.bodyAsText()
        assertEquals(200, listed.status.value, text)
        return text
    }

    private suspend fun post(key: String, path: String, body: String = "{}"): JsonObject {
        val response = client.post("http://127.0.0.1:$controlPort$path") {
            header("Authorization", "Bearer $key")
            setBody(body)
        }
        val text = response.bodyAsText()
        assertEquals(200, response.status.value, text)
        return json.parseToJsonElement(text).jsonObject
    }

    private suspend fun assertMalformedPolicyUnchanged(key: String, overrides: Path, applied: Path) {
        val saved = Files.readString(overrides)
        val published = Files.readString(applied)
        val malformed = listOf(
            """{"desktopHome":"simple","desktopHome":null}""",
            """{"desktopHome":simple,"mcpToolTimeoutSec":700}""",
        )
        for (body in malformed) {
            val reply = client.patch("http://127.0.0.1:$controlPort/api/desktop/policy") {
                header("Authorization", "Bearer $key")
                setBody(body)
            }
            assertEquals(400, reply.status.value)
            assertEquals(saved, Files.readString(overrides))
            assertEquals(published, Files.readString(applied))
            assertEquals("false", get(key, "/api/desktop/policy").str("restart_required"))
        }
    }

    private suspend fun patch(key: String, path: String, body: String): JsonObject {
        val response = client.patch("http://127.0.0.1:$controlPort$path") {
            header("Authorization", "Bearer $key")
            setBody(body)
        }
        val text = response.bodyAsText()
        assertEquals(200, response.status.value, text)
        return json.parseToJsonElement(text).jsonObject
    }

    private suspend fun get(key: String, path: String): JsonObject {
        val response = client.get("http://127.0.0.1:$controlPort$path") { header("Authorization", "Bearer $key") }
        val body = response.bodyAsText()
        assertEquals(200, response.status.value, body)
        return json.parseToJsonElement(body).jsonObject
    }

    private fun JsonObject.str(key: String): String = getValue(key).jsonPrimitive.content

    /** [block] over the fixture home [home], with Claude Desktop's managed configuration looked for under [tmp], never
     *  the machine's. */
    private fun fixtureHome(home: Path, tmp: Path, block: () -> Unit) =
        UserHome.within(home) { DesktopFixtures.within(tmp.resolve("etc/managed-settings.json"), block) }

    private fun toml(base: String, key: Path): String = """
        [daemon]
        control_port = $controlPort

        [providers.anthropic]
        dialect = "anthropic-passthrough"
        base_url = "$base"
        auth = { kind = "api-key", file = "${key.toString().replace("\\", "/")}" }
        [[providers.anthropic.models]]
        id = "claude-opus-5-5"
        context_window = 200000

        [heads.anthropic]
        provider = "anthropic"
        port = $headPort
        discovery_prefix = "claude-anthropic--"
        pinned_model = "claude-opus-5-5"
        claude = { command = "claude-anthropic" }
    """.trimIndent()
}

private class NativeGatewayHome(private val tmp: Path) {
    val home: Path = Files.createDirectories(tmp.resolve("home"))
    private val vars = mapOf(
        "HOME" to home.toString(),
        "XDG_CONFIG_HOME" to tmp.resolve("config").toString(),
        "SPLICE_STATE_DIR" to tmp.resolve("state").toString(),
    )
    val env = EnvReader { vars[it] }
    val desktopHome: Path get() = DesktopAppConfig(env).library.parent.parent
    private val settings = Files.createDirectories(home.resolve(".claude")).resolve("settings.json")
    private val guard = """{"matcher":"*","hooks":[{"type":"command","command":"guard"}]}"""
    private val before = """{"permissions":{"defaultMode":"bypassPermissions"},"hooks":{"PreToolUse":[$guard]}}"""

    fun withManagedFolder(block: () -> Unit) {
        select("native")
        Files.writeString(settings, before)
        val property = "splice.managedSettingsDir"
        val prior = System.setProperty(property, tmp.resolve("managed").toString())
        try {
            block()
        } finally {
            if (prior == null) System.clearProperty(property) else System.setProperty(property, prior)
        }
    }

    fun select(name: String) {
        val config = Files.createDirectories(tmp.resolve("config/splice")).resolve("splice.toml")
        Files.writeString(config, "desktop.code_launcher = \"$name\"")
    }

    fun adminWrapper() {
        val directory = Files.createDirectories(tmp.resolve("managed"))
        Files.writeString(directory.resolve("managed-settings.json"), """{"processWrapper":"/org/wrapper"}""")
    }

    fun assertProfile(wrapped: Boolean) {
        val file = desktopHome.resolve("claude-splice/Claude-3p/configLibrary/$SIDE_BY_SIDE_CONFIG_ID.json")
        val profile = Json.parseToJsonElement(Files.readString(file)).jsonObject
        assertEquals("bypassPermissions", profile.getValue("codeDefaultPermissionMode").jsonPrimitive.content)
        assertEquals(wrapped.toString(), profile.getValue("claudeCodeProcessWrapperEnabled").jsonPrimitive.content)
        assertEquals(before, Files.readString(settings))
    }
}
