package splice.app.desktop

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.app.Daemon
import splice.core.testing.TestPorts
import splice.head.awaitListening
import splice.storage.config.MgmtKey
import splice.storage.config.StatePaths
import splice.topology.TopologyLoader
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

class LiveResumeDaemonTest {
    @TempDir
    lateinit var root: Path

    @Test
    fun `a cross-head resume moves foreign rows onto the new launch model and leaves them alone without a model`() =
        runBlocking {
            ResumeRig(root).use { rig ->
                rig.start()
                rig.awaitLaunch(OLD_MODEL)
                val transcript = rig.transcript()
                rig.publish(listOf(FILTERED_MODEL, NEW_MODEL))
                rig.awaitLaunch(NEW_MODEL)

                assertEquals(200, rig.resume(transcript).status.value)
                assertEquals(NEW_MODEL, modelOf(Files.readString(transcript)))

                val written = Files.readString(transcript)
                rig.publish(emptyList())
                rig.awaitLaunch(null)
                assertEquals(200, rig.resume(transcript).status.value)
                assertEquals(written, Files.readString(transcript))
                assertTrue(rig.log.any { "no live published model is available for pinned_model" in it })
            }
        }

    @Test
    fun `playground without an explicit model calls the current launch model and refuses when none is published`() =
        runBlocking {
            ResumeRig(root).use { rig ->
                rig.start()
                rig.awaitLaunch(OLD_MODEL)
                rig.publish(listOf(FILTERED_MODEL, NEW_MODEL))
                rig.awaitLaunch(NEW_MODEL)

                val response = rig.playground()
                val body = response.bodyAsText()
                assertEquals(200, response.status.value, body)
                assertEquals(NEW_MODEL, modelOf(rig.upstream.turns.last().body, wrapped = false))

                val explicit = rig.playground(model = "named-by-user")
                assertEquals(200, explicit.status.value, explicit.bodyAsText())
                assertEquals("named-by-user", modelOf(rig.upstream.turns.last().body, wrapped = false))

                rig.publish(emptyList())
                rig.awaitLaunch(null)
                val unavailable = rig.playground().bodyAsText()
                assertTrue("no live published model is available for pinned_model" in unavailable, unavailable)
            }
        }

    @Test
    fun `the speed hook before a first turn checks the latest published ChatGPT model`() = runBlocking {
        ResumeRig(root, Format.RESPONSES).use { rig ->
            rig.start()
            rig.awaitLaunch(OLD_MODEL)
            rig.publish(listOf(NEW_MODEL))
            rig.awaitLaunch(NEW_MODEL)

            val speed = rig.speed()
            assertEquals(200, speed.status.value)
            val reason = speed.bodyAsText()
            assertTrue("$NEW_MODEL does not offer" in reason, reason)
            val door = rig.speed(target = "door", prompt = "/ultrafast on")
            assertEquals(200, door.status.value)
            val doorReason = door.bodyAsText()
            assertTrue("$NEW_MODEL does not offer" in doorReason, doorReason)

            rig.publish(emptyList())
            rig.awaitLaunch(null)
            val unavailable = rig.speed().bodyAsText()
            assertTrue("no live published model is available for pinned_model" in unavailable, unavailable)
        }
    }

    @Test
    fun `a remote launch refuses when its first published model disappears`() = runBlocking {
        ResumeRig(root, serverLaunch = true).use { rig ->
            rig.start()
            val key = rig.serverKey()
            rig.awaitLaunch(OLD_MODEL)
            val started = rig.serverLaunch(key, "?models=$OLD_MODEL")
            val payload = started.bodyAsText()
            assertEquals(200, started.status.value, payload)
            val models = Json.parseToJsonElement(payload).jsonObject.getValue("models").jsonObject
            assertEquals(OLD_MODEL, models.getValue("pinned").jsonPrimitive.content)

            rig.publish(listOf(FILTERED_MODEL))
            rig.awaitLaunch(null)
            for (query in listOf("", "?models=$OLD_MODEL")) {
                val refused = rig.serverLaunch(key, query)
                val error = refused.bodyAsText()
                assertEquals(404, refused.status.value, error)
                assertTrue("launches nothing" in error, error)
            }
        }
    }

    private fun modelOf(row: String, wrapped: Boolean = true): String {
        val fields = Json.parseToJsonElement(row).jsonObject
        val model = if (wrapped) fields.getValue("message").jsonObject else fields
        return model.getValue("model").jsonPrimitive.content
    }
}

private class ResumeRig(
    root: Path,
    private val format: Format = Format.CHAT,
    serverLaunch: Boolean = false,
) : AutoCloseable {
    val upstream = FormatProvider(format, OLD_MODEL, "answer")
    val log = CopyOnWriteArrayList<String>()
    private val client = HttpClient(CIO)
    private val control = TestPorts.reserve()
    private val port = TestPorts.reserve()
    private val serverPort = if (serverLaunch) TestPorts.reserve() else null
    private val config = root.resolve("calling-head")
    private val state = StatePaths(baseOverride = root.resolve("state"))
    private val key = MgmtKey(state).get()
    private val auth = root.resolve("auth.json")
    private var logins = 0
    private val daemon = Daemon(
        topology = TopologyLoader.parse(toml()),
        statePaths = state,
        log = { log += it },
    )

    suspend fun start() {
        daemon.start()
        awaitListening(control, port)
        serverPort?.let { awaitListening(it) }
    }

    /** The provider lists [models] from now on, to a login that just changed: the daemon asks for that login's list
     *  within two seconds. The timer that follows a live roster asks every ten; GatewayNoHeadsDaemonTest covers it. */
    fun publish(models: List<String>) {
        upstream.roster = models
        logins += 1
        Files.writeString(auth, login())
    }

    private fun login(): String = if (format == Format.CHAT) {
        """{"api_key":"fixture-box-$logins"}"""
    } else {
        """{"tokens":{"access_token":"fixture-box-$logins","account_id":"fixture"}}"""
    }

    suspend fun awaitLaunch(model: String?) {
        val observed = withTimeoutOrNull(25.seconds) {
            var pinned = pinned()
            while (pinned != model.orEmpty()) {
                delay(200.milliseconds)
                pinned = pinned()
            }
            true
        }
        assertTrue(observed == true, "waiting for $model, found ${pinned()}; ${log.takeLast(8)}")
        if (model == null) {
            val reply = post("launch/box")
            assertEquals(503, reply.status.value, reply.bodyAsText())
            assertTrue("no live published model" in reply.bodyAsText())
        }
    }

    private suspend fun pinned(): String {
        val reply = client.get("http://127.0.0.1:$control/api/models") { header("Authorization", "Bearer $key") }
        val body = reply.bodyAsText()
        assertEquals(200, reply.status.value, body)
        val heads = Json.parseToJsonElement(body).jsonObject.getValue("heads").jsonArray
        val head = heads.single { it.jsonObject.getValue("head").jsonPrimitive.content == "box" }
        return head.jsonObject.getValue("pinned_model").jsonPrimitive.content
    }

    fun transcript(): Path {
        val project = Files.createDirectories(config.resolve("projects/shared-project"))
        return Files.writeString(
            project.resolve("$SESSION.jsonl"),
            """{"type":"assistant","sessionId":"$SESSION","message":{"model":"foreign-model","content":[]}}""" + "\n",
        )
    }

    suspend fun resume(file: Path): HttpResponse = post(
        "hooks/resume/box",
        buildJsonObject {
            put("session_id", SESSION)
            put("transcript_path", file.toString())
            put("source", "resume")
        }.toString(),
    )

    suspend fun playground(model: String? = null): HttpResponse = post(
        "api/playground",
        buildJsonObject {
            put("head", "box")
            put("prompt", "test")
            model?.let { put("model", it) }
        }.toString(),
    )

    suspend fun speed(target: String = "box", prompt: String = "/fast on"): HttpResponse =
        post("hooks/speed/$target", """{"session_id":"$SESSION","prompt":"$prompt"}""")

    suspend fun serverKey(): String {
        val reply = post("api/server/keys", """{"person":"guest@example.com"}""")
        assertEquals(201, reply.status.value)
        return Json.parseToJsonElement(reply.bodyAsText()).jsonObject.getValue("key").jsonPrimitive.content
    }

    suspend fun serverLaunch(key: String, query: String): HttpResponse =
        client.get("http://127.0.0.1:${checkNotNull(serverPort)}/claude-box/launch$query") {
            header("Authorization", "Bearer $key")
        }

    private suspend fun post(path: String, body: String = ""): HttpResponse =
        client.post("http://127.0.0.1:$control/$path") {
            header("Authorization", "Bearer $key")
            setBody(body)
        }

    private fun toml(): String {
        val chat = format == Format.CHAT
        val kind = if (chat) "api-key" else "chatgpt-oauth"
        Files.writeString(auth, login())
        val dialect = if (chat) "openai-chat" else "openai-responses"
        val server = serverPort?.let {
            "\n[server]\nlisten = '127.0.0.1:$it'\ncommands = ['claude-box']\n"
        }.orEmpty()
        return """
            [daemon]
            control_port = $control

            [providers.box]
            dialect = "$dialect"
            base_url = "${upstream.baseUrl}"
            auth = { kind = "$kind", file = '$auth' }
            local = $chat
            discovery = { local = true, exclude = ["$FILTERED_MODEL"] }
            pinned_model = "@first"

            [heads.box]
            provider = "box"
            port = $port
            discovery_prefix = "claude-box--"
            pinned_model = "@first"
            claude = { command = "claude-box", config_dir = '$config' }
        """.trimIndent() + server
    }

    override fun close() {
        runBlocking { daemon.stop() }
        client.close()
        upstream.stop()
    }
}

private const val SESSION = "2a3b4c5d-0000-4000-8000-000000000001"
private const val OLD_MODEL = "model-before-swap"
private const val NEW_MODEL = "model-after-swap"
private const val FILTERED_MODEL = "model-filtered-out"
