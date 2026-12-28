// NEW: v0.4.0 — WHO may open WHICH control route, proven over real HTTP against a real ControlServer:
// the turn key a launched session holds opens that session's own hook routes and nothing else, and a
// request naming a non-loopback Host (a DNS-rebinding page) is refused before any route runs. Split
// from ControlServerTest, which covers what the routes ANSWER; this file covers who gets in.
package splice.app.control

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.io.TempDir
import splice.client.mcp.McpAccessKey
import splice.control.mcp.McpHost
import splice.core.mcp.DirectoryProbe
import splice.core.mcp.McpSharing
import splice.storage.config.ConfigService
import splice.storage.config.MgmtKey
import splice.storage.config.StatePaths
import splice.storage.config.TurnKey
import java.net.Socket
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList

/** The rows a launched session's own statusline command and SessionStart hook call: the only ones its
 *  turn key opens (Door.SESSION at UsageMount and LaunchMount). */
private val SESSION_ROWS = setOf(
    "GET /statusline/{head}",
    "POST /statusline/{head}",
    "POST /hooks/resume/{head}",
    "POST /hooks/foreground/{head}",
    "POST /hooks/speed/{head}",
    "POST /hooks/scripts/{run}",
    "GET /hooks/steer/next",
    "POST /hooks/steer/receipt",
    "POST /hooks/steer/idle",
    "POST /hooks/desktop-mcp",
)

/** The rows that answer with no key at all: the liveness probe, and the console's pages (back Oct 10, 2026), which
 *  carry no data: a page reads splice only through the keyed rows. */
// HEAD / joined Nov 21, 2026: Claude Desktop probes its gateway's root before it uses it (desktop-full).
private val OPEN_ROWS = setOf("GET /health", "GET /", "HEAD /", "GET /{...}")

/** The status line rows answer a call with no Authorization header with one relaunch line and no data. */
private val RELAUNCH_NOTICE_ROWS = setOf("GET /statusline/{head}", "POST /statusline/{head}")

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ControlServerAccessTest {

    private lateinit var control: ControlServer
    private lateinit var mgmtKey: String
    private lateinit var turnKey: String
    private val logLines = CopyOnWriteArrayList<String>()
    private val client = HttpClient(CIO) { expectSuccess = false }
    private val port: Int get() = control.listeningPort

    @BeforeAll
    fun setUp(@TempDir tempDir: Path) {
        val paths = StatePaths(baseOverride = tempDir.resolve("state"))
        val mgmt = MgmtKey(paths, log = {})
        mgmtKey = mgmt.get()
        turnKey = TurnKey(mgmt).get()
        // No heads: every guard runs BEFORE head resolution, so the door is exercised whatever
        // the route would answer, and the session routes answer 200 for an unknown head. An MCP host
        // with no servers, so the /mcp rows are in the table the walk reads: their door is Door.MCP.
        val sharing = McpSharing(
            true,
            emptySet(),
            "http://127.0.0.1:0/mcp/",
            McpAccessKey(stateDir = paths.stateDir, source = mgmt::get),
            DirectoryProbe { false },
        )
        control = controlServerFor(
            port = 0,
            heads = emptyMap(),
            config = ConfigService(paths),
            runtime = ControlRuntime(mcpHost = McpHost(sharing, { JsonObject(emptyMap()) }, log = { })),
            auth = ControlAuth(mgmtKey = mgmt, log = { logLines += it }),
        )
        runBlocking { control.start() }
    }

    @AfterAll
    fun tearDown() {
        control.stop()
        client.close()
    }

    // A launched session holds the TURN key in its environment, where every tool the model runs can
    // read it. It opens the routes that session's own statusline command and SessionStart hook call.
    // That it opens nothing ELSE is the walk below, over every route the router serves.
    @Test
    fun `the turn key opens a session's own hook routes`() = runBlocking {
        val statusline = client.post("http://127.0.0.1:$port/statusline/codex") {
            header("Authorization", "Bearer $turnKey")
            setBody("{}")
        }
        assertEquals(HttpStatusCode.OK, statusline.status, "POST /statusline")
        val statuslineGet = client.get("http://127.0.0.1:$port/statusline/codex") {
            header("Authorization", "Bearer $turnKey")
        }
        assertEquals(HttpStatusCode.OK, statuslineGet.status, "GET /statusline")
        val resume = client.post("http://127.0.0.1:$port/hooks/resume/codex") {
            header("Authorization", "Bearer $turnKey")
            setBody("{}")
        }
        assertEquals(HttpStatusCode.OK, resume.status, "POST /hooks/resume")
        val status = client.get("http://127.0.0.1:$port/api/status") { header("Authorization", "Bearer $mgmtKey") }
        assertEquals(HttpStatusCode.OK, status.status, "the management key still opens the plane")
    }

    // A session launched under 0.3.x holds no turn key: its status line command sends no bearer. The door
    // stays shut for it, but the line it prints says what to do instead of a JSON refusal.
    @Test
    fun `a status line call with no key gets one relaunch line and no figures`() = runBlocking {
        val replies = listOf(
            client.get("http://127.0.0.1:$port/statusline/codex"),
            client.post("http://127.0.0.1:$port/statusline/codex") { setBody("{}") },
        )
        replies.forEach { reply ->
            assertEquals(HttpStatusCode.OK, reply.status)
            assertEquals("splice updated: relaunch this session for its status line", reply.bodyAsText().trim())
        }
    }

    @Test
    fun `a status line call with a wrong key is still refused, and the right key still gets its data`() = runBlocking {
        val wrong = client.get("http://127.0.0.1:$port/statusline/codex") {
            header("Authorization", "Bearer not-the-key")
        }
        assertEquals(HttpStatusCode.Unauthorized, wrong.status)
        val keyed = client.get("http://127.0.0.1:$port/statusline/codex") {
            header("Authorization", "Bearer $turnKey")
        }
        assertEquals(HttpStatusCode.OK, keyed.status)
        assertTrue(!keyed.bodyAsText().contains("relaunch this session"), "a keyed call gets the status line")
    }

    // v0.4.0 review: the list of routes the turn key must NOT open was five paths picked by hand, so a
    // route given Door.SESSION anywhere else, or registered with no guard at all, passed. The rows now
    // come from the router itself (ControlServer.routeTable), MCP routes included, and every one is
    // asked twice: with the turn key, and with no key. Only [SESSION_ROWS] may admit the first, only
    // [OPEN_ROWS] the second, and both lists must name rows the router actually serves.
    @Test
    fun `across every route the router serves, the turn key opens only the session rows`() {
        val rows = control.routeTable().map { routeRow(it.toString()) }.distinct()
        assertTrue(rows.size > OPEN_ROWS.size + SESSION_ROWS.size, "the router served no table: $rows")
        assertTrue(rows.containsAll(SESSION_ROWS + OPEN_ROWS), "an allowlisted row is not served: $rows")
        assertTrue(rows.any { it.contains("/mcp/") }, "the MCP rows are walked too: $rows")

        val wrong = rows.mapNotNull { row ->
            val (method, template) = row.split(" ", limit = 2)
            val path = template.replace(Regex("\\{[^}]*}"), "codex")
            val withTurnKey = rawStatus(path, "127.0.0.1:$port", bearer = turnKey, method = method)
            val withNoKey = rawStatus(path, "127.0.0.1:$port", method = method)
            val turnKeyAdmitted = row in SESSION_ROWS || row in OPEN_ROWS
            val noKeyAdmitted = row in OPEN_ROWS || row in RELAUNCH_NOTICE_ROWS
            if ((withTurnKey != 401) == turnKeyAdmitted && (withNoKey != 401) == noKeyAdmitted) {
                null
            } else {
                "$row: turn key $withTurnKey, no key $withNoKey"
            }
        }
        assertEquals(emptyList<String>(), wrong)
    }

    // DNS rebinding. A page in the operator's browser that rebinds attacker.example to 127.0.0.1
    // reads loopback responses as its own origin — /health needs no key. Its requests name
    // attacker.example in Host, so the listener refuses them before routing, and even a request
    // carrying the key is refused.
    @Test
    fun `a request naming a foreign Host is refused before any route runs`() {
        assertEquals(403, rawStatus("/", "attacker.example:$port"))
        assertEquals(403, rawStatus("/health", "attacker.example:$port"))
        assertEquals(403, rawStatus("/api/status", "attacker.example:$port", bearer = mgmtKey), "even with the key")
        assertEquals(200, rawStatus("/health", "localhost:$port"))
        assertEquals(200, rawStatus("/api/status", "[::1]:$port", bearer = mgmtKey))
        // v0.4.0 review: and the refusal is SAID, once for the name however many requests carried it.
        val said = logLines.filter { it.contains("attacker.example") }
        assertEquals(1, said.size, logLines.toString())
        assertTrue(said.single().startsWith("[security] the control plane refused"), said.single())
    }

    // Oct 10, 2026: the console is back as the drawing on live data (replacing the Oct 7 pin that no page answered).
    // Its pages open with no key; nothing but a packaged page, stylesheet, script or font is served there, and every
    // number still needs the key.
    @Test
    fun `the console's pages open with no key, and nothing else does`() {
        // A client that asks for no HTML reads that it reached splice; a browser is sent to the console.
        assertEquals(200, rawStatus("/", "localhost:$port"))
        assertEquals(200, rawStatus("/accounts.html", "localhost:$port"))
        assertEquals(200, rawStatus("/fonts/barlow-400.woff2", "localhost:$port"))
        for (path in listOf("/dashboard", "/fonts/OFL-Barlow.txt", "/..%2fmgmt-key", "/nope.html")) {
            assertEquals(404, rawStatus(path, "localhost:$port"), path)
        }
        assertEquals(401, rawStatus("/api/accounts", "localhost:$port"), "the numbers still need the key")
    }

    /** `/statusline/{key}/(method:POST)` — how the router renders a route — as `POST /statusline/{key}`. */
    private fun routeRow(rendered: String): String {
        val method = Regex("\\(method:(\\w+)\\)").find(rendered)?.groupValues?.get(1) ?: "ANY"
        val path = rendered.replace(Regex("/?\\(method:\\w+\\)"), "").ifEmpty { "/" }
        return "$method $path"
    }

    /** Raw HTTP/1.1, so the Host line is exactly the one written here — a client library sets its
     *  own from the URL, and this arm is about what a REBINDING page's browser sends. A method with a
     *  body carries `{}`, so a route that reads one is asked as a client would ask it. */
    private fun rawStatus(path: String, host: String, bearer: String? = null, method: String = "GET"): Int {
        val body = if (method == "GET" || method == "HEAD") "" else "{}"
        val request = buildString {
            append("$method $path HTTP/1.1\r\nHost: $host\r\n")
            bearer?.let { append("Authorization: Bearer $it\r\n") }
            if (body.isNotEmpty()) append("Content-Type: application/json\r\nContent-Length: ${body.length}\r\n")
            append("Connection: close\r\n\r\n")
            append(body)
        }
        return Socket("127.0.0.1", port).use { socket ->
            socket.soTimeout = 10_000
            socket.getOutputStream().apply {
                write(request.toByteArray())
                flush()
            }
            socket.getInputStream().bufferedReader().readLine().split(" ")[1].toInt()
        }
    }
}
