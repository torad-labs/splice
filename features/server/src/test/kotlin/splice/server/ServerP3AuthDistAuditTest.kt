// Server mode P3 (docs/specs/server-mode.md, F13, F15, F16):
//   - F13 forward_auth (`GET /server/forward-auth`) admits admins and allowlisted emails/domains via key or cookie
//   - F15 client distribution (`download_url` in `GET /server/profile` and `GET /server/install` bootstrap script)
//   - F16 audit log (`<state>/server/audit.jsonl` + `GET /server/api/audit`) records admin actions with actor & target
package splice.server

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.topology.ServerClient
import splice.core.topology.ServerForwardAuth
import splice.core.util.LogSink
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path

internal class ServerP3AuthDistAuditTest {
    @TempDir lateinit var state: Path

    private val http = HttpClient.newHttpClient()
    private val clock = SetClock()
    private val rig = ServerRig(LogSink {}, clock)

    @AfterEach
    fun stop() {
        rig.close()
    }

    // GOOD TEST: it caught a real mistake (Nov 28 to Dec 28, 2026).
    @Test
    fun `forward_auth admits admins and allowlisted users via key or cookie and refuses others`() = runBlocking {
        val config = rig.config.copy(
            admins = listOf("ops@team.example"),
            forwardAuth = ServerForwardAuth(allow = listOf("ada@team.example", "@eng.example")),
        )
        rig.open(state, listOf(StandInHead(1)), config)
        val opsKey = rig.keyFor("ops@team.example")
        val adaKey = rig.keyFor("ada@team.example")
        val engKey = rig.keyFor("dev@eng.example")
        val guestKey = rig.keyFor("guest@other.example")

        val unauth = send("GET", "/server/forward-auth")
        assertEquals(401, unauth.statusCode())

        val denied = send("GET", "/server/forward-auth", "x-api-key" to guestKey)
        assertEquals(403, denied.statusCode())

        val okAdmin = send("GET", "/server/forward-auth", "Authorization" to "Bearer $opsKey")
        assertEquals(200, okAdmin.statusCode())
        assertEquals("ops@team.example", okAdmin.headers().firstValue("X-Splice-Person").orElse(""))
        assertEquals("true", okAdmin.headers().firstValue("X-Splice-Admin").orElse(""))

        val okCookie = send("GET", "/server/forward-auth", "Cookie" to "theme=dark; splice_forward_auth=$adaKey")
        assertEquals(200, okCookie.statusCode())
        assertEquals("ada@team.example", okCookie.headers().firstValue("X-Auth-Request-Email").orElse(""))
        assertEquals("false", okCookie.headers().firstValue("X-Splice-Admin").orElse(""))

        val okDomain = send("HEAD", "/server/forward-auth", "x-api-key" to engKey)
        assertEquals(200, okDomain.statusCode())
        assertEquals("dev@eng.example", okDomain.headers().firstValue("X-Splice-Person").orElse(""))
    }

    // GOOD TEST: it caught a real mistake (Nov 28 to Dec 28, 2026).
    @Test
    fun `a plaintext mirror cannot provide the executable installer`() = runBlocking {
        val config = rig.config.copy(client = ServerClient(downloadUrl = "http://mirror.example/splice"))
        rig.open(state, listOf(StandInHead(1)), config)
        val response = send("GET", "/server/install")
        assertEquals(409, response.statusCode())
        assertTrue(response.body().contains("HTTPS client download_url"))
    }

    // GOOD TEST: it caught a real mistake (Nov 28 to Dec 28, 2026).
    @Test
    fun `client distribution advertises download_url in profile and serves one-command install script`() = runBlocking {
        val config = rig.config.copy(
            client = ServerClient(minimum = "0.10.0", downloadUrl = "https://releases.team.example/splice"),
        )
        rig.open(state, listOf(StandInHead(1)), config)
        val key = rig.keyFor("ada@team.example")

        val profileRes = send("GET", "/server/profile", "x-api-key" to key)
        assertEquals(200, profileRes.statusCode())
        val profile = Json.parseToJsonElement(profileRes.body()).jsonObject
        val client = profile["client"]!!.jsonObject
        assertEquals("0.10.0", client["minimum"]!!.jsonPrimitive.content)
        assertEquals("https://releases.team.example/splice", client["download_url"]!!.jsonPrimitive.content)

        val scriptRes = send("GET", "/server/install")
        assertEquals(200, scriptRes.statusCode())
        val script = scriptRes.body()
        val host = "http://127.0.0.1:${rig.port}"
        val bin = Files.createDirectories(state.resolve("tools"))
        val destination = state.resolve("new bin")
        val log = state.resolve("joined")
        executable(bin.resolve("splice"), "exit 99")
        executable(
            bin.resolve("curl"),
            $$"""
            cat <<'INSTALL'
            set -euo pipefail
            [[ "$SPLICE_RELEASE_BASE_URL" == https://releases.team.example/splice ]]
            mkdir -p "$SPLICE_BIN_DIR"
            cat > "$SPLICE_BIN_DIR/splice" <<'CLI'
            #!/bin/sh
            if [ "$1" = version ]; then echo "splice $VERSION"; exit 0; fi
            echo "$*" >> "$JOIN_LOG"
            CLI
            chmod +x "$SPLICE_BIN_DIR/splice"
            INSTALL
            exit "$FETCH_STATUS"
            """.trimIndent(),
        )

        fun bootstrap(version: String, fetch: Int, unattended: String = "0", into: Path = destination): Int {
            val child = ProcessBuilder("sh", "-c", script).apply {
                environment().putAll(
                    mapOf(
                        "PATH" to "$bin:/usr/bin:/bin",
                        "SPLICE_BIN_DIR" to into.toString(),
                        "VERSION" to version,
                        "FETCH_STATUS" to fetch.toString(),
                        "JOIN_LOG" to log.toString(),
                        "SPLICE_NONINTERACTIVE" to unattended,
                    ),
                )
                redirectErrorStream(true)
            }.start()
            val output = child.inputStream.bufferedReader().use { it.readText() }
            val code = child.waitFor()
            assertTrue(code != 99, "used stale CLI: $output")
            return code
        }
        assertTrue(bootstrap("0.9.9", 0) != 0)
        // The download fails after printing a whole installer, into a folder no earlier run installed in: nothing of a
        // failed download may run.
        val untouched = state.resolve("failed bin")
        assertTrue(bootstrap("0.11.0", 22, into = untouched) != 0)
        assertTrue(Files.notExists(untouched), "a failed download was installed")
        assertTrue(Files.notExists(log), "a failed download joined the team")
        assertEquals(0, bootstrap("0.11.0", 0, "1"))
        assertEquals(0, bootstrap("0.11.0", 0, ""))
        assertTrue(Files.notExists(log))
        assertEquals(0, bootstrap("0.11.0", 0))
        assertEquals(listOf("login $host", "remote add $host"), Files.readAllLines(log))
    }

    private fun executable(path: Path, script: String) {
        Files.writeString(path, "#!/bin/sh\n$script\n")
        assertTrue(path.toFile().setExecutable(true))
    }

    @Test
    fun `audit log records admin key, person, team and budget changes and serves them on admin API`() = runBlocking {
        val config = rig.config.copy(admins = listOf("ops@team.example"))
        val mode = rig.open(state, listOf(StandInHead(1)), config)
        val opsKey = rig.keyFor("ops@team.example")

        val created = send(
            "POST",
            "/server/api/keys",
            "x-api-key" to opsKey,
            body = """{"person":"ada@team.example","name":"laptop"}""",
        )
        assertEquals(201, created.statusCode())
        val prefix = Json.parseToJsonElement(created.body()).jsonObject["prefix"]!!.jsonPrimitive.content
        assertEquals(200, send("DELETE", "/server/api/keys/$prefix", "x-api-key" to opsKey).statusCode())
        mode.personApi.set("ada@team.example", buildJsonObject { put("team", "core") })
        mode.teamApi.set("core", buildJsonObject { put("commands", Json.parseToJsonElement("""["claude-team"]""")) })
        mode.books.budgetApi.set(
            buildJsonObject {
                put("scope", "team")
                put("name", "core")
                put("daily_usd", 25.0)
            },
        )

        val auditRes = send("GET", "/server/api/audit?tail=20", "x-api-key" to opsKey)
        assertEquals(200, auditRes.statusCode())
        val entries = Json.parseToJsonElement(auditRes.body()).jsonObject["entries"]!!.jsonArray.map { it.jsonObject }
        val actions = entries.map { it["action"]!!.jsonPrimitive.content }
        assertEquals(listOf("key.create", "key.create", "key.revoke", "person.set", "team.set", "budget.set"), actions)
        assertEquals("ops@team.example", entries[1]["actor"]!!.jsonPrimitive.content)
        assertEquals("ops@team.example", entries[2]["actor"]!!.jsonPrimitive.content)
        val kinds = entries.map { it.getValue("actor_kind").jsonPrimitive.content }
        assertEquals(listOf("control", "user", "user", "control", "control", "control"), kinds)
    }

    @Test
    fun `a real admin named control is distinct from local control and old rows stay unchanged`(): Unit = runBlocking {
        val legacy = """{"ts":"2026-01-01T00:00:00Z","actor":"control","action":"key.create","target":"earlier"}"""
        val file = state.resolve("server/audit.jsonl")
        Files.createDirectories(file.parent)
        Files.writeString(file, "$legacy\n")
        rig.open(state, emptyList(), rig.config.copy(admins = listOf("control")))
        val admin = rig.keyFor("control")
        val issued = send(
            "POST",
            "/server/api/keys",
            "x-api-key" to admin,
            body = """{"person":"control","actor_kind":"control"}""",
        )
        assertEquals(201, issued.statusCode())
        val audit = send("GET", "/server/api/audit", "x-api-key" to admin)
        assertEquals(200, audit.statusCode())
        val rows = Json.parseToJsonElement(audit.body()).jsonObject.getValue("entries").jsonArray
        assertEquals(Json.parseToJsonElement(legacy), rows[0])
        assertTrue(rows.all { it.jsonObject.getValue("actor").jsonPrimitive.content == "control" })
        val sources = rows.drop(1).map { it.jsonObject.getValue("actor_kind").jsonPrimitive.content }
        assertEquals(listOf("control", "user"), sources)
        val newKey = Json.parseToJsonElement(issued.body()).jsonObject.getValue("key").jsonPrimitive.content
        assertTrue(admin !in audit.body() && newKey !in audit.body())
    }

    private fun send(
        method: String,
        path: String,
        vararg headers: Pair<String, String>,
        body: String? = null,
    ): HttpResponse<String> {
        val publisher = body?.let(HttpRequest.BodyPublishers::ofString) ?: HttpRequest.BodyPublishers.noBody()
        val builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:${rig.port}$path")).method(method, publisher)
        headers.forEach { (k, v) -> builder.header(k, v) }
        return http.send(builder.build(), HttpResponse.BodyHandlers.ofString())
    }
}
