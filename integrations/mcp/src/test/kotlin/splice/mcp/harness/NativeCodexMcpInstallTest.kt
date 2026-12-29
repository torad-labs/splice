package splice.mcp.harness

import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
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
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.storage.config.StatePaths
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.TimeUnit

private const val CONFIG_STATE = "fake-config.json"

// why: far past what a shell takes to start and write one line, and short of a hung run.
private const val START_BACKSTOP_S = 30L

/** Writes into `config.toml` through a real app-server child, whose config API another program uses meanwhile. */
class NativeCodexMcpInstallTest {
    @TempDir
    lateinit var home: Path

    @Test
    fun `an edit made between two writes survives and the file is owner-only without a bearer in it`() = runBlocking {
        val config = Files.writeString(home.resolve("config.toml"), "model = \"gpt-5.4\"\n")
        Files.setPosixFilePermissions(config, PosixFilePermissions.fromString("rw-r--r--"))
        Files.writeString(
            home.resolve(CONFIG_STATE),
            """{"mcp_servers":{"first":{"url":"https://old.example/a","tool_timeout_sec":30},""" +
                """"second":{"url":"https://old.example/b","tool_timeout_sec":30}}}""",
        )
        val session = checkNotNull(NativeCodexMcpRpc {}.connect(home, configApi(), 15_000))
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

    @Test
    fun `a caller cancelled while its child starts leaves no child behind`() = runBlocking {
        val started = home.resolve("started")
        val command = listOf("/bin/sh", "-c", "echo $$ > \"$1\"; exec sleep 60", "sh", started.toString())
        val connecting = launch {
            NativeCodexMcpRpc {}.connect(home, NativeCodexMcpRpc.LaunchContext(command), 15_000)
        }
        yield()

        // This thread is the one the caller resumes on, so holding it keeps the child's handover waiting.
        val child = processIn(started)
        connecting.cancel()
        connecting.join()

        // Its exit takes a moment to reach the system after the kill; a child nobody ends runs past this wait.
        ProcessHandle.of(child.toLong()).ifPresent { it.onExit().get(START_BACKSTOP_S, TimeUnit.SECONDS) }
        assertTrue(ProcessBuilder("kill", "-0", child).start().waitFor() != 0, "child $child still runs")
    }

    private fun processIn(file: Path): String {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(START_BACKSTOP_S)
        var text = ""
        while (!text.endsWith("\n")) {
            check(System.nanoTime() < deadline) { "the child never started" }
            if (Files.exists(file)) text = Files.readString(file) else Thread.onSpinWait()
        }
        return text.trim()
    }

    private fun entry(path: String): JsonObject = buildJsonObject {
        put("url", "https://new.example/$path")
        putJsonObject("http_headers") { put("x-api-key", "key-$path") }
    }

    private fun JsonObject.field(server: String, name: String): String =
        getValue(server).jsonObject.getValue(name).jsonPrimitive.content

    private fun configApi(): NativeCodexMcpRpc.LaunchContext = NativeCodexMcpRpc.LaunchContext(
        listOf(
            ProcessHandle.current().info().command().orElse("java"),
            "-cp",
            System.getProperty("codeMode.testClasspath", System.getProperty("java.class.path")),
            NativeCodexConfigProcess::class.java.name,
        ),
    )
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
