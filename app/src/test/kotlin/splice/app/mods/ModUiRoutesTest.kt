package splice.app.mods

import io.ktor.client.HttpClient
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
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
import splice.app.control.ControlAuth
import splice.app.control.FixturePorts
import splice.app.control.mount.ControlGuard
import splice.app.control.mount.SessionsMount
import splice.app.control.mount.SessionsWiring
import splice.core.util.LogSink
import splice.launch.LaunchModSettings
import splice.launch.LaunchNotice
import splice.launch.ModsOff
import splice.mods.run.ModCallRows
import splice.mods.sessions.ModLaunches
import splice.sessions.registry.SessionRegistry
import splice.sessions.registry.SessionRoute
import splice.storage.config.ConfigService
import splice.storage.config.MgmtKey
import java.nio.file.Files
import java.nio.file.Path

private const val LIST = "/api/sessions?kind=all&surface=console"
private const val BOARD = "/api/mods/board"
private const val ACTION = """{"tool":"resolve","arguments":{"session":"claim","reason":"yes"}}"""
private const val PAGE = """{"kind":"page","page":"queue"}"""

class ModUiRoutesTest {
    @TempDir
    lateinit var root: Path

    @Test
    fun `console gets host and verified rows without changing the legacy session list`() = withBoard {
        val plain = get("/api/sessions")
        assertTrue("gone_mark" in plain && "rows" !in plain)
        assertEquals(2, plain.getValue("sessions").jsonArray.size)
        val rows = get(LIST).getValue("rows").jsonArray.map { it.jsonObject }.associateBy { it.field("id") }
        assertEquals(setOf("shown", "quiet", "board:vote", "board:child", "board:lost", "board:loop"), rows.keys)
        assertFalse("parent" in rows.getValue("board:loop"))
        assertEquals("Shown", rows.getValue("shown").field("title"))
        assertEquals("shown", rows.getValue("board:vote").field("parent"))
        assertEquals("a".repeat(256), rows.getValue("board:vote").getValue("labels").jsonObject.field("ticket"))
        assertEquals("board:vote", rows.getValue("board:child").field("parent"))
        assertFalse("parent" in rows.getValue("board:lost"))
        val notice = get(BOARD).field("lastError")
        assertTrue("board:lost" in notice && "missing" in notice)
        assertTrue("board:many" in notice && "actions" in notice)
        assertTrue("board:badstate" in notice && "status" in notice)
        assertTrue("board:oversize" in notice && "labels" in notice)
        assertTrue("board:uppercase" in notice && "labels" in notice)
        assertFalse("shown" in notice, "legitimate session rows from next are not errors")
        val command = post("command", """{"command":"names","args":"visible"}""").answer()
        assertEquals("visible:shown", command.field("text"), "the mod cannot see the opted-out session")
    }

    @Test
    fun `a mod named revision keeps its own catalog entry separate from the UI revision`() = withBoard {
        val path = "/api/mods/revision"
        assertEquals(HttpStatusCode.NotFound, client.get(path) { bearerAuth(guard.console.get()) }.status)
        rig.install(client, rig.fixture("revision", "export function register() {}"))
        assertEquals("revision", get(path).field("name"))
        assertEquals(setOf("revision"), get("/api/mods/ui/revision").keys)
    }

    @Test
    fun `an app action uses the serving mod and invalidates the listing without assuming a session`() = withBoard {
        val before = get(LIST).getValue("revision")
        val reply = post("action", ACTION).answer()
        val text = reply.getValue("content").jsonArray.single().jsonObject.field("text")
        assertEquals("board:app:none:yes", text)
        val revision = get("/api/mods/ui/revision").getValue("revision")
        assertNotEquals(before, revision)
        val after = get(LIST)
        assertEquals(revision, after.getValue("revision"))
        assertFalse("board:vote" in after.toString())
        rig.disable(client, "board")
        assertEquals(HttpStatusCode.NotFound, post("action", ACTION).status)
        assertEquals(HttpStatusCode.NotFound, render(PAGE).status)
        assertNotEquals(revision, get("/api/mods/ui/revision").getValue("revision"))
    }

    @Test
    fun `only declared slots and commands and local app tools reach the console`() = withBoard {
        val page = render(PAGE).answer()
        assertEquals("console:page:dark:640:none", page.field("title"))
        assertEquals("<p>Board</p>", page.field("html"))
        val row = render("""{"kind":"row","row":"board:vote"}""").answer()
        assertEquals("console:row:dark:640:none", row.field("title"))
        val view = render("""{"kind":"view","uri":"ui://board/vote"}""").answer()
        assertEquals("console:view:dark:640:none", view.field("title"))
        val undeclared = render("""{"kind":"page","page":"secret"}""").answer(HttpStatusCode.BadRequest)
        assertTrue("board" in undeclared.field("error") && "secret" in undeclared.field("error"))
        for (slot in listOf("""{"kind":"view","uri":"ui://elsewhere"}""", """{"kind":"row","row":"other:vote"}""")) {
            assertEquals(HttpStatusCode.BadRequest, render(slot).status)
        }
        assertEquals(HttpStatusCode.BadRequest, render(PAGE, "desktop").status)
        assertEquals(HttpStatusCode.BadRequest, post("command", """{"command":"other","args":""}""").status)
        for (tool in listOf("model", "unknown", "mcp__other__resolve")) {
            assertEquals(HttpStatusCode.BadRequest, post("action", """{"tool":"$tool","arguments":{}}""").status)
        }
        val forged = """{"tool":"resolve","arguments":{},"caller":"model","session":"quiet"}"""
        assertEquals(HttpStatusCode.BadRequest, post("action", forged).status)
        assertEquals(HttpStatusCode.Unauthorized, post("action", ACTION, guard.mcpAccessKey()).status)
        assertEquals(HttpStatusCode.Unauthorized, client.get(LIST).status)
    }

    @Test
    fun `a declared file needs no render hook and a different surface cannot add console rows`() = withBoard {
        val source = rig.fixture("card", "export function register() {}")
        Files.writeString(source.resolve("card.html"), "<p>Static</p>")
        Files.writeString(
            source.resolve(".splice-mod/mod.json"),
            """{"name":"card","description":"Card","version":"1.0.0",
                "views":[{"uri":"ui://card/view","file":"card.html","name":"Card"}]}""",
        )
        rig.install(client, source)
        val slot = """{"kind":"view","uri":"ui://card/view"}"""
        val view = render(slot, mod = "card").answer()
        assertEquals("<p>Static</p>", view.field("html"))
        val other = rig.fixture(
            "other",
            """export function register(on) {
                on("sessions.list", async () => [{id:"other:one",kind:"job",mod:"other",title:"Job",status:"done"}]);
            }""",
        )
        val manifest = other.resolve(".splice-mod/mod.json")
        Files.writeString(manifest, Files.readString(manifest).replace("console", "desktop"))
        rig.install(client, other)
        assertFalse("other:one" in get(LIST).toString())
    }

    @Test
    fun `one failed listing leaves other rows visible and names the failure in the catalog`() = withBoard {
        val broken = rig.fixture(
            "broken",
            """export function register(on) {
                on("sessions.list", async () => { throw Error("board unavailable"); });
            }""",
        )
        rig.install(client, broken)
        assertTrue("board:vote" in get(LIST).toString())
        val entries = get("/api/mods").getValue("mods").jsonArray.map { it.jsonObject }
        val failure = entries.single { it.field("name") == "broken" }.field("lastError")
        assertTrue("board unavailable" in failure)
    }

    private fun withBoard(test: suspend App.() -> Unit) = testApplication {
        val rig = RunnerTestRig(root)
        val log = LogSink {}
        val guard = ControlAuth(MgmtKey(rig.paths, log), log).guard()
        val ports = FixturePorts().apply {
            mods = rig.mods
            modRunner = rig.runner
        }
        val launches = ModLaunches(rig.paths.modsDir, log, rig.mods)
        val off = LaunchModSettings(modsOff = ModsOff(names = setOf("board")))
        launches.launched(LaunchNotice("owner", null, null, off))
        launches.forTurn("quiet", "owner")
        val dir = Files.createDirectory(root.resolve("registry"))
        Files.writeString(dir.resolve("1.json"), """{"pid":1,"sessionId":"quiet","name":"Hidden"}""")
        Files.writeString(dir.resolve("2.json"), """{"pid":2,"sessionId":"shown","name":"Shown"}""")
        val registry = SessionRegistry(dir, { SessionRoute.Unknown }, pidAlive = { true })
        val config = ConfigService(rig.paths)
        val wiring = SessionsWiring(registry, emptyMap(), config, ports, log)
        application {
            routing {
                ModsMount(ports, guard).register(this)
                SessionsMount(registry, wiring, emptyMap(), config, guard, ports, null).register(this)
            }
        }
        rig.runner.start(ModCallRows(registry, launches))
        try {
            rig.install(client, board(rig))
            App(client, guard, rig).test()
        } finally {
            rig.runner.stop()
        }
    }

    private class App(val client: HttpClient, val guard: ControlGuard, val rig: RunnerTestRig) {
        private val key = guard.console.get()

        suspend fun get(path: String) = client.get(path) { bearerAuth(key) }.answer()

        suspend fun post(path: String, json: String, token: String = key) = client.post("$BOARD/$path") {
            bearerAuth(token)
            setBody(json)
        }

        suspend fun render(slot: String, surface: String = "console", mod: String = "board") =
            client.post("/api/mods/$mod/render") {
                bearerAuth(key)
                setBody("""{"surface":"$surface","slot":$slot,"width":640,"theme":"dark","session":"quiet"}""")
            }

        suspend fun HttpResponse.answer(expected: HttpStatusCode = HttpStatusCode.OK): JsonObject {
            val text = bodyAsText()
            assertEquals(expected, status, text)
            return Json.parseToJsonElement(text).jsonObject
        }

        fun JsonObject.field(key: String) = getValue(key).jsonPrimitive.content
    }

    private fun board(rig: RunnerTestRig): Path {
        val source = rig.fixture("board", handler)
        Files.writeString(
            source.resolve(".splice-mod/mod.json"),
            """{"name":"board","description":"Board","version":"1.0.0","surfaces":["console"],
                "capabilities":["answer-tools","add-rows","draw-ui","run-commands"],
                "tools":["resolve","model"],"pages":[{"name":"queue","title":"Queue"}],
                "views":[{"uri":"ui://board/vote","name":"Vote"}],
                "commands":[{"name":"names","description":"List sessions"}]}""",
        )
        val tools = Files.createDirectory(source.resolve("tools"))
        for ((name, caller) in mapOf("resolve" to "app", "model" to "model")) {
            Files.writeString(tools.resolve("$name.json"), """{"type":"object"}""")
            Files.writeString(tools.resolve("$name.md"), "A tool for $caller")
            Files.writeString(tools.resolve("$name.meta.json"), """{"ui":{"visibility":["$caller"]}}""")
        }
        return source
    }

    private val handler = """
        export function register(on) {
          let closed = false;
          on("sessions.list", async ($, e, next) => {
            const rows = await next(e);
            if (closed || !e.allRows || e.surface !== "console") return rows;
            const action = {tool:"resolve",label:"Resolve",confirm:true,input:{name:"reason",label:"Why"}};
            const vote = {id:"board:vote",kind:"vote",mod:"board",parent:"shown",
                          title:"Vote",status:"waiting",actions:[action],labels:{ticket:"a".repeat(256)}};
            return [...rows, vote, {...vote,id:"board:child",parent:vote.id},
              {...vote,id:"board:lost",parent:"missing"}, {...vote,id:"other:x",mod:"other"},
              {...vote,id:"board:bad",mod:"other"}, {...vote,id:"board:"},
              {...vote,id:"board:loop",parent:"board:loop"},
              {...vote,id:"board:oversize",labels:{ticket:"é".repeat(129)}},
              {...vote,id:"board:uppercase",labels:{TICKET:"A"}},
              {...vote,id:"board:input",actions:[{...action,input:[action.input]}]},
              {...vote,id:"board:badstate",status:"running"}, {...vote,id:"board:badparent",parent:{}},
              {...vote,id:"board:fake",kind:"session"}, {...vote,id:"board:many",actions:Array(5).fill(action)},
              {...vote,id:"board:model",actions:[{...action,tool:"model"}]},
              {kind:"session",id:"fake",title:"Fake",status:"done"},
              {kind:"session",id:"shown",title:"Fake",status:"done"}];
          });
          on("command.run", {command:"names"}, async ($, e) =>
            ({text:e.args + ":" + (await $.sessions.list()).map(r => r.id).join(",")}));
          on("ui.render", async ($, e) =>
            ({html:"<p>Board</p>",title:[e.surface,e.slot.kind,e.theme,e.width,e.session ?? "none"].join(":")}));
          on("tool.call", {server:"board",tool:"resolve"}, async ($, e) => {
            closed = true;
            $.sessions.invalidate();
            const text = [e.server,e.caller,e.session ?? "none",e.arguments.reason].join(":");
            return {content:[{type:"text",text}]};
          });
        }
    """.trimIndent()
}
