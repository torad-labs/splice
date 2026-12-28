// NEW: V4-131 — every team and project route answers THROUGH A REAL ControlServer over HTTP with the
// mgmt key. TeamsRoutesTest and ProjectsRoutesTest prove the payloads; this proves the routing lines
// and the `teams` property ControlPlane assigns: delete a routing line and its route answers 404 here,
// by name. It also pins what must NOT be routed: there is no GET /api/teams/{id} (FEATURES.md 6.1).
package splice.app.control

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.expectSuccess
import io.ktor.client.request.header
import io.ktor.client.request.request
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpMethod
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.double
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.accounts.pool.HeadAccountPoolSource
import splice.accounts.pool.HeadAccountPoolView
import splice.accounts.pool.HeadAccountView
import splice.core.auth.ClientAuthProvider
import splice.core.head.Head
import splice.core.head.HeadHealth
import splice.core.model.ModelCatalog
import splice.core.model.ModelEntry
import splice.core.model.ModelRates
import splice.core.perf.SESSION_TAG_CHARS
import splice.core.session.ActivityAction
import splice.core.topology.DOOR_SEGMENT
import splice.core.util.WallClock
import splice.diagnostics.logs.LogFileSource
import splice.head.compact.CompactStats
import splice.sessions.activity.MessageEdge
import splice.sessions.teams.Team
import splice.sessions.teams.TeamSlot
import splice.sessions.teams.TeamStore
import splice.storage.config.ConfigService
import splice.storage.config.MgmtKey
import splice.storage.config.StatePaths
import splice.storage.io.AsyncFileIo
import splice.usage.quota.HeadUsageSource
import splice.usage.quota.UsageView
import splice.usage.sources.CompactStatsSource
import splice.usage.testing.PerfRowsFixture
import java.net.Socket
import java.net.URLEncoder
import java.nio.file.Files
import java.nio.file.Path

private const val TIMEOUT_MS = 10_000L
private const val POLL_MS = 20L
private const val HOUR_MS = 3_600_000L

/** One request: method, path, body (null = none), and whether to send the mgmt key. */
private fun interface TeamsCall {
    suspend operator fun invoke(method: HttpMethod, path: String, body: String?, authorized: Boolean): HttpResponse
}

class TeamsRoutesWiringTest {

    @TempDir
    lateinit var temp: Path

    // why: a session records its cwd as the OS resolves it, and a Mac's temp folder is under /var, a link to
    // /private/var. The repo is probed only under a trusted root, which the OS temp folder is on Linux (/tmp) and
    // not on a Mac, so the config names it.
    private val tmp: Path by lazy { temp.toRealPath() }

    private val rig by lazy { TeamRig(tmp) }

    private fun serve(
        wired: Boolean,
        store: TeamStore = rig.store,
        heads: Map<String, ManagedHead> = emptyMap(),
        providers: List<GatewayBooks> = emptyList(),
        test: suspend (TeamsCall) -> Unit,
    ) {
        val paths = StatePaths(baseOverride = tmp.resolve("state"))
        val mgmt = MgmtKey(paths)
        val control = controlServerFor(
            port = 0,
            // bound by the OS at start and read back below: no lease-then-bind window
            heads = heads,
            config = ConfigService(paths, headOverrides = mapOf("statuslineGitRoots" to tmp.toString())),
            runtime = ControlRuntime(sessions = rig.registry),
            auth = ControlAuth(mgmtKey = mgmt, log = { }),
        )
        if (wired) {
            control.fixture.teams = store
            control.fixture.activity = rig.stores
            control.fixture.turnStatistics = paths
            control.fixture.gatewayBooks = GatewayBooksSource { providers }
        }
        runBlocking { control.start() }
        val port = control.listeningPort
        val client = HttpClient(CIO) { expectSuccess = false }
        try {
            runBlocking {
                withTimeout(TIMEOUT_MS) {
                    while (runCatching { Socket("127.0.0.1", port).close() }.isFailure) delay(POLL_MS)
                    test { method, path, body, authorized ->
                        client.request("http://127.0.0.1:$port$path") {
                            this.method = method
                            if (authorized) header("Authorization", "Bearer ${mgmt.get()}")
                            header("Idempotency-Key", "wiring")
                            body?.let { setBody(it) }
                        }
                    }
                }
            }
        } finally {
            client.close()
            control.stop()
        }
    }

    @Test
    fun `every team and project route is routed, guarded, and answers its payload`() {
        val team = """{"name":"atlas","repo":"${rig.repo}","slots":[{"id":"b1","role":"builder","head":"codex"}]}"""
        // a project is a git repo splice can see: the team's folder has to be one
        Files.createDirectories(rig.repo.resolve(".git"))
        serve(wired = true) { call ->
            val created = call(HttpMethod.Put, "/api/teams", team, true)
            assertEquals(201, created.status.value, created.bodyAsText())
            val id = rig.json(created.bodyAsText()).getValue("id").jsonPrimitive.content
            val again = call(HttpMethod.Put, "/api/teams", team, true)
            assertEquals(200, again.status.value, "the Idempotency-Key header reaches the store: no second team")
            // a project is addressed by the id its row carries
            val listed = rig.json(call(HttpMethod.Get, "/api/projects", null, true).bodyAsText())
            val projectId = listed.getValue("projects").jsonArray.single().jsonObject.getValue("id")
                .jsonPrimitive.content
            val project = "/api/projects/" + URLEncoder.encode(projectId, Charsets.UTF_8)
            val routes = listOf(
                Triple(HttpMethod.Get, "/api/teams", null),
                Triple(HttpMethod.Put, "/api/teams/$id", team),
                Triple(HttpMethod.Put, "/api/teams/$id/sessions", """{"bindings":{"b1":"$BUILDER"}}"""),
                Triple(HttpMethod.Put, "/api/teams/$id/slots/b1/instructions", """{"instructions":"be terse"}"""),
                Triple(HttpMethod.Get, "/api/teams/$id/chat?day=2026-09-18", null),
                Triple(HttpMethod.Get, "/api/teams/$id/activity?day=2026-09-18", null),
                Triple(HttpMethod.Get, "/api/teams/$id/economics", null),
                Triple(HttpMethod.Get, "/api/projects", null),
                Triple(HttpMethod.Get, "$project/files", null),
                Triple(HttpMethod.Post, "/api/teams/$id/archive", null),
            )
            for ((method, path, body) in routes) {
                val reply = call(method, path, body, true)
                assertEquals(200, reply.status.value, "${method.value} $path: ${reply.bodyAsText()}")
                assertEquals(401, call(method, path, body, false).status.value, "${method.value} $path is guarded")
            }
            val composite = call(HttpMethod.Get, "/api/teams/$id", null, true)
            assertEquals(404, composite.status.value, "no composite team read (6.1)")
        }
    }

    @Test
    fun `gateway economics follows a rebound member across providers without charging the plan`() {
        val now = System.currentTimeMillis()
        var joined = now - 8 * HOUR_MS
        val store = TeamStore(tmp.resolve("gateway.json"), WallClock { joined })
        val slot = TeamSlot("b1", "builder", DOOR_SEGMENT, model = "claude-plan--start", session = OLD_BUILDER)
        val team = store.upsert(Team(name = "atlas", slots = listOf(slot)))
        joined = now - HOUR_MS
        store.bind(team.id, mapOf("b1" to BUILDER))
        val plan = provider(
            "providers.plan",
            "chatgpt-oauth",
            "start",
            1.0,
            turn(now - 7 * HOUR_MS, OLD_BUILDER.take(SESSION_TAG_CHARS), "start"),
            turn(now - 2 * HOUR_MS, BUILDER, "start"), // before joining: plan windows only
            turn(now - 1, BUILDER, "start"),
        )
        val key = provider(
            "metered",
            "api-key",
            "next",
            2.0,
            turn(now, BUILDER, "next"),
            turn(now, BUILDER.dropLast(1) + "9", "next"), // same short tag, different full session
            turn(now, BUILDER, "next", local = true),
        )
        serve(wired = true, store = store, providers = listOf(plan, key)) { call ->
            val reply = call(HttpMethod.Get, "/api/teams/${team.id}/economics", null, true)
            assertEquals(200, reply.status.value, reply.bodyAsText())
            val row = rig.json(reply.bodyAsText()).getValue("slots").jsonArray.single().jsonObject
            assertEquals("3", row.getValue("turns").jsonPrimitive.content)
            assertEquals("2", row.getValue("plan_turns").jsonPrimitive.content)
            assertEquals("1", row.getValue("priced_moved_turns").jsonPrimitive.content)
            assertEquals(
                rig.json("""{"input":2100000,"cache_read":600000,"cache_write":300000,"output":300000}"""),
                row.getValue("tokens"),
            )
            // Only the key's $2.50 is spend. The week's API value includes two $1.80 plan turns as well.
            assertEquals(2.5, row.getValue("cost_usd").jsonPrimitive.double, 1e-9)
            assertEquals(6.1, row.getValue("week").jsonObject.getValue("cost_usd").jsonPrimitive.double, 1e-9)
            assertEquals(
                listOf(
                    rig.json("""{"window":"5h","head":"providers.plan","account":"work","turns":2,"tokens":2200000}"""),
                    rig.json("""{"window":"7d","head":"providers.plan","account":"work","turns":3,"tokens":3300000}"""),
                ),
                row.getValue("plan_windows").jsonArray,
            )
        }
    }

    @Test
    fun `a former gateway member and legacy members keep their histories with shared books counted once`() {
        val team = rig.team()
        val slot = TeamSlot("review", "reviewer", DOOR_SEGMENT, model = "claude-pool--start", session = OUTSIDER)
        rig.store.upsert(team.copy(slots = team.slots + slot))
        rig.store.upsert(team) // the reviewer's history stays on the team
        val shared = provider(
            "codex",
            "api-key",
            "next",
            2.0,
            turn(AT, OLD_BUILDER.take(SESSION_TAG_CHARS), "start"),
            turn(AT, BUILDER, "start"),
            turn(AT, OUTSIDER, "next"),
        )
        val legacy = provider("claude", "api-key", "start", 1.0, turn(AT, LEAD, "start"))
        val work = HeadAccountView("work", primary = true, selected = true, available = true, plan = "pro")
        val pool = provider("pool", "api-key", "start", 1.0, turn(AT, OUTSIDER, "start")).copy(
            accounts = HeadAccountPoolSource { HeadAccountPoolView("work", listOf(work), null) },
        )
        // Both legacy commands priced "start". The gateway uses the shared file but a different catalog.
        val heads = mapOf("claude" to legacyHead(legacy), "codex" to legacyHead(shared.copy(billing = legacy.billing)))
        serve(wired = true, heads = heads, providers = listOf(shared, pool)) { call ->
            val reply = call(HttpMethod.Get, "/api/teams/${team.id}/economics", null, true)
            val rows = rig.json(reply.bodyAsText())
            val lead = rig.find(rows, "slots", "slot", "lead")
            val builder = rig.find(rows, "slots", "slot", "b1")
            val left = rig.find(rows, "slots", "slot", "review")
            assertEquals(1.8, lead.getValue("cost_usd").jsonPrimitive.double, 1e-9)
            assertEquals(3.6, builder.getValue("cost_usd").jsonPrimitive.double, 1e-9)
            assertEquals("2", left.getValue("turns").jsonPrimitive.content)
            assertEquals("1", left.getValue("plan_turns").jsonPrimitive.content)
            assertEquals(2.5, left.getValue("cost_usd").jsonPrimitive.double, 1e-9)
        }
    }

    private fun turn(at: Long, session: String, model: String, local: Boolean = false): String {
        val id = if (session.length > SESSION_TAG_CHARS) ""","session_id":"$session"""" else ""
        val step = if (local) ""","local_step":1""" else ""
        return """{"ts":$at,"outcome":"ok","session":"${session.take(SESSION_TAG_CHARS)}"$id$step,""" +
            """"model":"$model","account":"work","in_tokens":1000000,"cached_tokens":200000,""" +
            """"cache_write_tokens":100000,"out_tokens":100000}"""
    }

    private fun provider(key: String, auth: String, model: String, input: Double, vararg turns: String): GatewayBooks {
        val file = Files.writeString(tmp.resolve("$key.jsonl"), turns.joinToString("\n", postfix = "\n"))
        val rates = ModelRates(input = input, cacheRead = 0.5, output = 6.0, cacheWrite = 4.0)
        val row = ModelEntry(model, contextWindow = 2_000_000L, rates = rates)
        val name = key.removePrefix("providers.")
        return GatewayBooks(
            provider = name,
            key = key,
            sources = HeadSources(
                usage = HeadUsageSource { UsageView(0, 0, null) },
                compact = CompactStatsSource(CompactStats(tmp.resolve("$key-compact.jsonl"))),
                logs = LogFileSource(tmp.resolve("daemon.log")),
                perfRows = PerfRowsFixture.open(file),
            ),
            usageWarning = UsageWarningSource { UsageWarning(80, 0) },
            billing = GatewayBilling(auth, null, ModelCatalog("claude-$name--", listOf(row), row.contextWindow)),
        )
    }

    private fun legacyHead(book: GatewayBooks) = ManagedHead(
        head = object : Head {
            override val key = book.key
            override val label = key
            override val port = 0
            override suspend fun start() = Unit
            override suspend fun stop() = Unit
            override fun healthSnapshot() = HeadHealth(true, true, port, "test")
        },
        auth = ClientAuthProvider(book.key),
        sources = book.sources,
        usageWarning = book.usageWarning,
        statusline = StatuslineContext(catalog = book.billing.catalog),
    )

    /** RED before V4-249: the day was a UTC date, so in Chicago the board turned over at 19:00 CDT and a
     *  read of the evening lost everything before UTC midnight. The console now sends its local day's
     *  bounds, and both halves come back. V4-285: the rows straddle UTC midnight with the stores' clock
     *  moved across it, as a live daemon's is, so each half lands in its own UTC day file. */
    @Test
    fun `a range read returns a local day that spans two UTC dates, both halves`() {
        val from = 1_789_621_200_000L // 2026-09-17T05:00Z: midnight of Sep 17 in Chicago (CDT)
        val to = from + 24 * HOUR_MS
        val beforeUtcMidnight = from + 18 * HOUR_MS // 18:00 CDT, 23:00Z on the 17th
        val afterUtcMidnight = from + 20 * HOUR_MS // 20:00 CDT, 01:00Z on the 18th
        val team = rig.team()
        rig.now = beforeUtcMidnight
        rig.stores.edges.record(MessageEdge(LEAD, "uds:/run/2.sock", beforeUtcMidnight, "toolu_a"))
        rig.stores.activity.label(LEAD, "claude", ActivityAction("Evening"), beforeUtcMidnight)
        AsyncFileIo.drain()
        rig.now = afterUtcMidnight
        rig.stores.edges.record(MessageEdge(LEAD, "uds:/run/2.sock", afterUtcMidnight, "toolu_b"))
        rig.stores.edges.record(MessageEdge(LEAD, "uds:/run/2.sock", to, "toolu_c"))
        rig.stores.activity.label(LEAD, "claude", ActivityAction("Night"), afterUtcMidnight)
        AsyncFileIo.drain()
        val both = listOf(beforeUtcMidnight, afterUtcMidnight).map(Long::toString)
        serve(wired = true) { call ->
            for ((panel, rows) in listOf("chat" to "messages", "activity" to "entries")) {
                val reply = call(HttpMethod.Get, "/api/teams/${team.id}/$panel?from=$from&to=$to", null, true)
                val body = rig.json(reply.bodyAsText())
                val ats = body.getValue(rows).jsonArray.map { it.jsonObject.getValue("at").jsonPrimitive.content }
                assertEquals(both, ats, "$panel: the local day's two halves, and nothing at its end")
            }
        }
    }

    @Test
    fun `the sessions rows carry the bound team, and an unwired store is a named 503`() {
        val team = rig.team()
        serve(wired = true) { call ->
            val rows = rig.json(call(HttpMethod.Get, "/api/sessions", null, true).bodyAsText())
            val builder = rig.find(rows, "sessions", "session_id", BUILDER)
            assertEquals(team.name, builder.getValue("team_name").jsonPrimitive.content)
        }
        serve(wired = false) { call ->
            val reply = call(HttpMethod.Get, "/api/teams", null, true)
            assertEquals(503, reply.status.value)
            assertEquals("""{"error":"the team store is not wired into this control plane"}""", reply.bodyAsText())
        }
    }
}
