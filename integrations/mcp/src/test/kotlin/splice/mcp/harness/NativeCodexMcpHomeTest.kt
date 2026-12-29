package splice.mcp.harness

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.storage.config.StatePaths
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import kotlin.system.exitProcess

private const val CONFIG_STATE = "fake-config.json"

/** Codex refuses an explicit CODEX_HOME that does not exist before its config API starts. */
class NativeCodexMcpHomeTest {
    @Test
    fun `a fresh registration can reach its private native configuration`(@TempDir directory: Path) = runBlocking {
        val home = directory.resolve("new-account").resolve(".codex")
        connect(home)
        assertTrue(Files.isDirectory(home))
        if ("posix" in home.fileSystem.supportedFileAttributeViews()) {
            assertEquals("rwx------", PosixFilePermissions.toString(Files.getPosixFilePermissions(home)))
        }
    }

    @Test
    fun `an existing native home keeps its configuration`(@TempDir directory: Path) = runBlocking {
        val home = Files.createDirectory(directory.resolve(".codex"))
        val config = home.resolve("config.toml")
        Files.writeString(config, "model = \"keep-this-model\"\n")
        connect(home)
        assertEquals("model = \"keep-this-model\"\n", Files.readString(config))
        installsBesideAnEdit(home, config)
    }

    @Test
    fun `a file at the native home still refuses registration`(@TempDir directory: Path) = runBlocking {
        val home = directory.resolve(".codex")
        Files.writeString(home, "keep-this-file")
        val session = NativeCodexMcpRpc {}.connect(home, launch(), 15_000)
        try {
            assertNull(session)
            assertEquals("keep-this-file", Files.readString(home))
        } finally {
            session?.close()
        }
    }

    /** An edit another program makes between two writes survives, and the file, which now holds a key, is private. */
    private suspend fun installsBesideAnEdit(home: Path, config: Path) {
        Files.setPosixFilePermissions(config, PosixFilePermissions.fromString("rw-r--r--"))
        Files.writeString(
            home.resolve(CONFIG_STATE),
            """{"mcp_servers":{"first":{"url":"https://old.example/a","tool_timeout_sec":30},""" +
                """"second":{"url":"https://old.example/b","tool_timeout_sec":30}}}""",
        )
        val configApi = launch(NativeCodexConfigProcess::class.java.name)
        val session = checkNotNull(NativeCodexMcpRpc {}.connect(home, configApi, 15_000))
        try {
            val installed = NativeCodexMcpConfig(StatePaths(baseOverride = home.resolve("state"), homeDir = home))
                .installAll(session, config, mapOf("first" to entry("a"), "second" to entry("b")))
            assertTrue(installed)
        } finally {
            session.close()
        }

        val servers = Json.parseToJsonElement(Files.readString(home.resolve(CONFIG_STATE))).jsonObject
            .getValue("mcp_servers").jsonObject
        assertEquals("https://new.example/b", servers.field("second", "url"))
        assertEquals("90", servers.field("second", "tool_timeout_sec"), "the edit made after the first write")
        assertEquals("30", servers.field("first", "tool_timeout_sec"))
        assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(config)))
    }

    private suspend fun connect(home: Path) {
        val session = NativeCodexMcpRpc {}.connect(home, launch(), 15_000)
        assertNotNull(session, "a newly selected native home must initialize the config API")
        try {
            val response = checkNotNull(session).request("config/read") as JsonObject
            assertEquals(home.toString(), response["codexHome"]?.jsonPrimitive?.content)
        } finally {
            session?.close()
        }
    }

    private fun launch(child: String = NativeCodexHomeProcess::class.java.name) = NativeCodexMcpRpc.LaunchContext(
        listOf(
            ProcessHandle.current().info().command().orElse("java"),
            "-cp",
            System.getProperty("codeMode.testClasspath", System.getProperty("java.class.path")),
            child,
        ),
    )

    private fun entry(path: String): JsonObject = buildJsonObject {
        put("url", "https://new.example/$path")
        putJsonObject("http_headers") { put("x-api-key", "key-$path") }
    }

    private fun JsonObject.field(server: String, name: String): String =
        getValue(server).jsonObject.getValue(name).jsonPrimitive.content
}

/** An isolated config API child with the real native runtime's explicit-home precondition. */
object NativeCodexHomeProcess {
    @JvmStatic
    fun main(args: Array<String>) {
        val home = Path.of(checkNotNull(System.getenv("CODEX_HOME")))
        if (!Files.isDirectory(home)) exitProcess(2)
        generateSequence(::readlnOrNull).forEach { line ->
            val request = Json.parseToJsonElement(line) as JsonObject
            request["id"]?.let { id ->
                println(
                    buildJsonObject {
                        put("id", id)
                        put("result", buildJsonObject { put("codexHome", home.toString()) })
                    },
                )
            }
        }
    }
}

/** Codex's config API over one JSON file. Right after the first write, a person raises the second server's timeout. */
object NativeCodexConfigProcess {
    private val home = Path.of(checkNotNull(System.getenv("CODEX_HOME")))
    private val state = home.resolve(CONFIG_STATE)
    private var version = 1

    @JvmStatic
    fun main(args: Array<String>) {
        generateSequence(::readlnOrNull).forEach { line ->
            val request = Json.parseToJsonElement(line).jsonObject
            request["id"]?.let { id ->
                val answer = when (request.getValue("method").jsonPrimitive.content) {
                    "config/read" -> layers()
                    "config/value/write" -> written(request.getValue("params").jsonObject)
                    else -> JsonObject(emptyMap())
                }
                println(JsonObject(mapOf("id" to id, "result" to answer)))
            }
        }
    }

    private fun config(): JsonObject = Json.parseToJsonElement(Files.readString(state)).jsonObject

    private fun layers(): JsonObject {
        val layer = buildJsonObject {
            putJsonObject("name") {
                put("type", "user")
                put("file", home.resolve("config.toml").toString())
            }
            put("config", config())
            put("version", version.toString())
        }
        return JsonObject(mapOf("layers" to JsonArray(listOf(layer))))
    }

    private fun written(params: JsonObject): JsonObject {
        check(params.getValue("expectedVersion").jsonPrimitive.content == version.toString()) { "a stale write" }
        val name = params.getValue("keyPath").jsonPrimitive.content.removePrefix("mcp_servers.")
        save(name, params.getValue("value").jsonObject)
        if (version == 2) {
            val second = config().getValue("mcp_servers").jsonObject.getValue("second").jsonObject
            save("second", JsonObject(second + ("tool_timeout_sec" to JsonPrimitive(90))))
        }
        return JsonObject(emptyMap())
    }

    private fun save(name: String, entry: JsonObject) {
        val servers = config().getValue("mcp_servers").jsonObject
        Files.writeString(state, JsonObject(mapOf("mcp_servers" to JsonObject(servers + (name to entry)))).toString())
        version += 1
    }
}
