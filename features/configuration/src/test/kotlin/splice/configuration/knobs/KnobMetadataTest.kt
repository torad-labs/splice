package splice.configuration.knobs

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.config.ConfigService
import splice.core.config.StatePaths
import splice.core.topology.TopologyKnobLayer
import splice.core.topology.TopologyParse
import splice.core.topology.TopologyWriter
import splice.core.topology.TopologyWriterSource
import splice.http.JsonBody
import splice.topology.ConfigFindings
import splice.topology.ConfigRead
import splice.topology.TopologyLoader
import java.nio.file.Files
import java.nio.file.Path

private const val LOCAL = "local"
private const val LIMIT = "maxInflight"

class KnobMetadataTest {
    @TempDir
    lateinit var directory: Path

    private fun legacyOverrides(): String =
        """
            [providers.local]
            dialect = "openai-chat"
            base_url = "https://example.invalid/v1"
            auth = { kind = "api-key", env = "LOCAL_API_KEY" }
            models = [{ id = "m", context_window = 131072 }]
            [providers.local.overrides]
            projectsFolders = "$directory"
            statuslineGitRoots = "$directory"
            trace = "false"
            traceRetentionDays = "3"
            traceMaxBodyChars = "40"
            [heads.local]
            provider = "local"
            port = 3102
            discovery_prefix = "claude-local--"
            pinned_model = "m"
            [heads.other]
            provider = "local"
            port = 3103
            discovery_prefix = "claude-other--"
            pinned_model = "m"
            [heads.other.overrides]
            trace = "true"
            traceRetentionDays = "6"
        """.trimIndent()

    @Test
    fun `legacy provider display and trace defaults boot and a command edit stays local`() {
        val source = legacyOverrides()
        val read = ConfigFindings.read(source, directory)
        assertTrue(read is ConfigRead.Ready, read.toString())
        val layers = TopologyKnobLayer((read as ConfigRead.Ready).topology).layers()
        val config = ConfigService(
            StatePaths(baseOverride = directory),
            perHeadOverrides = layers.own,
            inheritedOverrides = layers.inherited,
            envReader = { null },
        )
        for (key in listOf("providers.local", LOCAL, "other")) {
            val cfg = config.getConfig(key)
            assertEquals(listOf(directory.toString()), cfg.projectsFolders)
            assertEquals(listOf(directory.toString()), cfg.statuslineGitRoots)
            assertEquals(key == "other", cfg.trace)
            assertEquals(if (key == "other") 6 else 3, cfg.traceKeptDays)
            assertEquals(40, cfg.traceMaxBodyChars)
        }
        val file = Files.writeString(directory.resolve("splice.toml"), source)
        val writer = TopologyWriter(file, directory.resolve("backups"), TopologyParse(TopologyLoader::parse))
        val patch = HeadOverrideWrite(config, TopologyWriterSource { writer })
        val own = Files.createDirectory(directory.resolve("private"))
        val edit = Json.parseToJsonElement("""{"projectsFolders":"$own","statuslineGitRoots":"$own"}""").jsonObject
        val reply = patch.write(LOCAL, edit)
        assertEquals(200, reply.status.value, reply.body)
        val saved = TopologyLoader.parse(Files.readString(file))
        for (knob in edit.keys) {
            assertEquals(own.toString(), saved.heads.getValue(LOCAL).overrides[knob])
            assertEquals(directory.toString(), saved.providers.getValue(LOCAL).overrides[knob])
        }
        assertEquals(listOf(own.toString()), config.getConfig(LOCAL).projectsFolders)
        assertEquals(listOf(directory.toString()), config.getConfig("other").statuslineGitRoots)
    }

    @Test
    fun `one command edit persists the shared limit and local trace in their respective tables`() {
        val file = directory.resolve("splice.toml")
        val initial = """
            [providers.local]
            dialect = "openai-chat"
            base_url = "http://127.0.0.1:3105/v1"
            auth = { kind = "api-key", env = "LOCAL_API_KEY" }
            [[providers.local.models]]
            id = "m"
            label = "M"
            context_window = 200000
            [heads.local]
            provider = "local"
            port = 3102
            discovery_prefix = "claude-local--"
            pinned_model = "m"
        """.trimIndent() + "\n"
        Files.writeString(file, initial)
        val writer = TopologyWriter(file, directory.resolve("backups"), TopologyParse(TopologyLoader::parse))
        val config = ConfigService(StatePaths(baseOverride = directory), envReader = { null })
        val patch = HeadOverrideWrite(config, TopologyWriterSource { writer })
        val refused = patch.write(LOCAL, Json.parseToJsonElement("""{"firstByteTimeoutMs":45000}""").jsonObject)
        assertEquals(400, refused.status.value)
        assertEquals(initial, Files.readString(file))

        val result = patch.write(LOCAL, Json.parseToJsonElement("""{"maxInflight":4,"trace":false}""").jsonObject)
        assertEquals(200, result.status.value, result.body)
        val saved = TopologyLoader.parse(Files.readString(file))
        assertEquals(mapOf(LIMIT to "4"), saved.providers.getValue(LOCAL).overrides)
        assertEquals(mapOf("trace" to "false"), saved.heads.getValue(LOCAL).overrides)
        assertEquals(4, config.getConfig("providers.local").maxInflight)
        assertFalse(config.getConfig(LOCAL).trace)
        assertFalse(config.getConfig("providers.local").trace, "the same-key opt-out also governs the gateway")
    }

    @Test
    fun `a command can distinguish inherited limits from its own overrides even when the values match`() {
        val shared = mapOf(LIMIT to "3", "firstByteTimeoutMs" to "1")
        val config = ConfigService(
            StatePaths(baseOverride = directory),
            envReader = { null },
            inheritedOverrides = mapOf("one" to shared, "two" to shared),
        )
        val route = ConfigRoutes(config, JsonBody())
        config.headLayer.set("one", mapOf("trace" to "false", LIMIT to "3"))
        val view = Json.parseToJsonElement(route.configJson("one")).jsonObject
        val knobs = view.getValue("knobs").jsonObject
        val limit = knobs.getValue(LIMIT).jsonObject
        assertEquals("head", limit.getValue("source").jsonPrimitive.content)
        assertEquals("provider", limit.getValue("command_target").jsonPrimitive.content)
        assertEquals("0", limit.getValue("min").jsonPrimitive.content)
        assertEquals("CLAUDEX_MAX_INFLIGHT", limit.getValue("env_names").jsonArray.single().jsonPrimitive.content)
        val trace = knobs.getValue("trace").jsonObject
        assertEquals("head", trace.getValue("command_target").jsonPrimitive.content)
        assertFalse(trace.getValue("editable").jsonPrimitive.boolean)
        val bound = knobs.getValue("firstByteTimeoutMs").jsonObject
        assertEquals("head", bound.getValue("scope").jsonPrimitive.content)
        assertEquals("provider", bound.getValue("source").jsonPrimitive.content)
        assertTrue(bound.getValue("per_provider").jsonPrimitive.boolean)
        assertFalse(bound.getValue("per_command").jsonPrimitive.boolean)
        assertEquals("10000", bound.getValue("min").jsonPrimitive.content)
        assertEquals(bound.getValue("min"), bound.getValue("value"))
        val defaults = view.getValue("layers").jsonObject.getValue("defaults").jsonObject
        assertEquals("90000", defaults.getValue("firstByteTimeoutMs").jsonPrimitive.content)

        config.headLayer.set("one", emptyMap())
        val after = Json.parseToJsonElement(route.configJson("one")).jsonObject.getValue("knobs").jsonObject
        assertEquals("provider", after.getValue(LIMIT).jsonObject.getValue("source").jsonPrimitive.content)
    }
}
