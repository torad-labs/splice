package splice.app.control

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.expectSuccess
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.contentType
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.io.TempDir
import splice.core.GATEWAY_VERSION
import splice.core.auth.AuthDescription
import splice.core.auth.AuthProvider
import splice.core.head.Head
import splice.core.head.HeadHealth
import splice.core.head.HeldSaying
import splice.core.head.HeldSayings
import splice.core.version.ClientVersionTracker
import splice.diagnostics.logs.HeadLogSource
import splice.head.compact.CompactView
import splice.head.compact.HeadCompactSource
import splice.storage.config.ConfigService
import splice.storage.config.MgmtKey
import splice.storage.config.StatePaths
import splice.usage.quota.HeadUsageSource
import splice.usage.quota.UsageView
import java.nio.file.Path

private const val MILLIS_PER_SECOND = 1_000L
private const val SAID_SECONDS_AGO = 4L

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ClientVersionSurfaceTest {
    private val client = HttpClient(CIO) { expectSuccess = false }
    private var key = ""

    @AfterAll
    fun tearDown() = client.close()

    @Test
    fun `health stays aggregate while statusline warns once for its session`(@TempDir tempDir: Path) = runTest {
        val paths = StatePaths(baseOverride = tempDir.resolve("state"))
        val versions = ClientVersionTracker(testedVersion = "2.1.257")
        versions.observe("session-new", "claude-cli/2.1.258")
        versions.observe("session-equal", "claude-cli/2.1.257")
        val mgmt = MgmtKey(paths)
        key = mgmt.get()
        val server = controlServerFor(
            // the OS assigns the port at bind time; it is read back below, so nothing can take it first
            port = 0,
            heads = mapOf("test" to managedHead()),
            config = ConfigService(paths),
            runtime = ControlRuntime(clientVersions = versions),
            auth = ControlAuth(mgmtKey = mgmt, log = {}),
        )
        server.start() // routed and bound before it returns: Ktor's default SEQUENTIAL startup (V4-139)
        val port = server.listeningPort
        try {
            val expected =
                "Claude Code 2.1.258 is newer than the version splice $GATEWAY_VERSION was tested with (2.1.257)"
            assertEquals(expected, healthWarning(port))

            val first = statusline(port, "session-new")
            val second = statusline(port, "session-new")
            val equal = statusline(port, "session-equal")
            assertTrue(first.contains(expected), first)
            assertFalse(second.contains(expected), second)
            assertFalse(equal.contains("newer than"), equal)
            assertEquals(expected, healthWarning(port), "statusline must not consume the aggregate surface")
        } finally {
            server.stop()
        }
    }

    @Test
    fun `the status line of a session whose turn is held leads with what the turn says and how long ago`(
        @TempDir tempDir: Path,
    ) = runTest {
        val paths = StatePaths(baseOverride = tempDir.resolve("state"))
        val mgmt = MgmtKey(paths)
        key = mgmt.get()
        val saidAt = System.currentTimeMillis() - SAID_SECONDS_AGO * MILLIS_PER_SECOND
        val waits = HeldSaying("session-waits", "Reading the request", "cyan", saidAt)
        val server = controlServerFor(
            // the OS assigns the port at bind time; it is read back below, so nothing can take it first
            port = 0,
            heads = mapOf("test" to managedHead(listOf(waits))),
            config = ConfigService(paths),
            runtime = ControlRuntime(clientVersions = ClientVersionTracker(testedVersion = "2.1.257")),
            auth = ControlAuth(mgmtKey = mgmt, log = {}),
        )
        server.start()
        try {
            val waiting = statusline(server.listeningPort, "session-waits")
            val running = statusline(server.listeningPort, "session-runs")
            // the turn's message in its colour, then how long ago it came, ahead of the model's name
            val said = Regex("\u001B\\[36mReading the request\u001B\\[0m\u001B\\[2m · (\\d+)s ago")
            val age = checkNotNull(said.find(waiting)) { waiting }.groupValues[1].toLong()
            val sinceSaid = (System.currentTimeMillis() - saidAt) / MILLIS_PER_SECOND
            assertTrue(age in SAID_SECONDS_AGO..sinceSaid, "said $sinceSaid s ago, and the line reads: $waiting")
            assertTrue(waiting.indexOf("Reading the request") < waiting.indexOf("Model"), waiting)
            assertFalse(running.contains("Reading the request"), running)
        } finally {
            server.stop()
        }
    }

    private suspend fun healthWarning(port: Int): String? {
        val body = client.get("http://127.0.0.1:$port/health").bodyAsText()
        return Json.parseToJsonElement(body).jsonObject["clientVersionWarning"]?.jsonPrimitive?.content
    }

    private suspend fun statusline(port: Int, session: String): String =
        client.post("http://127.0.0.1:$port/statusline/test") {
            header("Authorization", "Bearer $key")
            contentType(ContentType.Application.Json)
            setBody("""{"session_id":"$session","model":{"id":"model","display_name":"Model"}}""")
        }.bodyAsText()

    private fun managedHead(held: List<HeldSaying> = emptyList()) = ManagedHead(
        head = object : Head {
            override val key: String = "test"
            override val label: String = "Test"
            override val port: Int = 0
            override suspend fun start() = Unit
            override suspend fun stop() = Unit
            override fun healthSnapshot() = HeadHealth(true, true, port, "test")
            override val heldSayings = HeldSayings { held }
        },
        auth = object : AuthProvider {
            override suspend fun credentials() = null
            override suspend fun describe() = AuthDescription(false, "test")
        },
        sources = HeadSources(
            usage = HeadUsageSource { UsageView(0L, 0, null) },
            compact = object : HeadCompactSource {
                override fun summary(tailN: Int) = CompactView(0, emptyMap(), emptyList())
            },
            logs = object : HeadLogSource {
                override fun tail(lines: Int) = ""
                override fun path() = "/tmp/client-version-surface.log"
            },
        ),
        usageWarning = UsageWarningSource { UsageWarning(warnPct = 80, warnTokens5h = 0) },
    )
}
