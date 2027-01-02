// NEW: Jan 2, 2027. The doctor names what a running mod was not granted, with the command that grants it, in the words
// the mod catalog has.
package splice.app.control.api.diagnostics

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.app.DoctorWiring
import splice.app.control.ControlAuth
import splice.app.control.controlServerFor
import splice.app.control.fixture
import splice.core.util.EnvReader
import splice.diagnostics.doctor.DoctorReport
import splice.mods.ModLoadFacts
import splice.mods.ModRuntime
import splice.mods.ModRuntimeState
import splice.mods.ModRuntimeStatus
import splice.mods.install.InstalledMods
import splice.mods.install.ModInstall
import splice.storage.config.ConfigService
import splice.storage.config.MgmtKey
import splice.storage.config.StatePaths
import java.nio.file.Files
import java.nio.file.Path

private const val ROW = "mods/mod:board:watch-turns"

class DoctorModGrantTest {
    @Test
    fun `the doctor offers the capability a mod lacks until it is granted`(@TempDir root: Path) = runBlocking<Unit> {
        val paths = StatePaths(baseOverride = root.resolve("state"))
        val mgmt = MgmtKey(paths)
        val mods = InstalledMods(paths).apply { runtime = Watching() }
        mods.install(ModInstall(folder(root), linked = false, bunPath = null))
        val server = controlServerFor(0, emptyMap(), ConfigService(paths), ControlAuth(mgmtKey = mgmt, log = {}))
        val env = EnvReader(mapOf("HOME" to root.toString(), "SPLICE_STATE_DIR" to "$root/state")::get)
        val doctor = DoctorWiring.command()
        server.fixture.mods = mods
        server.fixture.doctor = DoctorReport { answers -> doctor.reportJson(env, answers) }
        server.start()
        val client = HttpClient(CIO)
        try {
            suspend fun rows(): List<JsonObject> {
                val url = "http://127.0.0.1:${server.listeningPort}/api/doctor"
                val report = client.get(url) { bearerAuth(mgmt.get()) }
                return Json.parseToJsonElement(report.bodyAsText()).jsonObject.getValue("checks").jsonArray
                    .map { it.jsonObject }.filter { it.text("id") == ROW }
            }
            val row = rows().single()
            assertEquals("warn", row.text("status"))
            assertEquals("splice mod enable board --grant watch-turns", row.text("fix"))
            assertTrue("turn.start" in row.text("detail"), row.toString())
            mods.grant("board", setOf("watch-turns"))
            assertEquals(emptyList<JsonObject>(), rows())
        } finally {
            client.close()
            server.stop()
        }
    }

    private fun JsonObject.text(key: String): String = getValue(key).jsonPrimitive.content

    private fun folder(root: Path): Path {
        val source = Files.createDirectory(root.resolve("board"))
        Files.writeString(
            Files.createDirectory(source.resolve(".splice-mod")).resolve("mod.json"),
            """{"name":"board","version":"1.0.0","description":"Board","capabilities":["watch-sessions"]}""",
        )
        return source
    }

    /** A mod that loaded with a handler for turn.start. */
    private class Watching : ModRuntimeStatus {
        private val facts = ModLoadFacts(
            notice = "",
            served = setOf("turn.start"),
            refused = emptyList(),
            declaredNotServed = emptyList(),
            bunVersion = null,
            uses = mapOf("watch-turns" to listOf("turn.start")),
        )

        override fun of(name: String) = ModRuntime(ModRuntimeState.RUNNING, loaded = facts)
        override fun changed(name: String) = Unit
    }
}
