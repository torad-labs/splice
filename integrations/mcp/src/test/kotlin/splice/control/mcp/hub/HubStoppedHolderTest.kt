package splice.control.mcp.hub

import kotlinx.coroutines.Dispatchers
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.control.mcp.McpHandshakeBudget
import splice.control.mcp.hub.records.KEY_HEX
import splice.core.mcp.McpSharing
import splice.core.util.LogSink
import java.nio.file.Files
import java.nio.file.Path
import kotlin.time.Duration.Companion.seconds

/** The front clears a stopped holder's socket and generation together, and keeps its sessions bound to the route. */
class HubStoppedHolderTest {
    @TempDir
    lateinit var state: Path

    private val dir by lazy { Files.createDirectories(state.resolve(HubStorage.DIRECTORY)) }
    private val front by lazy { dir.resolve(HubStorage.FRONT_STATE) }
    private val running by lazy { dir.resolve("b".repeat(KEY_HEX) + ".sock") }

    @Test
    fun `a session whose shared server was stopped for idleness hides no other session's server`() {
        saved("""{"server":"idle","launch":"41","socket":null,"generation":null,"shared":true}""")

        assertEquals(mapOf("running" to setOf("42")), hub().attached())
        val report = checkNotNull(HubFront(front).report()) { "the sweep keeps every holder without a report" }
        assertEquals(listOf("running"), report.routes.map { it.server })
        assertEquals(
            listOf(HubBinding("idle", null, "41"), HubBinding("running", running.toString(), "42")),
            report.bindings,
        )
    }

    @Test
    fun `a route that names a generation and no socket is malformed, so nothing is swept on it`() {
        saved("""{"server":"idle","launch":"41","socket":null,"generation":"g-1","shared":true}""")

        assertNull(HubFront(front).report())
        assertTrue(hub().attached().isEmpty())
    }

    private fun saved(idleRoute: String) {
        val route = """{"server":"running","launch":"42","socket":"$running","generation":"g-2","shared":true}"""
        Files.writeString(
            front,
            """{"routes":{"idle":$idleRoute,"running":$route},"sessions":{"s-1":"idle","s-2":"running"}}""",
        )
        Files.writeString(dir.resolve("b".repeat(KEY_HEX) + ".json"), """{"server":"running","state":"live"}""")
    }

    private fun hub(): McpHub = McpHub(
        McpSharing(true, emptySet(), "http://127.0.0.1:1/mcp/", { "fixture" }),
        McpLaunchServers { _, _ -> emptyList() },
        McpLaunchPlaces { null },
        McpHubPaths(state, state.resolve("unused-holder"), state),
        McpHandshakeBudget { 1.seconds },
        Dispatchers.Unconfined,
        LogSink {},
    )
}
