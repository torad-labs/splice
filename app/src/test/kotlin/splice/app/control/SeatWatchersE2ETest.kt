// NEW: Dec 20, 2026 — what a person sees of the sessions and peers seatd runs, end to end, written before their
// watchers moved from a clock to seatd's events and kept passing after. A Claude Desktop session started through the
// installed process wrapper and seatd-pipe is listed by GET /api/sessions while it runs; a peer whose seat ends is
// revoked by the daemon with no one asking and leaves GET /api/peers; and POST /api/peers/prune removes a peer whose
// process ended and one whose seat is gone. The wrapper, the peer routes and the peer supervisor are the ones the
// daemon builds (DesktopAppMode, PeersWiring); seatd is a stand-in program on the PATH they are given, so nothing
// here reaches a seatd the machine runs.
package splice.app.control

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.app.control.api.ControlAudit
import splice.app.control.mount.ControlGuard
import splice.app.desktop.setup.DesktopFileRig
import splice.app.peer.PeersWiring
import splice.core.config.Knob
import splice.core.config.UserHome
import splice.core.failure.HeadVoice
import splice.core.topology.LaunchDoors
import splice.core.util.EnvReader
import splice.core.util.LogSink
import splice.head.admission.AdmissionErrorBody
import splice.http.ingress.HeapIngress
import splice.sessions.peer.store.PeerLabel
import splice.sessions.peer.store.PeerOwnerProcesses
import splice.sessions.peer.store.PeerRequest
import splice.sessions.peer.store.PeerStore
import splice.sessions.registry.ProcessEnvironment
import splice.sessions.registry.RouteOfPid
import splice.sessions.registry.SessionRegistry
import splice.storage.config.ConfigService
import splice.storage.config.MgmtKey
import splice.storage.config.StatePaths
import splice.storage.process.LaunchOwners
import splice.upstream.memory.JvmHeap
import java.net.Socket
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.util.UUID
import java.util.concurrent.TimeUnit

// why: the port the installed wrapper names as this machine's door; the stand-in session never dials it.
private const val DOOR_PORT = 4567

// why: a cold stand-in process and a first HTTP answer on a loaded worker stay well inside this.
private const val ARRIVAL_MS = 30_000L

// why: the daemon's peer watch must act on a seat's end within this, whether a clock or an event wakes it.
private const val SEAT_END_MS = 25_000L

// why: an event is acted on as it comes: the stand-in's tail and a JVM on a loaded worker take well under this. The
// supervisor's clock is 10 s, so meeting this needs the event.
private const val SEAT_EVENT_MS = 5_000L
private const val LOOK_MS = 50L

class SeatWatchersE2ETest {
    private val log = LogSink { }
    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun `a Desktop session started through the wrapper and seatd-pipe is listed while it runs`(@TempDir home: Path) =
        UserHome.within(home) {
            val rig = DesktopFileRig(home)
            rig.putIn(DOOR_PORT)
            val registry = Files.createDirectories(home.resolve("registry"))
            standInPipe(rig.pipe)
            standInClaude(Path.of(rig.words.first()))
            val session = UUID.randomUUID().toString()
            val desktop = startThroughWrapper(rig, home, registry, session)
            try {
                val pid = awaitRegistered(registry)
                val state = home.resolve("splice state")
                val environment = ProcessEnvironment(owners = LaunchOwners(state))
                val doors = LaunchDoors(emptyMap(), DOOR_PORT)
                val sessions = SessionRegistry(registry, RouteOfPid { environment.route(it, doors) { null } })
                listSessions(home, sessions) { rows ->
                    val row = rows.firstOrNull { it.text("session_id") == session }
                    assertNotNull(row, "the wrapper's session is not listed: $rows")
                    row!!
                    assertEquals("live", row.text("availability"), row.toString())
                    assertEquals("uds:/run/desktop-$pid.sock", row.text("address"), row.toString())
                    // Dec 20, 2026 (rewritten with the change): it writes through the door, so it is on the door. Before, with
                    // no launch record and no SPLICE=1, it read as direct: "unknown head".
                    assertEquals("door", row.text("route"), row.toString())
                    assertEquals("door", row.text("head"), row.toString())
                }
            } finally {
                desktop.descendants().forEach { it.destroyForcibly() }
                desktop.destroyForcibly()
                desktop.waitFor(ARRIVAL_MS, TimeUnit.MILLISECONDS)
            }
        }

    @Test
    fun `a peer whose seat ends is revoked with no one asking, and leaves the peer listing`(@TempDir tmp: Path) =
        seatEnds(SeatdStandIn(tmp), tmp)

    // seatd is not everyone's: one whose subscribe takes no --all answers a usage error, and the seats are listed.
    @Test
    fun `with a seatd that cannot subscribe to every seat, a seat's end still revokes its peer`(@TempDir tmp: Path) =
        seatEnds(SeatdStandIn(tmp, subscribes = false), tmp)

    private fun seatEnds(seatd: SeatdStandIn, tmp: Path) {
        val owner = standInOwner()
        try {
            seatd.seats("""[{"seat":"worker-seat","pid":${owner.pid()},"exited":false}]""")
            val wiring = PeersWiring(seatd.env)
            val store = wiring.store(log, emptySet())
            register(store, "cc-worker", owner.pid(), seat = "worker-seat")
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            try {
                val services = wiring.services(store, tmp.resolve("state"), "test.slice", scope, log)
                peerRoutes(tmp, wiring, store, services) { get, _ ->
                    assertTrue("cc-worker" in names(get("/api/peers")), "the seat's peer is listed while it runs")
                    seatd.seats("""[{"seat":"worker-seat","pid":${owner.pid()},"exited":true}]""")
                    seatd.event("""{"event":"exit","seat":"worker-seat","group":null,"pid":${owner.pid()}}""")
                    withTimeout(SEAT_END_MS) { while (store.get("cc-worker") != null) delay(LOOK_MS) }
                    assertFalse("cc-worker" in names(get("/api/peers")), "a peer whose seat ended is still listed")
                }
            } finally {
                scope.cancel()
            }
        } finally {
            owner.destroyForcibly().waitFor()
        }
    }

    // Dec 20, 2026 (added with the change): the daemon follows seatd's events, so a seat's end revokes its peer as
    // seatd says it, not at the supervisor's next 10 s tick.
    @Test
    fun `a peer is revoked as seatd says its seat ended, not at the next tick`(@TempDir tmp: Path) {
        val seatd = SeatdStandIn(tmp)
        val owner = standInOwner()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            seatd.seats("""[{"seat":"worker-seat","pid":${owner.pid()},"exited":false}]""")
            val wiring = PeersWiring(seatd.env)
            val store = wiring.store(log, emptySet())
            register(store, "cc-worker", owner.pid(), seat = "worker-seat")
            val services = wiring.services(store, tmp.resolve("state"), "test.slice", scope, log)
            runBlocking {
                // the subscription is held: the routes read the seats from it
                withTimeout(ARRIVAL_MS) { while (services.seats?.liveSeatNames() == null) delay(LOOK_MS) }
                seatd.seats("""[{"seat":"worker-seat","pid":${owner.pid()},"exited":true}]""")
                seatd.event("""{"event":"exit","seat":"worker-seat","group":null,"pid":${owner.pid()}}""")
                withTimeout(SEAT_EVENT_MS) { while (store.get("cc-worker") != null) delay(LOOK_MS) }
            }
        } finally {
            scope.cancel()
            owner.destroyForcibly().waitFor()
        }
    }

    @Test
    fun `prune removes a peer whose process ended and a peer whose seat is gone`(@TempDir tmp: Path) {
        val seatd = SeatdStandIn(tmp)
        val ended = standInOwner()
        val running = standInOwner()
        try {
            seatd.seats("""[{"seat":"kept-seat","pid":${running.pid()},"exited":false}]""")
            val wiring = PeersWiring(seatd.env)
            val store = wiring.store(log, emptySet())
            register(store, "cc-ended", ended.pid(), seat = null)
            register(store, "cc-seatless", running.pid(), seat = "gone-seat")
            register(store, "cc-kept", running.pid(), seat = "kept-seat")
            ended.destroyForcibly().waitFor()
            val services = splice.sessions.peercontrol.PeerServices()
            peerRoutes(tmp, wiring, store, services) { get, post ->
                val pruned = json.parseToJsonElement(post("/api/peers/prune", "{}")).jsonObject
                val retired = pruned.getValue("retired").jsonArray.map { it.jsonPrimitive.content }.toSet()
                assertEquals(setOf("cc-ended", "cc-seatless"), retired, pruned.toString())
                val listed = names(get("/api/peers"))
                assertFalse("cc-ended" in listed || "cc-seatless" in listed, listed.toString())
                assertTrue("cc-kept" in listed, "a peer whose seat runs is kept: $listed")
            }
        } finally {
            ended.destroyForcibly()
            running.destroyForcibly().waitFor()
        }
    }

    /** A Claude Code process a peer is owned by: a shell waiting on its input. Not `sleep`, which splice reads as an
     *  orphaned helper and never takes for an owner. */
    private fun standInOwner(): Process = ProcessBuilder("/bin/sh", "-c", "read line").start()

    /** seatd-pipe as the wrapper runs it: its own flags, then the program it hosts, which it runs in its place. */
    private fun standInPipe(pipe: Path) = script(
        pipe,
        "while [ \$# -gt 0 ]; do case \"\$1\" in --program|--harness-map|--extra-settings|--group) shift 2 ;; " +
            "*) break ;; esac; done\nexec \"\$@\"\n",
    )

    /** Claude Code as Desktop's Code tab runs it: it registers its session the way Claude Code does, then runs. */
    private fun standInClaude(claude: Path) = script(
        claude,
        "now=\$(date +%s)000\n" +
            "printf '{\"pid\":%s,\"sessionId\":\"%s\",\"updatedAt\":%s," +
            "\"messagingSocketPath\":\"/run/desktop-%s.sock\"," +
            "\"version\":\"2.1.0\",\"kind\":\"interactive\"}' \$\$ \"\$TEST_SESSION\" \"\$now\" \$\$ " +
            "> \"\$TEST_REGISTRY/.\$\$\"\nmv \"\$TEST_REGISTRY/.\$\$\" \"\$TEST_REGISTRY/\$\$.json\"\nexec sleep 600\n",
    )

    private fun script(file: Path, body: String) {
        Files.createDirectories(file.parent)
        Files.writeString(file, "#!/bin/sh\n$body")
        check(file.toFile().setExecutable(true))
    }

    /** The wrapper run as Claude Desktop runs it for a Code-tab session on this machine's door. */
    private fun startThroughWrapper(rig: DesktopFileRig, home: Path, registry: Path, session: String): Process =
        ProcessBuilder(listOf(rig.launch.toString()) + rig.words).directory(home.toFile())
            .redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).apply {
                environment().clear()
                environment().putAll(
                    mapOf(
                        "HOME" to home.toString(),
                        "XDG_CONFIG_HOME" to home.resolve("config").toString(),
                        "SPLICE_STATE_DIR" to rig.state.toString(),
                        "PATH" to "/usr/bin:/bin",
                        "ANTHROPIC_BASE_URL" to "http://127.0.0.1:$DOOR_PORT/door",
                        "CLAUDE_CODE_PROVIDER_MANAGED_BY_HOST" to "1",
                        "CLAUDE_CODE_ENTRYPOINT" to "claude-desktop-3p",
                        "TEST_REGISTRY" to registry.toString(),
                        "TEST_SESSION" to session,
                    ),
                )
            }.start()

    private fun awaitRegistered(registry: Path): Long = runBlocking {
        withTimeout(ARRIVAL_MS) {
            var pid: Long? = null
            while (pid == null) {
                pid = Files.list(registry).use { files ->
                    files.map { it.fileName.toString() }.filter { it.endsWith(".json") }.findFirst().orElse(null)
                }?.removeSuffix(".json")?.toLong()
                if (pid == null) delay(LOOK_MS)
            }
            pid
        }
    }

    /** GET /api/sessions through a real control plane over [sessions], its rows handed to [check]. */
    private fun listSessions(home: Path, sessions: SessionRegistry, check: (List<JsonObject>) -> Unit) {
        val paths = StatePaths(baseOverride = home.resolve("control state"))
        val mgmt = MgmtKey(paths)
        val control = controlServerFor(
            port = 0,
            heads = emptyMap(),
            config = ConfigService(paths),
            runtime = ControlRuntime(sessions = sessions),
            auth = ControlAuth(mgmtKey = mgmt, log = log),
        )
        runBlocking { control.start() }
        val client = HttpClient(CIO)
        try {
            runBlocking {
                withTimeout(ARRIVAL_MS) {
                    val port = control.listeningPort
                    while (runCatching { Socket("127.0.0.1", port).close() }.isFailure) delay(LOOK_MS)
                    val body = client.get("http://127.0.0.1:$port/api/sessions") {
                        header("Authorization", "Bearer ${mgmt.get()}")
                    }.bodyAsText()
                    check(json.parseToJsonElement(body).jsonObject.getValue("sessions").jsonArray.map { it.jsonObject })
                }
            }
        } finally {
            client.close()
            control.stop()
        }
    }

    /** The peer routes as the daemon mounts them, over [store] and [services], read with the management key. */
    private fun peerRoutes(
        tmp: Path,
        wiring: PeersWiring,
        store: PeerStore,
        services: splice.sessions.peercontrol.PeerServices,
        test: suspend (get: suspend (String) -> String, post: suspend (String, String) -> String) -> Unit,
    ) = testApplication {
        val key = MgmtKey(StatePaths(baseOverride = tmp.resolve("control")))
        val registry = SessionRegistry(Files.createDirectories(tmp.resolve("registry")), RouteOfPid { _ -> error("") })
        val mount = wiring.mount(store, registry, guard(key, store), log) { services }
        application { routing { mount.register(this) } }
        val bearer = "Bearer ${key.get()}"
        test(
            { path -> client.get(path) { header("Authorization", bearer) }.bodyAsText() },
            { path, body ->
                client.post(path) {
                    header("Authorization", bearer)
                    header("Content-Type", "application/json")
                    setBody(body)
                }.bodyAsText()
            },
        )
    }

    private fun guard(key: MgmtKey, store: PeerStore) = ControlGuard(
        key,
        ControlAudit(log),
        log,
        HeapIngress(
            JvmHeap.budget,
            { Knob.MAX_REQUEST_BYTES.count().toInt() },
            AdmissionErrorBody(HeadVoice("splice", loginCommand = null)),
            readIdleMs = { Knob.INGRESS_READ_IDLE_MS.count() },
        ),
        peers = store,
    )

    /** A Claude Code peer with its own inbox, owned by [pid], bound to [seat] when one is named. */
    private fun register(store: PeerStore, name: String, pid: Long, seat: String?) = runBlocking {
        val owner = checkNotNull(PeerOwnerProcesses().capture(pid)) { "no identity for $pid" }
        val request = PeerRequest(
            name = name,
            cwd = "/",
            sendTo = listOf("*"),
            owner = owner,
            nativeInbox = true,
            harness = "claude-code",
            label = PeerLabel(seat, seat),
        )
        store.register(request, emptySet())
        assertNotNull(store.get(name), "$name was not registered")
    }

    private fun names(body: String): Set<String> =
        json.parseToJsonElement(body).jsonObject.getValue("peers").jsonArray
            .mapNotNull { it.jsonObject["name"]?.jsonPrimitive?.content }.toSet()

    private fun JsonObject.text(key: String): String? = this[key]?.jsonPrimitive?.content
}

/** seatd as its CLI answers: `list` from a file the test writes, `subscribe` a line per event the test appends, until
 *  its standard input closes. A `seatd-pipe` beside it makes it an install SeatdOnMachine takes. */
private class SeatdStandIn(root: Path, subscribes: Boolean = true) {
    private val bin = Files.createDirectories(root.resolve("seatd bin"))
    private val seats = bin.resolve("seats.json")
    private val events = bin.resolve("events.jsonl")
    private val home = Files.createDirectories(root.resolve("home"))
    private val vars = mapOf(
        "HOME" to home.toString(),
        "XDG_CONFIG_HOME" to Files.createDirectories(root.resolve("config")).toString(),
        "PATH" to bin.toString(),
    )
    val env = EnvReader { vars[it] }

    init {
        Files.writeString(events, "")
        val seatd = bin.resolve("seatd")
        Files.writeString(
            seatd,
            """
                #!/bin/sh
                PATH=/usr/bin:/bin
                dir=${'$'}(dirname "${'$'}0")
                case "${'$'}1" in
                  list) printf '{"ok":true,"command":"list","result":{"seats":%s}}\n' \
                    "${'$'}(cat "${'$'}dir/seats.json")" ;;
                  subscribe${if (subscribes) "" else "-not-in-this-seatd"})
                    printf '{"ok":true,"command":"subscribe","result":{"subscribed":true,"scope":"all"}}\n'
                    tail -n +1 -f "${'$'}dir/events.jsonl" &
                    tailer=${'$'}!
                    cat >/dev/null
                    kill ${'$'}tailer ;;
                  *) printf '{"ok":false,"reason":"not in this stand-in"}\n'; exit 2 ;;
                esac
            """.trimIndent() + "\n",
        )
        check(seatd.toFile().setExecutable(true))
        val pipe = Files.writeString(bin.resolve("seatd-pipe"), "#!/bin/sh\nexit 0\n")
        check(pipe.toFile().setExecutable(true))
    }

    fun seats(list: String) {
        Files.writeString(seats.resolveSibling("seats.json.tmp"), list)
        Files.move(seats.resolveSibling("seats.json.tmp"), seats, java.nio.file.StandardCopyOption.ATOMIC_MOVE)
    }

    fun event(line: String) {
        Files.writeString(events, line + "\n", StandardOpenOption.APPEND)
    }
}
