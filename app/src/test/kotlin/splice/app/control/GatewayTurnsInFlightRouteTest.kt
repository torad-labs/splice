// 0.7.0: a splice.toml with only [providers.*] runs every turn through the gateway, and `splice upgrade` and
// `splice restart --wait` learn what is in flight from /api/heads. With no head it listed nothing, so an upgrade read
// zero turns and restarted over a running one. The gateway's provider routes now ride beside the heads, and the
// compaction hold a restart asks for takes a provider key.
package splice.app.control

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.io.TempDir
import splice.core.head.GateHealth
import splice.core.head.GatePhase
import splice.core.head.GateSlot
import splice.core.head.TurnRouteLifetime
import splice.storage.config.ConfigService
import splice.storage.config.MgmtKey
import splice.storage.config.StatePaths
import java.nio.file.Path

/** A provider route the gateway serves, running one compaction, on a provider that stops whole at a restart. */
private class CompactingRoute(override val key: String) : TurnRouteLifetime {
    override val handsOver: Boolean = false

    override fun gate(): GateHealth = GateHealth(
        inflight = 1,
        live = listOf(GateSlot("s1 grok-4", compact = true, phase = GatePhase.STREAMING, ageMs = 4_000, idleMs = 10)),
    )

    override suspend fun stop() = Unit
}

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class GatewayTurnsInFlightRouteTest {
    private val client = HttpClient(CIO)
    private val json = Json { ignoreUnknownKeys = true }

    @AfterAll
    fun closeClient() = client.close()

    @Test
    fun `with no head, the heads route lists the gateway's turn in flight under its provider`(
        @TempDir tmp: Path,
    ) = runTest {
        val paths = StatePaths(baseOverride = tmp.resolve("state"))
        val mgmt = MgmtKey(paths)
        val server = controlServerFor(0, emptyMap(), ConfigService(paths), ControlAuth(mgmtKey = mgmt, log = {}))
        server.fixture.lifecycle.gatewayRoutes = GatewayRoutes { listOf(CompactingRoute("grok")) }
        server.start()
        val port = server.listeningPort
        try {
            val body = json.parseToJsonElement(
                client.get("http://127.0.0.1:$port/api/heads") {
                    header("Authorization", "Bearer ${mgmt.get()}")
                }.bodyAsText(),
            ).jsonObject
            assertTrue(body.getValue("heads").jsonArray.isEmpty(), body.toString())
            val grok = body.getValue("providers").jsonArray.single().jsonObject
            assertEquals("grok", grok.getValue("key").jsonPrimitive.content)
            assertEquals(false, grok.getValue("hands_over").jsonPrimitive.boolean)
            val gate = grok.getValue("gate").jsonObject
            assertEquals(1, gate.getValue("inflight").jsonPrimitive.int)
            val slot = gate.getValue("live").jsonArray.single().jsonObject
            assertEquals(true, slot.getValue("compact").jsonPrimitive.boolean)

            // The hold a restart asks for before it reads the compactions names the provider, never a head.
            val held = client.post("http://127.0.0.1:$port/api/daemon/compactions/hold?ms=1000&heads=grok") {
                header("Authorization", "Bearer ${mgmt.get()}")
            }
            assertEquals(HttpStatusCode.OK, held.status, held.bodyAsText())
            val names = json.parseToJsonElement(held.bodyAsText()).jsonObject.getValue("heads").jsonArray
            assertEquals(listOf("grok"), names.map { it.jsonPrimitive.content })
        } finally {
            server.stop()
        }
    }
}
