package splice.app.mods.mcp

import io.ktor.client.HttpClient
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.delete
import io.ktor.client.request.post
import io.ktor.http.HttpStatusCode
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.app.desktop.DesktopRosterRefresh
import splice.app.desktop.setup.DesktopOwnMcp
import splice.app.modes.DaemonModes
import splice.app.mods.MOD_MANIFEST_PATH
import splice.app.mods.sessions.ModLaunches
import splice.core.client.FOREGROUND_OWNER_ENV
import splice.launch.LaunchModSettings
import splice.launch.LaunchNotice
import splice.launch.LaunchRecipe
import splice.launch.ModsOff
import splice.modes.api.FoundMode
import splice.modes.api.Mode
import splice.modes.api.ModeAnswer
import splice.modes.api.ModeCall
import splice.modes.api.ModeCatalog
import splice.modes.api.ModeKind
import splice.modes.api.ModeManifest
import splice.modes.api.ModeOffer
import splice.modes.api.ModeTool
import splice.storage.config.MgmtKey
import java.nio.file.Files
import java.nio.file.Path

class ModMcpTest {
    @TempDir
    lateinit var home: Path

    private fun withMod(block: suspend ModMcpRig.(HttpClient) -> Unit) = testApplication {
        val fixture = ModMcpRig(home)
        application { routing { fixture.register(this) } }
        fixture.rig.runner.start()
        try {
            fixture.install(client)
            fixture.block(client)
        } finally {
            fixture.rig.runner.stop()
        }
    }

    @Test
    fun `an MCP Apps host lists and calls the public tool then reads the linked HTML`() = withMod { client ->
        assertEquals(HttpStatusCode.Unauthorized, client.post("/mcp/harbor").status)
        val session = open(client)
        val listing = rpc(client, "tools/list", session = session).result()
        val tool = listing.getValue("tools").jsonArray.single().jsonObject
        assertEquals("show", tool.text("name"))
        assertEquals("Harbor: show", tool.text("description"))
        assertEquals(Json.parseToJsonElement(MOD_TEST_SCHEMA), tool["inputSchema"])
        assertEquals(Json.parseToJsonElement(MOD_TEST_META), tool["_meta"])
        val answer = rpc(client, "tools/call", show, session).result()
        assertEquals("low", answer.getValue("_meta").jsonObject.text("tide"))
        val content = answer.getValue("content").jsonArray
        assertEquals("south", content.first().jsonObject.text("text"))
        val link = content.last().jsonObject
        assertEquals("resource_link", link.text("type"))
        val uri = link.text("uri")
        assertEquals("ui://harbor/map", uri)
        val resources = rpc(client, "resources/list", session = session).result().getValue("resources").jsonArray
        val entry = resources.single { it.jsonObject.text("uri") == uri }.jsonObject
        assertEquals("Map", entry.text("name"))
        assertEquals("text/html;profile=mcp-app", entry.text("mimeType"))
        assertFalse("file" in entry)
        val page = rpc(client, "resources/read", """{"uri":"$uri"}""", session).page()
        assertEquals(uri, page.text("uri"))
        assertEquals(entry.text("mimeType"), page.text("mimeType"))
        assertEquals("<h1>Harbor</h1>", page.text("text"))
    }

    @Test
    fun `neither a Desktop caller header nor arguments nor metadata grant app visibility or a launch identity`() =
        withMod { client ->
            val hidden = """{"name":"close","_meta":{"caller":"app"},"arguments":{"caller":"app","port":"south"}}"""
            assertEquals("-32602", rpc(client, "tools/call", hidden, "fake").code())
            val first = open(client)
            val second = open(client)
            assertNotEquals("fake", first)
            assertNotEquals(first, second)
            suspend fun identity(session: String): String {
                val answer = rpc(client, "tools/call", show, session).result().getValue("structuredContent").jsonObject
                assertEquals("model", answer.text("caller"))
                return answer.text("session")
            }
            val bound = identity(first)
            assertTrue(bound.startsWith("mcp:"))
            assertNotEquals(first, bound)
            assertNotEquals(bound, identity("fake"))
            assertNotEquals(bound, identity("$first-tampered"))
            assertNotEquals(bound, identity(second))
            assertNotEquals(bound, identity(bound))
            val live = """{"uri":"ui://harbor/live","_meta":{"session":"fake"}}"""
            coroutineScope {
                val read = async { rpc(client, "resources/read", live, first).page() }
                val other = async { rpc(client, "resources/read", live, second).page() }
                assertEquals("<p>$bound</p>", read.await().text("text"))
                assertEquals("<p>${identity(second)}</p>", other.await().text("text"))
            }
        }

    @Test
    fun `an unknown URI differs from a failed render and a failed tool is an MCP tool error`() = withMod { client ->
        val unknown = rpc(client, "resources/read", """{"uri":"ui://another/map"}""")
        assertEquals("-32002", unknown.code())
        val failure = rpc(client, "resources/read", """{"uri":"ui://harbor/error"}""")
        assertEquals("-32603", failure.code())
        val answer = rpc(client, "tools/call", """{"name":"show","arguments":{"port":"closed"}}""").result()
        assertEquals("true", answer.text("isError"))
        assertTrue(answer.getValue("content").jsonArray.first().jsonObject.text("text").isNotBlank())
        assertEquals("-32602", rpc(client, "tools/call", """{"name":"show","arguments":[]}""").code())
    }

    @Test
    fun `a generic host needs no proprietary surface or handler to read static markup`() = testApplication {
        val fixture = ModMcpRig(home)
        fixture.caller = null
        application { routing { fixture.register(this) } }
        val rig = fixture.rig
        val source = rig.fixture("harbor", "export function register() {}")
        Files.writeString(
            source.resolve(MOD_MANIFEST_PATH),
            """
            {"name":"harbor","version":"1.0.0","description":"A static page","surfaces":["console"],
             "views":[{"uri":"ui://harbor/chart","name":"Chart","file":"chart.html"}]}
            """.trimIndent(),
        )
        Files.writeString(source.resolve("chart.html"), "<h1>Chart</h1>")
        rig.runner.start()
        try {
            rig.install(client, source)
            assertTrue(fixture.servers.names("", "desktop").isEmpty())
            val page = fixture.rpc(client, "resources/read", """{"uri":"ui://harbor/chart"}""").page()
            assertEquals("<h1>Chart</h1>", page.text("text"))
            val removed = client.delete("/api/mods/harbor") { bearerAuth(MgmtKey(rig.paths).get()) }
            assertEquals(HttpStatusCode.OK, removed.status)
            assertEquals(HttpStatusCode.ServiceUnavailable, fixture.post(client, "resources/list", "{}", null).status)
        } finally {
            rig.runner.stop()
        }
    }

    @Test
    fun `a serving mod reaches launches and Desktop and disappears on disable`() = withMod { client ->
        val state = rig.paths.stateDir
        val desktop = DesktopOwnMcp(state, servers)
        val launches = ModLaunches(rig.paths.modsDir, {}, rig.mods)
        val launch = ModMcpLaunch(servers, launches, sharing, state, log = {})
        val argv = listOf("claude", "--print", "question")
        fun recipe(owner: String, off: ModsOff, args: List<String> = argv): LaunchRecipe {
            launches.launched(LaunchNotice(owner, null, null, LaunchModSettings(modsOff = off)))
            return LaunchRecipe(mapOf(FOREGROUND_OWNER_ENV to owner), emptyList(), args)
        }
        val on = recipe("normal", ModsOff())
        val config = launch.added(on).argv.single { it.startsWith("--mcp-config=") }.substringAfter('=')
        assertEquals(argv, launch.added(recipe("quiet", ModsOff(all = true))).argv)
        assertEquals(argv, launch.added(recipe("partial", ModsOff(names = setOf("harbor")))).argv)
        val strict = recipe("strict", ModsOff(), listOf("claude", "--strict-mcp-config"))
        assertEquals(strict, launch.added(strict))
        val listed = Json.parseToJsonElement(Files.readString(Path.of(config))).jsonObject
        val entry = listed.getValue("mcpServers").jsonObject.getValue("harbor").jsonObject
        assertTrue(entry.text("url").endsWith("/mcp/harbor"))
        assertEquals(listOf("harbor"), desktop.names())
        assertEquals(desktop.names(), DesktopOwnMcp(state).recorded())
        val oldSession = open(client)
        val original = rpc(client, "tools/call", show, oldSession).result().getValue("structuredContent")
        rig.disable(client, "harbor")
        assertEquals(on, launch.added(on))
        assertTrue(desktop.names().isEmpty())
        assertEquals(HttpStatusCode.ServiceUnavailable, post(client, "tools/list", "{}", null).status)
        rig.enable(client, "harbor")
        assertEquals(listOf("harbor"), servers.names("acme", "head"))
        val resumed = rpc(client, "tools/call", show, oldSession).result()
        assertEquals(original, resumed["structuredContent"])
        val view = rpc(client, "resources/read", """{"uri":"ui://harbor/live"}""", oldSession).page()
        assertEquals("<p>${original.jsonObject.text("session")}</p>", view.text("text"))
        assertTrue("structuredContent" in rpc(client, "tools/call", show, open(client)).result())
    }

    @Test
    fun `Desktop's standalone bridge tracks readiness and withdrawal after startup`() = withMod { client ->
        val state = rig.paths.stateDir
        val live = DesktopOwnMcp(state, servers)
        val bridge = DesktopOwnMcp(state)
        val refresh = DesktopRosterRefresh { live.names() }
        coroutineScope {
            val watching = launch { servers.publishChanges(refresh) }
            try {
                rig.eventually { bridge.recorded().takeIf { "harbor" in it } }
                rig.disable(client, "harbor")
                rig.eventually { bridge.recorded().takeIf { it.isEmpty() } }
                rig.enable(client, "harbor")
                assertEquals(listOf("harbor"), rig.eventually { bridge.recorded().takeIf { it.isNotEmpty() } })
            } finally {
                watching.cancelAndJoin()
            }
        }
        // A mod already loaded before openDesktop keeps its snapshot until changed, while one that appeared
        // after the pre-open snapshot publishes immediately once Desktop is ready.
        Files.deleteIfExists(state.resolve("desktop-own-mcp.json"))
        coroutineScope {
            val caughtUp = launch { servers.publishChanges(refresh, initial = emptyList()) }
            try {
                assertEquals(listOf("harbor"), rig.eventually { bridge.recorded().takeIf { "harbor" in it } })
            } finally {
                caughtUp.cancelAndJoin()
            }
        }
        coroutineScope {
            val settled = launch { servers.publishChanges(refresh, initial = listOf("harbor")) }
            try {
                rig.disable(client, "harbor")
                assertEquals(emptyList<String>(), rig.eventually { bridge.recorded().takeIf { it.isEmpty() } })
            } finally {
                settled.cancelAndJoin()
            }
        }
    }

    @Test
    fun `a JAR server keeps its name even when off and a user server owns both discovery and its route`() =
        withMod {
            modes = jarMode(on = true)
            val server = checkNotNull(servers.server("harbor", "", "door"))
            assertEquals("tides", server.tools().single().jsonObject.text("name"))
            assertEquals(listOf("harbor"), servers.names("", "door"))
            modes = jarMode(on = false)
            assertNull(servers.server("harbor", "", "door"))
            assertTrue(servers.names("", "door").isEmpty())
            modes = null
            Files.writeString(home.resolve(".claude.json"), """{"mcpServers":{"harbor":{"command":"their-own"}}}""")
            assertTrue(servers.names("", "desktop").isEmpty())
            assertNull(servers.server("harbor", null, null))
        }

    private fun jarMode(on: Boolean): DaemonModes {
        val offer = ModeOffer(on, emptyList(), emptyList(), emptyList())
        val manifest = ModeManifest("jetty", "A pier", "harbor", "Jetty", listOf("tides"), ModeKind.MCP, offer)
        val handler = object : Mode {
            override fun answer(call: ModeCall) = ModeAnswer.Text("Tides")
        }
        val tool = ModeTool("tides", "Tides", JsonObject(emptyMap()), null, "mcp__harbor__tides")
        val mode = FoundMode(manifest, listOf(tool), emptyList(), null, handler)
        return DaemonModes(ModeCatalog(listOf(mode), emptyList(), listOf("jetty")), emptyMap(), emptyList(), home)
    }

    private val show = """{"name":"show","_meta":{"session":"fake","caller":"app"},""" +
        """"arguments":{"port":"south","session":"fake","caller":"app"}}"""

    private fun JsonObject.result(): JsonObject = getValue("result").jsonObject
    private fun JsonObject.text(key: String): String = getValue(key).jsonPrimitive.content
    private fun JsonObject.page(): JsonObject = result().getValue("contents").jsonArray.single().jsonObject
    private fun JsonObject.code(): String = getValue("error").jsonObject.text("code")
}
