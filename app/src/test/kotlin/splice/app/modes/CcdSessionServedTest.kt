// The ccd_session mode's suggested-task routes as the console and a phone reach them: over HTTP on the real control
// server, behind its guard, with the daemon's store on disk.
package splice.app.modes

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.app.control.ControlAuth
import splice.app.control.controlServerFor
import splice.app.control.fixture
import splice.modes.api.ModeAnswer
import splice.modes.api.ModeCall
import splice.modes.api.ModeCaller
import splice.modes.api.ModeCatalogReader
import splice.modes.api.ModeSession
import splice.modeshost.DaemonModes
import splice.storage.config.ConfigService
import splice.storage.config.MgmtKey
import splice.storage.config.StatePaths
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path

class CcdSessionServedTest {
    @TempDir
    lateinit var state: Path

    @Test
    fun `a release from an owner whose lease ran out leaves the next owner's claim in place`() = served {
        val task = spawn("sess-a", "Fix the docs")
        val first = claim(task, "console")
        assertEquals(200, first.statusCode(), first.body())
        leaseRanOut("sess-a")
        val second = claim(task, "phone")
        assertEquals(200, second.statusCode(), second.body())

        val late = release(task, claimId(first))

        assertEquals(409, late.statusCode(), late.body())
        assertEquals("claim_not_held", error(late))
        assertEquals("in_flight", stateOf("sess-a", task))
        val third = claim(task, "tablet")
        assertEquals(409, third.statusCode(), "the phone still holds the task: ${third.body()}")
        assertEquals("in_flight", error(third))

        val own = release(task, claimId(second))
        assertEquals(200, own.statusCode(), own.body())
        assertEquals("pending", stateOf("sess-a", task))
        assertEquals(200, claim(task, "tablet").statusCode())
    }

    /** Runs [checks] against the real control server with the daemon's modes, on a port the OS picks. */
    private fun served(checks: ServedTasks.() -> Unit) {
        val paths = StatePaths(baseOverride = state.resolve("served"))
        val mgmt = MgmtKey(paths)
        val catalog = ModeCatalogReader(Thread.currentThread().contextClassLoader).read()
        val modes = DaemonModes(catalog, emptyMap(), listOf("acme"), state)
        val control = controlServerFor(0, emptyMap(), ConfigService(paths, envReader = { null }), ControlAuth(mgmt, {}))
        control.fixture.modes = modes
        runBlocking { control.start() }
        try {
            ServedTasks(control.listeningPort, mgmt.get(), modes, state).checks()
        } finally {
            control.stop()
        }
    }
}

/** The suggested-task routes on [port] with the management key [key], and the mode's store under [state]. */
private class ServedTasks(
    private val port: Int,
    private val key: String,
    private val modes: DaemonModes,
    private val state: Path,
) {
    private val http = HttpClient.newHttpClient()

    /** The model's `spawn_task` call in [session]; the id of the task it queued. */
    fun spawn(session: String, title: String): String {
        val input = buildJsonObject {
            put("title", title)
            put("tldr", "Summary for $title")
            put("prompt", "Prompt for $title")
        }
        val asked = ModeSession(session, null, "acme", "", ModeCaller.DOOR)
        val call = ModeCall("spawn_task", input, asked, modes.store("ccdsession"))
        val said = checkNotNull(modes.mode("ccdsession")).handler.answer(call) as ModeAnswer.Text
        return checkNotNull(Regex("task_[0-9a-f]{8}").find(said.text)) { said.text }.value
    }

    fun claim(task: String, surface: String): HttpResponse<String> =
        post("/api/suggested-tasks/$task/claim", buildJsonObject { put("surface", surface) })

    /** The `released` a surface sends when the session refused the task, naming the claim it took as [claim]. */
    fun release(task: String, claim: String): HttpResponse<String> = post(
        "/api/suggested-tasks/$task/resolve",
        buildJsonObject {
            put("outcome", "released")
            put("claim_id", claim)
        },
    )

    /** The claim a `claim` answer names; empty where it names none. */
    fun claimId(response: HttpResponse<String>): String =
        Json.parseToJsonElement(response.body()).jsonObject["claim_id"]?.jsonPrimitive?.content.orEmpty()

    fun error(response: HttpResponse<String>): String =
        Json.parseToJsonElement(response.body()).jsonObject.getValue("error").jsonPrimitive.content

    fun stateOf(session: String, task: String): String {
        val request = HttpRequest.newBuilder(URI("http://127.0.0.1:$port/api/suggested-tasks?session=$session"))
            .header("Authorization", "Bearer $key")
            .GET()
        val listed = http.send(request.build(), HttpResponse.BodyHandlers.ofString())
        return Json.parseToJsonElement(listed.body()).jsonObject.getValue("tasks").jsonArray.map { it.jsonObject }
            .single { it.getValue("task_id").jsonPrimitive.content == task }
            .getValue("state").jsonPrimitive.content
    }

    /** Makes every claim [session] holds one taken long ago, as when its lease ran out with nothing resolving it. */
    fun leaseRanOut(session: String) {
        val file = state.resolve("modes/ccdsession/$session.json")
        val kept = Files.readString(file)
        val aged = kept.replace(Regex(""""claimed_at":"[^"]*""""), """"claimed_at":"2020-01-01T00:00:00Z"""")
        check(aged != kept) { "no claim in $kept" }
        Files.writeString(file, aged)
    }

    private fun post(path: String, body: JsonObject): HttpResponse<String> {
        val request = HttpRequest.newBuilder(URI("http://127.0.0.1:$port$path"))
            .header("Content-Type", "application/json")
            .header("Authorization", "Bearer $key")
            .POST(HttpRequest.BodyPublishers.ofString(body.toString()))
        return http.send(request.build(), HttpResponse.BodyHandlers.ofString())
    }
}
