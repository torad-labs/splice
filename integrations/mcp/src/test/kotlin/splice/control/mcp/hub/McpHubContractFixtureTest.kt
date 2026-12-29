package splice.control.mcp.hub

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.control.mcp.JsonRpcCodec
import splice.control.mcp.compact.UPSTREAM_SESSION_HEADER
import java.nio.file.Files
import java.nio.file.Path

class McpHubContractFixtureTest {
    @TempDir
    lateinit var directory: Path

    private val codec = JsonRpcCodec()

    @Test
    fun `JVM hub storage and field names match the shared contract, whose paths and headers stay fixed`() {
        val contract = loadContract()
        val files = contract.getValue("files").jsonObject
        val fields = contract.getValue("front_state_fields").jsonObject
        val drainRoutes = contract.getValue("drain_routes").jsonObject
        val daemonRoutes = contract.getValue("daemon_routes").jsonObject
        val headers = contract.getValue("headers").jsonObject

        assertEquals(files.getValue("hub_dir").jsonPrimitive.content, HubStorage.DIRECTORY)
        assertEquals(files.getValue("front_state").jsonPrimitive.content, HubStorage.FRONT_STATE)
        assertEquals(files.getValue("listings_dir").jsonPrimitive.content, HubStorage.LISTINGS)
        assertEquals(headers.getValue("mcp_session_id").jsonPrimitive.content, UPSTREAM_SESSION_HEADER)
        assertEquals("authorization", headers.getValue("authorization").jsonPrimitive.content)
        assertEquals("X-Splice-Launch", headers.getValue("splice_launch").jsonPrimitive.content)

        assertRoutePaths(drainRoutes, daemonRoutes)
        assertFieldNames(fields)
    }

    @Test
    fun `JVM HubFront decodes shared sample front state with active and unpinning drains`() {
        val sampleState = loadContract().getValue("sample_front_state").jsonObject
        val frontFile = directory.resolve(HubStorage.FRONT_STATE)
        Files.writeString(frontFile, sampleState.toString())

        val report = checkNotNull(HubFront(frontFile).report()) { "sample front state must decode cleanly" }
        assertSampleRoutesAndBindings(report)
        assertSampleDrainsAndRelay(report)

        // The front reads only a JSON false as a per-session route, so the daemon does too.
        Files.writeString(frontFile, sampleState.toString().replace("\"shared\":false", "\"shared\":\"false\""))
        assertEquals(listOf(true, true), HubFront(frontFile).report()?.routes?.map { it.shared })
    }

    private fun assertSampleRoutesAndBindings(report: HubReport) {
        assertEquals(
            listOf(
                HubRoute("alpha", "launch-1", "/tmp/hub/alpha-old.sock", true, "gen-old-1"),
                HubRoute("beta", "", "/tmp/hub/beta.sock", false, "gen-beta-1"),
            ),
            report.routes,
        )
        assertEquals(
            listOf(
                HubBinding("alpha", "/tmp/hub/alpha-old.sock", "launch-1"),
                HubBinding("beta", "/tmp/hub/beta.sock", ""),
            ),
            report.bindings,
        )
    }

    private fun assertSampleDrainsAndRelay(report: HubReport) {
        val alphaOld = HubDrainHolder("/tmp/hub/alpha-old.sock", "gen-old-1")
        val alphaNew = HubDrainHolder("/tmp/hub/alpha-new.sock", "gen-new-1")
        val beta = HubDrainHolder("/tmp/hub/beta.sock", "gen-beta-1")
        assertEquals(setOf(alphaOld, alphaNew), report.draining)
        val expectedClaim = HubDrainClaim(
            HubDrainPinRequest("alpha", "launch-1", alphaOld.socket, alphaOld.generation),
            "claim-alpha-1",
        )
        assertEquals(setOf(expectedClaim), report.claims)
        assertEquals(mapOf(alphaOld.socket to 1_700_000_001_000L, beta.socket to 1_700_000_002_000L), report.lastCalls)
        assertEquals(setOf(alphaOld, beta), report.outstanding)
    }

    @Test
    fun `JVM HubFront accepts every replacement phase and releases protection only on unpinning`() {
        val contract = loadContract()
        val phases = contract.getValue("replacement_phases").jsonObject
        val allPhases = phases.getValue("all").jsonArray.map { it.jsonPrimitive.content }
        val unpinningPhase = phases.getValue("unpinning").jsonPrimitive.content
        assertEquals(EXPECTED_PHASE_COUNT, allPhases.size)
        assertTrue(unpinningPhase in allPhases)

        val sampleState = contract.getValue("sample_front_state").jsonObject
        val alphaDrain = sampleState.getValue(HubFields.DRAINS).jsonObject.getValue("alpha\nlaunch-1").jsonObject
        val alphaHolder = HubDrainHolder("/tmp/hub/alpha-old.sock", "gen-old-1")

        for (phase in allPhases) {
            val updatedDrain = JsonObject(alphaDrain + (HubFields.PHASE to JsonPrimitive(phase)))
            val updatedState = JsonObject(
                sampleState + (HubFields.DRAINS to JsonObject(mapOf("alpha\nlaunch-1" to updatedDrain))),
            )
            val phaseFile = directory.resolve("front-$phase.json")
            Files.writeString(phaseFile, updatedState.toString())
            val phaseReport = checkNotNull(HubFront(phaseFile).report()) {
                "phase $phase must decode cleanly"
            }
            if (phase == unpinningPhase) {
                assertFalse(alphaHolder in phaseReport.draining, "unpinning must release drain protection")
            } else {
                assertTrue(alphaHolder in phaseReport.draining, "phase $phase must retain drain protection")
            }
        }
    }

    private fun assertRoutePaths(drainRoutes: JsonObject, daemonRoutes: JsonObject) {
        assertEquals("/mgmt/mcp/holders/drain", drainRoutes.getValue("pause").jsonPrimitive.content)
        assertEquals("/mgmt/mcp/holders/drain/status", drainRoutes.getValue("status").jsonPrimitive.content)
        assertEquals("/mgmt/mcp/holders/drain/replace", drainRoutes.getValue("replace").jsonPrimitive.content)
        assertEquals("/mcp/", drainRoutes.getValue("mcp_prefix").jsonPrimitive.content)
        assertEquals("/api/mcp/hub/resolve", daemonRoutes.getValue("resolve").jsonPrimitive.content)
        assertEquals(
            "/api/mcp/hub/replacement/start",
            daemonRoutes.getValue("replacement_start").jsonPrimitive.content,
        )
        assertEquals(
            "/api/mcp/hub/replacement/commit",
            daemonRoutes.getValue("replacement_commit").jsonPrimitive.content,
        )
        assertEquals(
            "/api/mcp/hub/replacement/retire",
            daemonRoutes.getValue("replacement_retire").jsonPrimitive.content,
        )
        assertEquals(
            "/api/mcp/hub/replacement/rollback",
            daemonRoutes.getValue("replacement_rollback").jsonPrimitive.content,
        )
        assertEquals(
            "/api/mcp/hub/replacement/exit",
            daemonRoutes.getValue("replacement_exit").jsonPrimitive.content,
        )
    }

    private fun assertFieldNames(fields: JsonObject) {
        val topLevel = fields.getValue("top_level").jsonArray.map { it.jsonPrimitive.content }.toSet()
        assertTrue(HubFields.ROUTES in topLevel)
        assertTrue(HubFields.HOLDERS in topLevel)
        assertTrue(HubFields.DRAINS in topLevel)
        assertTrue(HubFields.FRONT_STATE_SESSIONS in topLevel)

        val routeFields = fields.getValue("route_fields").jsonArray.map { it.jsonPrimitive.content }.toSet()
        assertTrue(HubFields.SERVER in routeFields)
        assertTrue(HubFields.LAUNCH in routeFields)
        assertTrue(HubFields.SOCKET in routeFields)
        assertTrue(HubFields.GENERATION in routeFields)
        assertTrue(HubFields.SHARED in routeFields)

        val drainFields = fields.getValue("drain_fields").jsonArray.map { it.jsonPrimitive.content }.toSet()
        assertTrue(HubFields.PHASE in drainFields)
        assertTrue(HubFields.CANDIDATE_SOCKET in drainFields)
        assertTrue(HubFields.CANDIDATE_TUPLE in drainFields)
        assertTrue(HubFields.CANDIDATE_GENERATION in drainFields)
        assertTrue(HubFields.OWNER_CLAIM in drainFields)
    }

    private fun loadContract(): JsonObject {
        val envPath = System.getenv("SPLICE_MCP_HUB_CONTRACT")
        val path = if (envPath != null) {
            Path.of(envPath)
        } else {
            Path.of("../mcp-hub/contract/mcp-hub-contract.json")
        }
        assertTrue(Files.isRegularFile(path), "shared contract fixture missing at $path")
        return checkNotNull(codec.parse(Files.readString(path))) {
            "shared contract fixture at $path is not valid JSON"
        }
    }
}

private const val EXPECTED_PHASE_COUNT = 14
