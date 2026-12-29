package splice.app.modes

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.app.Daemon
import splice.app.DaemonProcess
import splice.app.DaemonStartup
import splice.client.mcp.McpAccessKey
import splice.core.mcp.MCP_CALLER_HEADER
import splice.core.testing.TestPorts
import splice.daemonclient.ControlPlaneClient
import splice.daemonclient.ControlReply
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions

class ProjectModeRoutesTest {
    @Test
    fun `two trusted archives cannot silently answer one another's HTTP requests`(@TempDir tmp: Path) = runBlocking {
        val home = Files.createDirectory(tmp.resolve("home"))
        val a = project(tmp, "alpha", "GET /api/shared\nGET /api/mixed/{item}", "GET /api/raw/{id}")
        val b = project(tmp, "beta", "GET /api/shared\nPOST /api/shared", "GET /api/raw/{other}\nGET /api/mixed/fixed")
        val reserved = project(tmp, "reserved", "GET /api/not-installed", "GET /api/modes")
        trust(home, a, b, reserved)
        val port = TestPorts.reserve()
        val fixture = ModFixture(home)
        fixture.config("", "control_port = $port")
        val start = DaemonProcess().prepare(fixture.env)
        val daemon = Daemon(
            start.loaded.topology,
            start.statePaths,
            log = {},
            startup = DaemonStartup(modeBoot = start.boot.modes),
        )
        daemon.start()
        try {
            val key = Files.readString(start.statePaths.mgmtKeyFile).trim()
            fun request(path: String, method: String = "GET", bearer: String? = key) =
                requireNotNull(ControlPlaneClient.send("http://127.0.0.1:$port/api/$path", method, bearer))

            val projects = requireNotNull(daemon.modes?.projectModes)
            projects.catalog(reserved)
            assertEquals(404, request("not-installed").status, "a project archive cannot claim a built-in route")
            projects.catalog(a)
            assertEquals(ControlReply(200, "\"alpha\""), request("shared"))
            projects.catalog(b)
            assertEquals(ControlReply(200, "\"beta\""), request("shared", "POST"))
            assertEquals(ControlReply(200, "\"alpha\""), request("mixed/other"))
            for (path in listOf("shared", "raw/value", "mixed/fixed")) {
                assertEquals(401, request(path, bearer = null).status)
                val conflict = request(path)
                assertEquals(409, conflict.status, "$path: ${conflict.body}")
                assertTrue("ambiguous project route" in conflict.body && "GET" in conflict.body, conflict.body)
                assertFalse(tmp.toString() in conflict.body)
            }
            trust(home, b)
            assertEquals(ControlReply(200, "\"beta\""), request("shared"))
            assertEquals(ControlReply(200, "\"beta\""), request("raw/value"))
            assertEquals(404, request("mixed/other").status)
        } finally {
            daemon.stop()
        }
    }

    @Test
    fun `a project mode never offered to a caller cannot be called by it`(@TempDir tmp: Path) = runBlocking {
        val home = Files.createDirectory(tmp.resolve("home"))
        val root = Files.createDirectory(tmp.resolve("alpha")).toRealPath()
        val folder = Files.createDirectories(root.resolve(".splice/mods"))
        val offer = "on = true\n[callers]\noff = [\"desktop\"]"
        Files.write(folder.resolve("demo.jar"), modJar(kind = "mcp", offer = offer))
        trust(home, root)
        val port = TestPorts.reserve()
        val fixture = ModFixture(home)
        fixture.config("", "control_port = $port")
        val start = DaemonProcess().prepare(fixture.env)
        val daemon = Daemon(
            start.loaded.topology,
            start.statePaths,
            log = {},
            startup = DaemonStartup(modeBoot = start.boot.modes),
        )
        daemon.start()
        try {
            val projects = requireNotNull(daemon.modes?.projectModes)
            projects.catalog(root)
            val server = projects.store(root, "ext_demo")
            val paths = start.statePaths
            val management = Files.readString(paths.mgmtKeyFile).trim()
            val key = McpAccessKey(paths.stateDir, paths.mgmtKeyFile, source = { management }).invoke()
            fun initialize(name: String, caller: String): Int {
                val request = HttpRequest.newBuilder(URI("http://127.0.0.1:$port/mcp/$name"))
                    .header("Authorization", "Bearer $key").header(MCP_CALLER_HEADER, caller)
                    .POST(HttpRequest.BodyPublishers.ofString(INITIALIZE)).build()
                return HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofString()).statusCode()
            }

            assertEquals(200, initialize(server, "door"))
            assertEquals(initialize("no-such-server", "desktop"), initialize(server, "desktop"))
        } finally {
            daemon.stop()
        }
    }

    private fun project(tmp: Path, name: String, routes: String, raw: String): Path {
        val root = Files.createDirectory(tmp.resolve(name)).toRealPath()
        val folder = Files.createDirectories(root.resolve(".splice/mods"))
        val claims = mapOf("pinned-claim.txt" to routes.toByteArray(), "raw-claim.txt" to raw.toByteArray())
        Files.write(folder.resolve("demo.jar"), modJar(message = name, extras = claims))
        return root
    }

    private fun trust(home: Path, vararg roots: Path) {
        val file = home.resolve(".claude.json")
        val body = buildJsonObject {
            putJsonObject("projects") {
                roots.forEach { root -> putJsonObject(root.toString()) { put("hasTrustDialogAccepted", true) } }
            }
        }
        Files.writeString(file, body.toString())
        Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-------"))
    }
}

private const val INITIALIZE = """{"jsonrpc":"2.0","id":1,"method":"initialize",""" +
    """"params":{"protocolVersion":"2025-11-25","capabilities":{}}}"""
