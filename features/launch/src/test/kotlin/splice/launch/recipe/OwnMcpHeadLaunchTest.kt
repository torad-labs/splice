// A head's own launch and the servers the daemon answers itself (an mcp mode that is on): the launch names the mode's
// file, and a launch that passes `--strict-mcp-config`, which asks for the servers its own `--mcp-config` names and no
// others, is handed none of them.
package splice.launch.recipe

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.request.forms.submitForm
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.http.Parameters
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.client.ClaudeConfigMaterializer
import splice.client.ClaudePolicy
import splice.client.mcp.OwnMcpLaunch
import splice.client.wrap.ClaudeToRun
import splice.client.wrap.WrapStateRead
import splice.core.mcp.DirectoryProbe
import splice.core.mcp.McpSharing
import splice.core.util.LogSink
import splice.http.JsonBody
import splice.launch.GatewayBearer
import splice.launch.HeadTrees
import splice.launch.LaunchAudit
import splice.launch.LaunchGateway
import splice.launch.LaunchHead
import splice.launch.LaunchModels
import splice.launch.LaunchOutcome
import splice.launch.LaunchSignIn
import splice.launch.LaunchSpec
import splice.launch.absentAuth
import splice.launch.launchHeadsOf
import splice.launch.runningHead
import java.nio.file.Files
import java.nio.file.Path

private const val HEAD = "acme"

class OwnMcpHeadLaunchTest(@param:TempDir private val tmp: Path) {
    private val state: Path = Files.createDirectories(tmp.resolve("state"))

    private val service = LaunchService(
        ClaudeConfigMaterializer(tmp),
        plugins = LaunchPlugins(
            ownMcp = OwnMcpLaunch(
                { _, _ -> listOf("visual") },
                McpSharing(true, emptySet(), "http://127.0.0.1:3096/mcp/", { "k-mcp" }, DirectoryProbe { false }),
                state,
                LogSink { },
            ),
        ),
    )

    private val spec = LaunchSpec(
        trees = HeadTrees(tmp.resolve(".claude-acme")),
        models = LaunchModels(
            pinnedModel = "m",
            availableModelIds = listOf("m"),
            modelLabels = mapOf("m" to "M"),
            contextWindow = 200_000,
            modelOptionsCache = buildJsonObject { },
        ),
        signIn = LaunchSignIn(loginCommand = "$HEAD login", signInLabel = "Acme", headKey = HEAD),
        gateway = LaunchGateway(
            statuslineCommand = "\"/bin/curl\" -s :3096/statusline/$HEAD",
            port = 3102,
            bearer = GatewayBearer.Planted("test-token"),
            apiTimeoutMs = 960_000,
        ),
        policy = ClaudePolicy(share = emptySet(), isolate = emptySet()),
    )

    /** The files of the daemon's own servers among the argv a launch of the head with [words] is handed. */
    private fun modeFiles(vararg words: String): List<String> {
        val outcome = service.launchOutcome(spec, words.toList(), false, caller = LaunchCaller(cwd = tmp.toString()))
        val argv = (outcome as? LaunchOutcome.Ready)?.recipe?.argv ?: error("the launch was refused: $outcome")
        return argv.filter { it == "--mcp-config=${state.resolve("own-mcp-$HEAD-head.json")}" }
    }

    @Test
    fun `a head's own launch with an mcp mode on names the mode's file`() {
        assertEquals(1, modeFiles("-n", "probe").size)
    }

    @Test
    fun `a head's own launch that passes --strict-mcp-config is handed no mode's server`() {
        assertEquals(emptyList<String>(), modeFiles("--strict-mcp-config", "--mcp-config", "{\"mcpServers\":{}}"))
    }

    /** What the daemon adds to a finished recipe asks which head runs: a project's archives can be off for one. */
    @Test
    fun `what is added to a recipe is told the head the launch runs, and none for claude on the door`() = runTest {
        val door = object : ClaudeDoor {
            override suspend fun launch() = DoorLaunchSpec(emptyMap(), emptyList(), "{}", 200_000)
            override fun onDoor() = true
        }
        val audit = object : LaunchAudit {
            override fun launched(key: String, argv: List<String>) = Unit
            override fun warned(message: String) = Unit
            override fun refused(key: String, reason: String) = Unit
        }
        val asked = mutableListOf<String>()
        val route = LaunchRoutes(
            launchHeadsOf(LaunchHead(runningHead(HEAD), absentAuth("test"), spec)),
            LaunchService(
                ClaudeConfigMaterializer(tmp),
                wrapState = WrapStateRead { ClaudeToRun.ThroughPath },
                plugins = LaunchPlugins(door = door),
            ),
            audit,
            JsonBody(),
            peerLaunch = LaunchService.PeerLaunch { caller, recipe ->
                asked += caller.head
                recipe
            },
        )
        val server = embeddedServer(Netty, host = "127.0.0.1", port = 0) {
            routing { post("/launch/{head}") { route.launch(call) } }
        }.start()
        try {
            val port = server.engine.resolvedConnectors().single().port
            HttpClient(CIO).use { client ->
                for (command in listOf(HEAD, "claude")) {
                    val reply = client.submitForm("http://127.0.0.1:$port/launch/$command", Parameters.Empty)
                    assertEquals(HttpStatusCode.OK, reply.status, reply.bodyAsText())
                }
            }
        } finally {
            server.stop()
        }
        assertEquals(listOf(HEAD, ""), asked)
    }
}
