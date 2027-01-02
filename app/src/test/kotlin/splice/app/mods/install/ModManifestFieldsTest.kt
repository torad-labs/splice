// NEW: Jan 2, 2027. The manifest's `hooks`, tool objects and `config`, asked of the management route: the contract's own
// example mod installs and is listed as it was written, a mod written before those fields is listed as it was, and every
// wrong value is named in one answer.
package splice.app.mods.install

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
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.app.control.ControlAuth
import splice.app.control.FixturePorts
import splice.app.mods.ModsMount
import splice.core.util.LogSink
import splice.mods.install.InstalledMods
import splice.storage.config.MgmtKey
import splice.storage.config.StatePaths
import java.nio.file.Files
import java.nio.file.Path

private const val MANIFEST = ".splice-mod/mod.json"

class ModManifestFieldsTest {
    @TempDir
    lateinit var root: Path

    private val key by lazy { MgmtKey(paths, LogSink {}) }
    private val paths by lazy {
        StatePaths(
            baseOverride = root.resolve("state"),
            envReader = { name -> root.toString().takeIf { name == "HOME" } },
        )
    }
    private val mount by lazy {
        ModsMount(FixturePorts().apply { mods = InstalledMods(paths) }, ControlAuth(key, LogSink {}).guard())
    }

    @Test
    fun `the contract's example with every field is listed as it was written`() = testApplication {
        application { routing { mount.register(this) } }
        val support = listOf("../mods", "mods").map { Path.of(it, "contract/examples/support") }.first(Files::exists)
        val installed = install(client, support)
        assertEquals(HttpStatusCode.Created, installed.status, installed.bodyAsText())
        assertListed(client, Json.parseToJsonElement(Files.readString(support.resolve(MANIFEST))).jsonObject)
    }

    @Test
    fun `a mod written before these fields is listed as it was`() = testApplication {
        application { routing { mount.register(this) } }
        val older = """{"name":"older","version":"0.9.0","description":"Before.","tools":["note"]}"""
        val installed = install(client, folder("older", older, "note"))
        assertEquals(HttpStatusCode.Created, installed.status, installed.bodyAsText())
        assertListed(client, Json.parseToJsonElement(older).jsonObject)
    }

    @Test
    fun `every wrong setting is named in one answer`() = testApplication {
        application { routing { mount.register(this) } }
        val wrong = """
            {"name":"wrong","version":"1.0.0","description":"Wrong.",
             "hooks":{"turn.begin":{},"turn.start":{"timeout_s":0,"on_failure":"maybe","order":1.5,"retry":1}},
             "tools":[7,{"name":"note","flow":"pause"},
              {"name":"ask","answered_by":"splice","timeout_s":"soon","keep_warm":{"max":0},
               "worker":{"kind":"http","url":"${'$'}{config.nowhere}/ask","auth":"a-real-key"}}],
             "config":{"Key":{"type":"string"},"token":{"type":"secret","default":"x"},"size":{"type":"number","default":"9"},
              "bare":{}}}
        """.trimIndent()
        val refused = install(client, folder("wrong", wrong, "note", "ask"))
        assertEquals(HttpStatusCode.BadRequest, refused.status)
        val said = refused.bodyAsText()
        val problems = listOf(
            "hooks has turn.begin, which is none of",
            "hooks's turn.start's timeout_s is not a whole number of at least 1",
            "hooks's turn.start's on_failure is not open or closed",
            "hooks's turn.start's order is not a whole number",
            "hooks's turn.start has a key retry it does not take",
            "tools entry 1 is neither a tool's name nor an object",
            "tools entry 2 sets flow, which needs",
            "tools entry 3's timeout_s is not a whole number of at least 1",
            "tools entry 3's keep_warm's max is not a whole number of at least 1",
            "tools entry 3's worker names the setting nowhere, which config does not list",
            "tools entry 3's worker's auth is not",
            "config's Key is not named with",
            "config's token is a secret, so it takes no default",
            "config's size's default is not a number",
            "config's bare has no type",
        )
        problems.forEach { assertTrue(said.contains(it), "$it\n$said") }
        assertTrue("a-real-key" !in said, "a finding never repeats a value")
    }

    private suspend fun assertListed(client: HttpClient, manifest: JsonObject) {
        val listed = client.get("/api/mods") { bearerAuth(key.get()) }.bodyAsText()
        val row = Json.parseToJsonElement(listed).jsonObject.getValue("mods").jsonArray.single().jsonObject
        assertEquals(manifest, JsonObject(row.filterKeys(manifest::containsKey)))
    }

    private suspend fun install(client: HttpClient, source: Path): HttpResponse = client.post("/api/mods") {
        bearerAuth(key.get())
        setBody(buildJsonObject { put("source", source.toRealPath().toString()) }.toString())
    }

    private fun folder(name: String, manifest: String, vararg tools: String): Path {
        val source = Files.createDirectories(root.resolve(name))
        Files.createDirectories(source.resolve("tools"))
        Files.createDirectories(source.resolve(".splice-mod"))
        Files.writeString(source.resolve(MANIFEST), manifest)
        for (tool in tools) {
            Files.writeString(source.resolve("tools/$tool.json"), """{"type":"object"}""")
            Files.writeString(source.resolve("tools/$tool.md"), "Does a thing.")
        }
        return source
    }
}
