// NEW: Jan 2, 2027. The capability wall as a person meets it: a mod that uses something it was not granted runs without
// that one thing, its row offers the grant, and only the person's yes opens it. A mod from before the wall keeps all it
// had and is asked nothing.
package splice.app.mods

import io.ktor.client.HttpClient
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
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
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.app.control.ControlAuth
import splice.app.control.FixturePorts
import splice.core.util.LogSink
import splice.storage.config.MgmtKey
import java.nio.file.Files
import java.nio.file.Path

class ModWallTest {
    @TempDir lateinit var root: Path

    @Test
    fun `a mod has a hook it did not declare only after a yes, and the rest of it works meanwhile`() = testApplication {
        val rig = ModEventsTestRig(root)
        application { routing { rig.runner.mount.register(this) } }
        rig.runner.runner.start()
        try {
            rig.install(client, "recorder", capabilities = listOf("watch-sessions"))
            val before = rig.runner.rows(client).single()
            val offer = offers(before).single()
            assertEquals("watch-turns", offer.text("capability"))
            assertEquals("splice mod enable recorder --grant watch-turns", offer.text("command"))
            assertTrue("turn.complete" in offer.text("text"), offer.text("text"))
            assertTrue(offer.text("command") in rig.runner.log("recorder"))

            rig.complete("first", rig.launch())
            rig.through("recorder", "session.start", "first")
            val after = grant(client, rig.runner, "recorder", "watch-turns")
            assertEquals(emptyList<JsonObject>(), offers(after))
            assertEquals(before["pid"], after["pid"], "the process that runs now has the hook")

            rig.complete("second", rig.launch())
            val got = rig.through("recorder", "turn.complete", "second")
            assertEquals(listOf("session.start"), got.filter { it.session == "first" }.map { it.name })
            assertEquals(
                listOf("session.start", "turn.start", "turn.complete"),
                got.filter { it.session == "second" }.map { it.name },
            )
        } finally {
            rig.runner.runner.stop()
        }
    }

    @Test
    fun `a command a mod may not answer yet is withheld while the one beside it answers`() = testApplication {
        val rig = RunnerTestRig(root)
        val ports = FixturePorts().apply {
            mods = rig.mods
            modRunner = rig.runner
        }
        val guard = ControlAuth(MgmtKey(rig.paths, LogSink {}), LogSink {}).guard()
        application { routing { ModsMount(ports, guard).register(this) } }
        rig.runner.start()
        try {
            val source = rig.fixture(
                "board",
                """export function register(on) {
                    on("command.run", async () => ({ text: "ran" }));
                    on("ui.render", async () => ({ title: "Queue", html: "<p>open</p>" }));
                }""",
                listOf("draw-ui"),
            )
            val manifest = source.resolve(".splice-mod/mod.json")
            val words = """"pages":[{"name":"queue","title":"Queue"}],"commands":[{"name":"go","description":"Go."}]}"""
            Files.writeString(manifest, Files.readString(manifest).trim().removeSuffix("}") + "," + words)
            rig.install(client, source)
            val page = """{"surface":"console","slot":{"kind":"page","page":"queue"},"width":640,"theme":"dark"}"""
            val command = """{"command":"go","args":""}"""
            val (refused, why) = ask(client, rig, "command", command)
            assertEquals(HttpStatusCode.BadRequest, refused, why)
            assertTrue("splice mod list" in why, why)
            val (drawn, html) = ask(client, rig, "render", page)
            assertEquals(HttpStatusCode.OK, drawn, html)
            grant(client, rig, "board", "run-commands")
            val (status, said) = ask(client, rig, "command", command)
            assertEquals(HttpStatusCode.OK, status, said)
            assertTrue("ran" in said, said)
        } finally {
            rig.runner.stop()
        }
    }

    @Test
    fun `a mod from before the wall keeps every event and is asked nothing`() = testApplication {
        val older = ModEventsTestRig(root)
        application { routing { older.runner.mount.register(this) } }
        older.runner.runner.start()
        older.install(client, "recorder", capabilities = emptyList())
        older.runner.runner.stop()
        // What an older Splice left: its roster and the mod's store, and no grants.
        Files.delete(root.resolve("state/mods/grants.json"))
        afterUpgrade()
    }

    private fun afterUpgrade() = testApplication {
        val rig = ModEventsTestRig(root)
        application { routing { rig.runner.mount.register(this) } }
        rig.runner.runner.start()
        try {
            val row = rig.runner.eventually {
                rig.runner.rows(client).single().takeIf { it.text("state") == "running" }
            }
            assertEquals(emptyList<JsonObject>(), offers(row))
            rig.complete("work", rig.launch())
            val got = rig.through("recorder", "turn.complete", "work")
            assertEquals(listOf("session.start", "turn.start", "turn.complete"), got.map { it.name })
        } finally {
            rig.runner.runner.stop()
        }
    }

    private fun offers(row: JsonObject) = row.getValue("missing").jsonArray.map { it.jsonObject }

    private fun JsonObject.text(key: String): String = getValue(key).jsonPrimitive.content

    private suspend fun grant(client: HttpClient, rig: RunnerTestRig, mod: String, capability: String): JsonObject {
        val answer = client.put("/api/mods/$mod") {
            bearerAuth(MgmtKey(rig.paths, LogSink {}).get())
            setBody("""{"enabled":true,"grant":["$capability"]}""")
        }
        assertEquals(HttpStatusCode.OK, answer.status, answer.bodyAsText())
        return Json.parseToJsonElement(answer.bodyAsText()).jsonObject
    }

    private suspend fun ask(
        client: HttpClient,
        rig: RunnerTestRig,
        what: String,
        body: String,
    ): Pair<HttpStatusCode, String> {
        val answer = client.post("/api/mods/board/$what") {
            bearerAuth(MgmtKey(rig.paths, LogSink {}).get())
            setBody(body)
        }
        return answer.status to answer.bodyAsText()
    }
}
