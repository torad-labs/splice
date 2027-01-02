package splice.app.mods

import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.util.LogSink
import splice.core.util.WallClock
import splice.launch.LaunchModSettings
import splice.launch.LaunchNotice
import splice.launch.ModsOff
import splice.mods.ModRuntimeState
import splice.mods.install.ModInstall
import splice.mods.install.ModRefusal
import splice.mods.run.ModCallRows
import splice.mods.run.ModEvent
import splice.mods.run.ModSurface
import splice.mods.sessions.ModLaunches
import splice.mods.testing.enqueue
import splice.mods.testing.hasListener
import splice.mods.testing.installBunPath
import splice.sessions.registry.RouteOfPid
import splice.sessions.registry.SessionRegistry
import splice.sessions.registry.SessionRoute
import splice.upstream.Waiter
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicLong

private const val BOARD = "board"
private const val ECHO = "command.run"
private const val TOOL = "tool.call"
private const val TOO_LARGE = 300_000
private const val BACKLOG_AGE_MS = 31_000L

class ModSurfaceTransportTest {
    @TempDir lateinit var root: Path

    @Test
    fun `an app action can release a waiting command and observer and refresh the view`() = testApplication {
        val rig = RunnerTestRig(root)
        application { routing { rig.mount.register(this) } }
        rig.runner.start()
        try {
            val before = rig.runner.revision
            rig.install(client, fixture(rig))
            val surface = rig.runner.surfaces().single()
            assertEquals(BOARD, surface.name)
            val declaration = surface.manifest.getValue("commands").jsonArray.single().jsonObject
            assertEquals(JsonPrimitive("echo"), declaration["name"])
            assertTrue(ECHO in surface.events)
            assertTrue(TOOL in surface.events)
            // A request handler is not an observer: only turn.start is offered to this mod.
            assertTrue(rig.runner.events.hasListener("turn.start"))
            assertFalse(rig.runner.events.hasListener(TOOL))
            val tool = surface.tools.single().jsonObject
            assertEquals(JsonPrimitive("finish"), tool["name"])
            assertEquals(JsonPrimitive("Finish it."), tool["description"])
            assertEquals(Json.parseToJsonElement("""{"type":"object"}"""), tool["inputSchema"])
            assertEquals(Json.parseToJsonElement("""{"ui":{"visibility":["app"]}}"""), tool["_meta"])
            val loaded = rig.runner.revision
            assertNotEquals(before, loaded)
            rig.runner.events.enqueue(ModEvent("turn.start", "s", JsonObject(emptyMap())))
            rig.eventually { rig.log(BOARD).takeIf { "observing" in it } }
            coroutineScope {
                val slow = async { command(surface, "hold") }
                rig.eventually { rig.log(BOARD).takeIf { "holding" in it } }
                assertEquals(JsonPrimitive("fast"), command(surface, "fast"))
                val result = surface.request(
                    "tool.call",
                    objectOf("""{"caller":"app","server":"board","tool":"finish","arguments":{}}"""),
                )
                val content = result.jsonObject.getValue("content").jsonArray.single().jsonObject
                assertEquals(JsonPrimitive("finished"), content["text"])
                assertEquals(JsonPrimitive("hold"), slow.await())
            }
            assertNotEquals(loaded, rig.runner.revision)
            val view = surface.request(
                "ui.render",
                objectOf(
                    """{"surface":"console","slot":{"kind":"view","uri":"ui://board/card"},""" +
                        """"width":320,"theme":"dark"}""",
                ),
            )
            assertEquals(JsonPrimitive("<b>Board</b>"), view.jsonObject["html"])
        } finally {
            rig.runner.stop()
        }
    }

    @Test
    fun `a nested listing returns only opted in sessions while the host retains its own rows`() = testApplication {
        val rig = RunnerTestRig(root)
        application { routing { rig.mount.register(this) } }
        val dir = Files.createDirectory(root.resolve("registrations"))
        val pid = ProcessHandle.current().pid()
        Files.writeString(dir.resolve("1.json"), """{"pid":$pid,"sessionId":"shown","name":"Shown"}""")
        Files.writeString(dir.resolve("2.json"), """{"pid":$pid,"sessionId":"quiet","waitingFor":"approval"}""")
        val launches = ModLaunches(rig.paths.modsDir, LogSink {}, rig.mods)
        launches.launched(LaunchNotice("owner", null, null, LaunchModSettings(modsOff = ModsOff(all = true))))
        launches.forTurn("quiet", "owner")
        val registry = SessionRegistry(dir, RouteOfPid { SessionRoute.Unknown })
        rig.runner.start(ModCallRows(registry, launches))
        try {
            rig.install(client, fixture(rig))
            val rows = rig.runner.hostRows().associate { it.jsonObject["id"] to it.jsonObject }
            assertEquals(setOf(JsonPrimitive("shown"), JsonPrimitive("quiet")), rows.keys)
            assertEquals(objectOf("""{"text":"approval"}"""), rows.getValue(JsonPrimitive("quiet"))["needs"])
            val result = rig.runner.surfaces().single().request(
                "sessions.list",
                objectOf("""{"surface":"console","allRows":true}"""),
            )
            assertEquals(
                listOf(JsonPrimitive("shown"), JsonPrimitive("board:task")),
                result.jsonArray.map { it.jsonObject["id"] },
            )
        } finally {
            rig.runner.stop()
        }
    }

    @Test
    fun `disabling interrupts pending work and a previous handle cannot act on a replacement`() = testApplication {
        val rig = RunnerTestRig(root)
        application { routing { rig.mount.register(this) } }
        rig.runner.start()
        try {
            rig.install(client, fixture(rig))
            val old = rig.runner.surfaces().single()
            val ready = rig.runner.revision
            coroutineScope {
                val interrupted = async { refusal(old, "hold") }
                rig.eventually { rig.log(BOARD).takeIf { "holding" in it } }
                rig.disable(client, BOARD)
                assertTrue(rig.runner.surfaces().isEmpty())
                assertNamed(interrupted.await(), ECHO)
            }
            val disabled = rig.runner.revision
            assertNotEquals(ready, disabled)
            rig.enable(client, BOARD)
            assertNotEquals(disabled, rig.runner.revision)
            assertNamed(refusal(old, "wrong process"), ECHO)
            val live = rig.runner.surfaces().single()
            val failure = refused(live, "fail")
            assertNamed(failure.message.orEmpty(), ECHO)
            assertTrue(failure.message.orEmpty().contains("not allowed"))
            assertEquals(ModRefusal.Kind.INPUT, failure.kind)
            assertTrue(refusal(live, "x".repeat(TOO_LARGE)).contains("limit"))
            assertEquals(JsonPrimitive("new"), command(live, "new"))
        } finally {
            rig.runner.stop()
        }
    }

    @Test
    fun `a crash withdraws the old surface even if the same installation restarts`() = testApplication {
        val rig = RunnerTestRig(root, retryWait = Waiter {})
        application { routing { rig.mount.register(this) } }
        rig.runner.start()
        try {
            rig.install(client, fixture(rig))
            val old = rig.runner.surfaces().single()
            val ready = rig.runner.revision
            assertNamed(refusal(old, "exit"), ECHO)
            val live = rig.eventually { rig.runner.surfaces().singleOrNull() }
            assertNotEquals(ready, rig.runner.revision)
            assertNamed(refusal(old, "stale"), ECHO)
            assertEquals(JsonPrimitive("again"), command(live, "again"))
        } finally {
            rig.runner.stop()
        }
    }

    @Test
    fun `cancelling a command and timing out another leave the mod usable`() = runTest {
        val rig = RunnerTestRig(root)
        rig.mods.install(ModInstall(fixture(rig), false, rig.mods.installBunPath()?.toString()))
        rig.runner.start()
        try {
            val live = withContext(Dispatchers.IO) { rig.eventually { rig.runner.surfaces().singleOrNull() } }
            val waiting = async(start = CoroutineStart.UNDISPATCHED) { command(live, "hold") }
            waiting.cancelAndJoin()
            assertNamed(refusal(live, "hold"), ECHO, "timed out")
            val echo = withContext(Dispatchers.IO) { command(live, "available") }
            assertEquals(JsonPrimitive("available"), echo)
        } finally {
            withContext(NonCancellable + Dispatchers.IO) { rig.runner.stop() }
        }
    }

    @Test
    fun `a blocked observer can still receive the action that releases it`() =
        testApplication {
            val skew = AtomicLong()
            val rig = RunnerTestRig(root, clock = WallClock { System.currentTimeMillis() + skew.get() })
            application { routing { rig.mount.register(this) } }
            rig.runner.start()
            try {
                rig.install(client, fixture(rig))
                rig.runner.events.enqueue(ModEvent("turn.start", "s", JsonObject(emptyMap())))
                rig.eventually { rig.log(BOARD).takeIf { "observing" in it } }
                rig.runner.events.enqueue(ModEvent("turn.start", "s", JsonObject(emptyMap())))
                skew.addAndGet(BACKLOG_AGE_MS)
                assertEquals(ModRuntimeState.STUCK, rig.runner.of(BOARD)?.state)
                val reply = rig.runner.surfaces().single().request(
                    TOOL,
                    objectOf("""{"caller":"app","server":"board","tool":"finish","arguments":{}}"""),
                )
                assertTrue("finished" in reply.toString())
                rig.eventually { rig.runner.of(BOARD)?.takeIf { it.state == ModRuntimeState.RUNNING } }
            } finally {
                rig.runner.stop()
            }
        }

    private suspend fun command(surface: ModSurface, input: String) = surface.request(
        ECHO,
        buildJsonObject {
            put("command", "echo")
            put("args", input)
        },
    ).jsonObject.getValue("text")

    private suspend fun refusal(surface: ModSurface, input: String): String = refused(surface, input).message.orEmpty()

    private suspend fun refused(surface: ModSurface, input: String): ModRefusal = try {
        error("Unexpected success: ${command(surface, input)}")
    } catch (refused: ModRefusal) {
        refused
    }

    private fun assertNamed(message: String, request: String, vararg more: String) {
        assertTrue(message.contains("Mod $BOARD"), message)
        assertTrue(message.contains(request), message)
        more.forEach { assertTrue(message.contains(it), message) }
    }

    private fun objectOf(text: String): JsonObject = Json.parseToJsonElement(text).jsonObject

    private fun fixture(rig: RunnerTestRig): Path {
        val source = rig.fixture(
            BOARD,
            """
            export function register(on) {
              let release;
              const waiting = new Promise(resolve => { release = resolve; });
              on("turn.start", async $ => { $.log("observing"); await waiting; });
              on("command.run", { command: "echo" }, async ($, e) => {
                if (e.args === "hold") { $.log("holding"); await waiting; }
                if (e.args === "fail") throw Error("not allowed");
                if (e.args === "exit") process.exit(7);
                return { text: e.args };
              });
              on("tool.call", { server: "board", tool: "finish" }, async $ => {
                $.sessions.invalidate();
                release();
                return { content: [{ type: "text", text: "finished" }] };
              });
              on("sessions.list", async ($, e, next) => [
                ...await next(e), { id:"board:task", kind:"task", mod:"board", title:"Card", status:"done" }
              ]);
            }
            """.trimIndent(),
        )
        Files.writeString(
            source.resolve(".splice-mod/mod.json"),
            """
            {"name":"board","version":"1.0.0","description":"Task board","tools":["finish"],
             "capabilities":["watch-sessions","watch-turns","answer-tools","add-rows","draw-ui","run-commands"],
             "views":[{"name":"Card","uri":"ui://board/card","file":"card.html"}],
             "commands":[{"name":"echo","description":"Echo text."}]}
            """.trimIndent(),
        )
        Files.writeString(source.resolve("card.html"), "<b>Board</b>")
        val tools = Files.createDirectory(source.resolve("tools"))
        Files.writeString(tools.resolve("finish.json"), """{"type":"object"}""")
        Files.writeString(tools.resolve("finish.md"), "Finish it.")
        Files.writeString(tools.resolve("finish.meta.json"), """{"ui":{"visibility":["app"]}}""")
        return source
    }
}
