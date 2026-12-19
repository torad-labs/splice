package splice.app.control

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.io.TempDir
import splice.storage.config.ConfigService
import splice.storage.config.MgmtKey
import splice.storage.config.StatePaths
import java.nio.file.Path

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class AccountsAvailabilityRouteTest {
    private val client = HttpClient(CIO) { expectSuccess = false }
    private lateinit var control: ControlServer
    private lateinit var mgmtKey: String
    private val url: String get() = "http://127.0.0.1:${control.listeningPort}/api/accounts/availability"

    @BeforeAll
    fun setUp(@TempDir tmp: Path) {
        val paths = StatePaths(baseOverride = tmp.resolve("state"))
        val mgmt = MgmtKey(paths, log = {})
        mgmtKey = mgmt.get()
        control = controlServerFor(
            port = 0,
            heads = emptyMap(),
            config = ConfigService(paths),
            auth = ControlAuth(mgmtKey = mgmt, log = {}),
        )
        runBlocking { control.start() }
    }

    @AfterAll
    fun tearDown() {
        control.stop()
        client.close()
    }

    @Test
    fun `availability needs the management key and is unavailable until the gateway has a lineup`() = runBlocking {
        assertEquals(HttpStatusCode.Unauthorized, client.get(url).status)

        val early = client.get(url) { header("Authorization", "Bearer $mgmtKey") }
        assertEquals(HttpStatusCode.ServiceUnavailable, early.status)
        val body = Json.parseToJsonElement(early.bodyAsText()).jsonObject
        assertEquals(setOf("error"), body.keys)
        assertFalse("providers" in body)
    }
}
