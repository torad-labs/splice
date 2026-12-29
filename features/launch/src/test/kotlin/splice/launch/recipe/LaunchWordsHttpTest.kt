// The words a person starts Claude Code with, as the daemon's launch route reads them: a word that is a prompt, or that
// another option takes as its value, is the person's text and changes nothing about the launch, and a real option does
// what it says on a head's command as on the door.
package splice.launch.recipe

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.client.ClaudeConfigMaterializer
import splice.client.ClaudePolicy
import splice.client.ManagedSettings
import splice.client.PlatformPolicy
import splice.client.mcp.HostedMcpOverlay
import splice.client.mcp.McpHubFront
import splice.client.mcp.McpHubLaunch
import splice.client.mcp.McpLaunchPlanner
import splice.client.mcp.McpServiceRegistry
import splice.client.wrap.ClaudeToRun
import splice.client.wrap.WrapStateRead
import splice.client.wrap.WrappedHead
import splice.core.mcp.McpSharing
import splice.core.util.EnvReader
import splice.http.JsonBody
import splice.launch.GatewayBearer
import splice.launch.HeadTrees
import splice.launch.LaunchAudit
import splice.launch.LaunchEffort
import splice.launch.LaunchGateway
import splice.launch.LaunchHead
import splice.launch.LaunchModels
import splice.launch.LaunchSignIn
import splice.launch.LaunchSpec
import splice.launch.absentAuth
import splice.launch.launchHeadsOf
import splice.launch.runningHead
import splice.storage.config.StatePaths
import splice.storage.mcp.McpUserRegistry
import java.nio.file.Files
import java.nio.file.Path

private const val HEAD = "acme"
private const val NATIVE = "own"
private const val HOSTED = "wrapped-mcp-"

class LaunchWordsHttpTest(@param:TempDir private val home: Path) {
    private val env = EnvReader { null }
    private val paths = StatePaths(home.resolve("state"), env, home)

    /** The hub's launch side with one registered server, `docs`, to hand every launch. */
    private fun hub(): McpHubLaunch {
        val services = McpServiceRegistry(home, env, paths)
        val docs = services.file("docs")
        Files.createDirectories(docs.parent)
        Files.writeString(
            docs,
            """{"server":{"command":"docs","cwd":"$home"},"provenance":"registered_service"}""",
        )
        val registry = McpUserRegistry(paths)
        val sharing = McpSharing(true, emptySet(), "http://127.0.0.1:3096/mcp/", { "k" })
        val managed = ManagedSettings("Linux", platformDir = home.resolve("managed"), policy = PlatformPolicy("Linux"))
        return McpHubLaunch(
            McpLaunchPlanner(home, managed, registry = registry, services = services),
            sharing,
            { "k" },
            McpHubFront(0, paths.stateDir),
            {},
            { false },
            HostedMcpOverlay(home, sharing, paths.stateDir, {}, registry = registry, services = services),
        )
    }

    private fun head(key: String, native: Boolean = false) = LaunchHead(
        runningHead(key),
        absentAuth("test"),
        LaunchSpec(
            trees = HeadTrees(home.resolve(".claude-$key")),
            models = LaunchModels(
                pinnedModel = "m",
                availableModelIds = listOf("m"),
                modelLabels = mapOf("m" to "M"),
                contextWindow = 200_000,
                modelOptionsCache = buildJsonObject { },
            ),
            signIn = LaunchSignIn(loginCommand = "$key login", signInLabel = key, headKey = key),
            gateway = LaunchGateway(
                port = 3102,
                bearer = GatewayBearer.Planted("test-token"),
                apiTimeoutMs = 960_000,
                statuslineCommand = "status",
                forwardClientAuth = native,
            ),
            policy = ClaudePolicy(share = emptySet(), isolate = emptySet()),
            effort = LaunchEffort { "high" },
        ),
    )

    private val door = object : ClaudeDoor {
        override suspend fun launch() = DoorLaunchSpec(emptyMap(), emptyList(), "{}", 200_000)

        override suspend fun launchProfile(name: String, side: DoorLaunchSpec, inheritedConfigDir: String?) =
            ProfileLaunch.Ready(side.copy(env = side.env + ("CLAUDE_CONFIG_DIR" to "/profiles/$name")))

        override fun onDoor() = true
    }

    /** What `/launch/<command>` answers a caller who typed [words]; [fields] go beside them. */
    private suspend fun launched(
        command: String,
        vararg words: String,
        fields: Map<String, JsonObject> = emptyMap(),
        claude: ClaudeToRun = ClaudeToRun.ThroughPath,
        accept: String = "application/json",
    ): String {
        val service = LaunchService(
            ClaudeConfigMaterializer(home),
            envReader = env,
            wrap = WrappedHead(home),
            wrapState = WrapStateRead { claude },
            plugins = LaunchPlugins(door = door, hubLaunch = hub()),
        )
        val audit = object : LaunchAudit {
            override fun launched(key: String, argv: List<String>) = Unit
            override fun warned(message: String) = Unit
            override fun refused(key: String, reason: String) = Unit
        }
        val heads = launchHeadsOf(head(HEAD), head(NATIVE, native = true))
        val route = LaunchRoutes(heads, service, audit, JsonBody())
        val server = embeddedServer(Netty, host = "127.0.0.1", port = 0) {
            routing { post("/launch/{head}") { route.launch(call) } }
        }.start()
        val asked = JsonObject(
            fields + mapOf("args" to JsonArray(words.map(::JsonPrimitive)), "terminal" to JsonPrimitive("true")),
        )
        try {
            val port = server.engine.resolvedConnectors().single().port
            return HttpClient(CIO).use { client ->
                client.post("http://127.0.0.1:$port/launch/$command") {
                    header(HttpHeaders.ContentType, ContentType.Application.Json.toString())
                    header(HttpHeaders.Accept, accept)
                    setBody(asked.toString())
                }.bodyAsText()
            }
        } finally {
            server.stop()
        }
    }

    private fun words(reply: String, field: String): List<String> = Json.parseToJsonElement(reply).jsonObject
        .getValue(field).jsonArray.map { it.jsonPrimitive.content }

    @Test
    fun `an effort in a prompt leaves the head's own effort, and one given as an option replaces it`() = runTest {
        val prompt = words(launched(HEAD, "--", "--effort=low"), "argv")
        assertEquals("high", prompt[prompt.indexOf("--effort") + 1], "$prompt")

        val option = words(launched(HEAD, "--effort", "low"), "argv")
        assertEquals(1, option.count { it.startsWith("--effort") }, "$option")
        assertEquals("low", option[option.indexOf("--effort") + 1], "$option")
    }

    @Test
    fun `a head and the door give the shared servers unless an option leaves them out`() = runTest {
        for (command in listOf(HEAD, "claude")) {
            for (text in listOf(listOf("--", "--setting-sources=project"), listOf("--system-prompt", "--bare"))) {
                val argv = words(launched(command, *text.toTypedArray()), "argv")
                assertTrue(argv.any { HOSTED in it }, "$command $text: $argv")
                assertEquals(text, argv.takeLast(text.size))
            }
            val options = listOf(
                listOf("--strict-mcp-config", "--mcp-config", "/mine.json"),
                listOf("--bare"),
                listOf("--safe-mode"),
                listOf("--setting-sources", "project"),
                listOf("--setting-sources=user", "--setting-sources=local,project"),
            )
            for (asked in options) {
                val argv = words(launched(command, *asked.toTypedArray()), "argv")
                assertFalse(argv.any { HOSTED in it }, "$command $asked: $argv")
                assertEquals(asked, argv.takeLast(asked.size))
            }
        }
    }

    @Test
    fun `a Claude head started inside another head's session gets its login commands back`() = runTest {
        val switches = setOf("DISABLE_LOGIN_COMMAND", "DISABLE_LOGOUT_COMMAND")
        val native = launched(NATIVE)
        assertTrue(words(native, "unset").containsAll(switches), native)

        val translated = launched(HEAD)
        val env = Json.parseToJsonElement(translated).jsonObject.getValue("env").jsonObject
        assertEquals(setOf("1"), switches.map { env.getValue(it).jsonPrimitive.content }.toSet())
    }

    @Test
    fun `a profile's words given as another option's value stay that value`() = runTest {
        val literal = launched("claude-splice", "--system-prompt", "--profile=work")
        assertEquals(listOf("--system-prompt", "--profile=work"), words(literal, "argv").takeLast(2))
        assertFalse("/profiles/work" in literal, literal)

        val named = launched("claude-splice", "--system-prompt", "--", "--profile", "work", "--verbose")
        assertEquals(listOf("--system-prompt", "--", "--verbose"), words(named, "argv").takeLast(3))
        assertTrue("/profiles/work" in named, named)
    }

    @Test
    fun `a label name holding an equals sign is refused, and one in its value is kept`() = runTest {
        val labels = JsonObject(mapOf("TEAM=X" to JsonPrimitive("Y"), "QUERY" to JsonPrimitive("a=b")))

        val reply = launched("claude", fields = mapOf("labels" to labels))

        val warning = Json.parseToJsonElement(reply).jsonObject["warning"].toString()
        assertTrue("ignoring malformed SPLICE_LABEL_ name" in warning, reply)
        assertFalse("SPLICE_LABEL_QUERY" in warning, reply)
    }

    @Test
    fun `a program to choose keeps the tab in its path`() = runTest {
        val path = "/opt/a\tb/claude"
        val lost = ClaudeToRun.Lost("two were found", listOf(Path.of(path)))

        val reply = launched("claude", claude = lost, accept = LaunchRecipeLines.RECIPE_MEDIA_TYPE)

        // As splice-launch reads it: the value ends at the first tab, then printf %b undoes the escapes.
        val option = reply.lines().single { it.startsWith("O ") }.removePrefix("O ").substringBefore('\t')
        val shell = ProcessBuilder("/bin/sh", "-c", "printf '%b' \"\$1\"", "sh", option).start()
        assertEquals(path, shell.inputStream.bufferedReader().readText())
    }
}
