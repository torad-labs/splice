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
import splice.app.control.engine.ControlRouteClaims
import splice.app.modes.PersonMcpNames
import splice.app.modes.modJar
import splice.client.mcp.OwnMcpLaunch
import splice.core.client.FOREGROUND_OWNER_ENV
import splice.core.mode.ModeSetting
import splice.core.model.DesktopRosterRefresh
import splice.core.util.LogSink
import splice.desktop.ProjectRegistration
import splice.desktop.setup.DesktopOwnMcp
import splice.launch.LaunchModSettings
import splice.launch.LaunchNotice
import splice.launch.LaunchRecipe
import splice.launch.ModsOff
import splice.modes.api.FoundMode
import splice.modes.api.Mode
import splice.modes.api.ModeAnswer
import splice.modes.api.ModeCall
import splice.modes.api.ModeCaller
import splice.modes.api.ModeCatalog
import splice.modes.api.ModeKind
import splice.modes.api.ModeManifest
import splice.modes.api.ModeOffer
import splice.modes.api.ModeTool
import splice.modeshost.DaemonModes
import splice.modeshost.ModeBoot
import splice.modeshost.ProjectTools
import splice.mods.ModProjects
import splice.mods.run.ModRunner
import splice.mods.sessions.ModLaunches
import splice.storage.config.MgmtKey
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions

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
            source.resolve(".splice-mod/mod.json"),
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

    @Test
    fun `project-scoped mods are injected only into launches in that repository`() = testApplication {
        val scopedHome = Files.createDirectories(home.resolve("scoped-home")).toRealPath()
        // ProjectRegistration rejects a group-writable home, including one created under umask 002.
        Files.setPosixFilePermissions(scopedHome, PosixFilePermissions.fromString("rwx------"))
        val repoA = Files.createDirectories(scopedHome.resolve("repo-a")).toRealPath()
        val gitA = Files.createDirectories(repoA.resolve(".git"))
        val wtA = Files.createDirectories(scopedHome.resolve("wt-a")).toRealPath()
        val wtGit = Files.createDirectories(gitA.resolve("worktrees/wt-a"))
        Files.writeString(wtGit.resolve("commondir"), "../..\n")
        Files.writeString(wtA.resolve(".git"), "gitdir: ${wtGit.toAbsolutePath()}\n")
        val repoB = Files.createDirectories(scopedHome.resolve("repo-b")).toRealPath()
        Files.createDirectories(repoB.resolve(".git"))
        val trusts = listOf(repoA, wtA, repoB).joinToString(",") { "\"$it\":{\"hasTrustDialogAccepted\":true}" }
        val claudeJson = scopedHome.resolve(".claude.json")
        Files.writeString(claudeJson, """{"projects":{$trusts}}""")
        Files.setPosixFilePermissions(claudeJson, PosixFilePermissions.fromString("rw-------"))
        val rig = splice.app.mods.RunnerTestRig(scopedHome)
        val registration = splice.desktop.ProjectRegistration(scopedHome)
        assertTrue(registration.granted(wtA), "the isolated trust file must authorize the worktree")
        val projects = splice.mods.ModProjects(rig.paths, {}, registration = registration, home = scopedHome)
        val modDir = Files.createDirectories(wtA.resolve(".splice/mods/toolkit"))
        val hook = "export function register(on) { " +
            """on("tool.call", { server: "toolkit", tool: "ping" }, async () => ({ content: [] })); }"""
        val hooks = Files.createDirectory(modDir.resolve("hooks"))
        Files.writeString(hooks.resolve("hooks.json"), """{"modules":["./register.ts"]}""")
        Files.writeString(hooks.resolve("register.ts"), hook)
        val manifestPath = modDir.resolve(".splice-mod/mod.json")
        Files.createDirectories(manifestPath.parent)
        Files.writeString(
            manifestPath,
            """{"name":"toolkit","version":"1.0.0","description":"Repo mod","surfaces":["mcp"],"tools":["ping"]}""",
        )
        val toolsDir = Files.createDirectory(modDir.resolve("tools"))
        Files.writeString(toolsDir.resolve("ping.json"), """{"type":"object"}""")
        Files.writeString(toolsDir.resolve("ping.md"), "Ping")
        val runner = splice.mods.run.ModRunner(rig.paths, rig.mods, {}, projects = projects)
        val servers = ModMcp(runner, splice.app.modes.PersonMcpNames(scopedHome, rig.paths)) { null }
        val launches = splice.mods.sessions.ModLaunches(rig.paths.modsDir, {}, rig.mods, projects = projects)
        val sharing = splice.core.mcp.McpSharing(
            true,
            emptySet(),
            "http://127.0.0.1:1/mcp/",
            { "k" },
            splice.core.mcp.DirectoryProbe { false },
        )
        val launch = ModMcpLaunch(servers, launches, sharing, rig.paths.stateDir, log = {})
        runner.start()
        try {
            assertTrue(projects.serve(wtA))
            val surface = rig.eventually { runner.surfaces().firstOrNull { it.name == "toolkit" } }
            assertTrue("tool.call" in surface.events, "the project mod must register its tool handler")
            val argv = listOf("claude", "--print", "question")
            fun launched(owner: String, cwd: String?): List<String> {
                launches.launched(LaunchNotice(owner, null, cwd, LaunchModSettings()))
                val out = launch.added(LaunchRecipe(mapOf(FOREGROUND_OWNER_ENV to owner), emptyList(), argv))
                val cfg = out.argv.singleOrNull { it.startsWith("--mcp-config=") }?.substringAfter('=')
                    ?: return emptyList()
                val listed = Json.parseToJsonElement(Files.readString(Path.of(cfg))).jsonObject
                return listed.getValue("mcpServers").jsonObject.keys.sorted()
            }
            assertEquals(listOf("toolkit"), launched("in-wt-a", wtA.toString()))
            assertEquals(listOf("toolkit"), launched("in-repo-a", repoA.toString()))
            assertEquals(emptyList<String>(), launched("in-repo-b", repoB.toString()))
            assertEquals(emptyList<String>(), launched("no-cwd", null))
        } finally {
            runner.stop()
        }
    }

    @Test
    fun `a project's archives are named to launches in that repository as their switches say, and to Desktop`() {
        val ownHome = Files.createDirectories(home.resolve("archive-home")).toRealPath()
        Files.setPosixFilePermissions(ownHome, PosixFilePermissions.fromString("rwx------"))
        val (repoA, repoB) = listOf("repo-a", "repo-b").map { name ->
            Files.createDirectories(ownHome.resolve(name).resolve(".git")).parent
        }
        val folder = Files.createDirectories(repoA.resolve(".splice/mods"))
        Files.write(folder.resolve("demo.jar"), modJar(kind = "mcp"))
        val offHeads = "[callers]\noff = [\"head\"]"
        Files.write(folder.resolve("quay.jar"), modJar(name = "quay", kind = "mcp", offer = offHeads))
        val trusts = listOf(repoA, repoB).joinToString(",") { "\"$it\":{\"hasTrustDialogAccepted\":true}" }
        val claudeJson = Files.writeString(ownHome.resolve(".claude.json"), """{"projects":{$trusts}}""")
        Files.setPosixFilePermissions(claudeJson, PosixFilePermissions.fromString("rw-------"))
        val fixture = ModMcpRig(ownHome)
        val paths = fixture.rig.paths
        val projects = ModProjects(paths, {}, ProjectRegistration(ownHome), ownHome)
        val runner = ModRunner(paths, fixture.rig.mods, {}, projects = projects)
        val boot = ModeBoot(claimsFactory = ::ControlRouteClaims)
        val on = mapOf(
            "demo" to ModeSetting(on = true, heads = mapOf("acme" to false)),
            "quay" to ModeSetting(on = true),
        )
        val tools = ProjectTools(paths, boot, runner, LogSink {})
        val modes = DaemonModes(boot.fixed, on, emptyList(), paths.stateDir, projects = tools)
        val servers = ModMcp(runner, PersonMcpNames(ownHome, paths)) { modes }
        val launches = ModLaunches(paths.modsDir, {}, fixture.rig.mods, projects = projects)
        val mods = ModMcpLaunch(servers, launches, fixture.sharing, paths.stateDir, log = {})
        val everywhere = OwnMcpLaunch(servers.jars, fixture.sharing, paths.stateDir, LogSink {})

        // What a launch names: the servers every folder gets, then its own project's.
        fun launched(
            cwd: Path,
            head: String = "",
            caller: ModeCaller = ModeCaller.DOOR,
        ): List<Pair<String, JsonObject>> {
            val owner = "${cwd.fileName}"
            launches.launched(LaunchNotice(owner, null, "$cwd", LaunchModSettings()))
            val argv = everywhere.added(listOf("claude"), head, caller.wire, emptyList())
            val recipe = LaunchRecipe(mapOf(FOREGROUND_OWNER_ENV to owner), emptyList(), argv)
            val files = mods.added(recipe, head, caller).argv.filter { it.startsWith("--mcp-config=") }
            return files.flatMap { word ->
                val file = Files.readString(Path.of(word.substringAfter('=')))
                val listed = Json.parseToJsonElement(file).jsonObject.getValue("mcpServers").jsonObject
                listed.map { (name, entry) -> name to entry.jsonObject.getValue("headers").jsonObject }
            }.sortedBy { it.first }
        }
        assertEquals(listOf("ext_demo", "ext_quay"), launched(repoA).map { it.first })
        assertEquals(emptyList<String>(), launched(repoB).map { it.first })
        assertEquals(emptyList<String>(), launched(repoA, "acme", ModeCaller.HEAD).map { it.first })
        val (server, headers) = launched(repoA, "kimi", ModeCaller.HEAD).single()
        assertEquals(
            listOf("ext_demo", "kimi", "head"),
            listOf(server, headers.text("X-Splice-Head"), headers.text("X-Splice-Caller")),
        )
        assertTrue(servers.names("", "desktop").containsAll(listOf("ext_demo", "ext_quay")))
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
