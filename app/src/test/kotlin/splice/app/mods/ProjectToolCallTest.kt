// A trusted project's tools as the model calls them: the session is verified when its request is offered the tools, and
// a call that offer led to runs for that project, however the request looks by the time the call is made. Only Claude
// Code's own folder trust, withdrawn, stops it. A restart of splice, or of the mod, only makes the call wait.
package splice.app.mods

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.app.control.ControlAuth
import splice.app.control.ControlServer
import splice.app.control.controlServerFor
import splice.app.control.engine.ControlRouteClaims
import splice.app.control.fixture
import splice.core.testing.TestPorts
import splice.core.util.LogSink
import splice.core.util.WallClock
import splice.desktop.ProjectRegistration
import splice.harness.agent.AgentOfferedTool
import splice.harness.agent.AgentSession
import splice.harness.agent.AgentToolAnswer
import splice.harness.agent.ProjectIdentity
import splice.head.port.VerifiedProject
import splice.modeshost.DaemonModes
import splice.modeshost.ModeBoot
import splice.modeshost.ModeTools
import splice.modeshost.PROJECT_CALL_PATH
import splice.modeshost.ProjectToolCall
import splice.modeshost.ProjectTools
import splice.mods.ModProjects
import splice.mods.ProjectTrust
import splice.mods.run.ModRunner
import splice.storage.config.ConfigService
import splice.storage.config.MgmtKey
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

class ProjectToolCallTest {
    @TempDir
    lateinit var temp: Path

    private val http = HttpClient.newHttpClient()
    private val log = CopyOnWriteArrayList<String>()
    private val now = AtomicLong(1_000L)
    private var verified: VerifiedProject? = null
    private var together: CountDownLatch? = null
    private val home get() = temp.resolve("home").toRealPath()
    private val project get() = temp.resolve("harbor").toRealPath()
    private val session
        get() = AgentSession("s1", "$project", "claude", "opus", "door", ProjectIdentity { verified })

    @BeforeEach
    fun trustedProject() {
        Files.createDirectory(temp.resolve("home"))
        Files.setPosixFilePermissions(home, PosixFilePermissions.fromString("rwx------"))
        Files.createDirectory(temp.resolve("harbor"))
        toolkit("pong")
        trust(true)
        verified = VerifiedProject(project, "folder")
    }

    @Test
    fun `an offered tool answers after its request can no longer be verified, until the folder's trust is withdrawn`() =
        served { daemon ->
            val ping = daemon.ping()

            verified = null
            assertEquals(PONG, ping.call())
            now.addAndGet(IDLE_MS)
            assertEquals(PONG, ping.call(), "a turn longer than the idle window")

            trust(false)
            val refused = ping.call()
            assertTrue(refused.error && "no longer trusts harbor" in refused.text, refused.text)
            assertTrue(log.any { "refused $PING" in it }, log.toString())
        }

    // GOOD TEST: it caught a real mistake (Nov 28 to Dec 28, 2026).
    @Test
    fun `a call made in an answer splice finishes after a restart runs once, on the next daemon`() = served { old ->
        val ping = old.ping()
        val runs = temp.resolve("runs")
        val port = TestPorts.reserve()
        old.handOver(port)

        val answer = async(Dispatchers.IO) { ping.call(runs) }
        served(port) { assertEquals(PONG, answer.await()) }

        assertEquals(1, Files.readAllLines(runs).size)
    }

    @Test
    fun `a call asked for again runs once, however many other calls came between`() {
        val port = TestPorts.reserve()
        served(port) { daemon ->
            daemon.ping()
            val runs = temp.resolve("runs")
            val lost = handedOver("lost", project, buildJsonObject { put("runs", "$runs") })
            val answered = daemon.handed(port, lost)
            assertEquals("""{"text":"pong","error":false}""", answered)

            repeat(CALLS_BETWEEN) { daemon.handed(port, handedOver("other-$it", home, JsonObject(emptyMap()))) }

            assertEquals(answered, daemon.handed(port, lost))
            assertEquals(1, Files.readAllLines(runs).size)
        }
    }

    @Test
    fun `a call its mod has begun is answered when splice hands over meanwhile`() = served { old ->
        val ping = old.ping()
        val runs = temp.resolve("runs")
        val release = temp.resolve("release")
        val port = TestPorts.reserve()
        val answer = async(Dispatchers.IO) { ping.call(runs, release) }
        old.rig.eventually { true.takeIf { Files.exists(runs) } }

        old.handOver(port)
        served(port) {
            Files.writeString(release, "")
            assertEquals(PONG, answer.await())
        }

        assertEquals(1, Files.readAllLines(runs).size)
    }

    @Test
    fun `a tool offered before its mod changed is answered by the changed mod`() = served { daemon ->
        val before = daemon.ping()
        assertEquals(PONG, before.call())

        toolkit("pong again")
        daemon.rig.eventually { true.takeIf { daemon.ping().call().text == "pong again" } }

        assertEquals(AgentToolAnswer("pong again", false), before.call())
    }

    @Test
    fun `requests in a project with no TypeScript mod do not each wait for a look at its folder`() {
        assertTrue(project.resolve(".splice/mods/toolkit").toFile().deleteRecursively())
        served { daemon ->
            assertEquals(emptyList<String>(), daemon.offered())
            val started = System.nanoTime()
            repeat(STEPS) { assertEquals(emptyList<String>(), daemon.offered()) }
            val waited = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)
            assertTrue(waited < STEPS * FOLDER_LOOK_MS / 2, "$STEPS requests waited $waited ms")
        }
    }

    @Test
    fun `the first request after a project idled out is offered its tools`() = served { daemon ->
        daemon.ping()
        now.addAndGet(IDLE_MS)
        daemon.rig.eventually { true.takeIf { daemon.withdrawn() } }
        assertEquals(listOf(PING), daemon.offered())
    }

    @Test
    fun `a project let go for newer ones stops its mod`() {
        val others = List(FOLDER_LIMIT) { emptyProject("other-$it") }
        trust(true, others)
        val port = TestPorts.reserve()
        val runs = temp.resolve("runs")
        served(port) { daemon ->
            daemon.ping()
            daemon.handed(port, handedOver("first", project, buildJsonObject { put("runs", "$runs") }))
            val mod = ProcessHandle.of(Files.readString(runs).trim().toLong()).orElseThrow()
            for (other in others.dropLast(1)) {
                verified = VerifiedProject(other, "folder")
                daemon.offered()
            }

            now.addAndGet(IDLE_MS)
            verified = VerifiedProject(others.last(), "folder")
            daemon.offered()

            assertTrue(daemon.rig.eventually { true.takeIf { !mod.isAlive } }, "the dropped project's mod ended")
        }
    }

    @Test
    fun `a project asked for again as it is let go is offered its tools`() {
        val newcomers = List(EVICTIONS) { emptyProject("new-$it") }
        val others = List(FOLDER_LIMIT - 1) { emptyProject("other-$it") }
        trust(true, others + newcomers)
        served { daemon ->
            for (newcomer in newcomers) {
                others.forEach { daemon.offeredIn(it) }
                daemon.rig.eventually { true.takeIf { daemon.offeredIn(project) == listOf(PING) } }
                now.addAndGet(IDLE_MS)

                val again = async(Dispatchers.IO) { daemon.offeredIn(project) }
                val fresh = async(Dispatchers.IO) { daemon.offeredIn(newcomer) }
                awaitAll(again, fresh)

                daemon.rig.eventually { true.takeIf { daemon.offeredIn(project) == listOf(PING) } }
            }
        }
    }

    @Test
    fun `two worktrees of one repository first used together are served as one project`() {
        assertTrue(project.resolve(".splice").toFile().deleteRecursively())
        val worktrees = listOf("alpha", "beta").map { name ->
            val worktree = Files.createDirectory(temp.resolve(name)).toRealPath()
            val git = Files.createDirectories(project.resolve(".git/worktrees/$name"))
            Files.writeString(git.resolve("commondir"), "../..\n")
            Files.writeString(worktree.resolve(".git"), "gitdir: $git\n")
            toolkit("pong", worktree)
            worktree
        }
        trust(true, worktrees)
        together = CountDownLatch(worktrees.size)
        served { daemon ->
            val first = worktrees.map { async(Dispatchers.IO) { daemon.offeredIn(it) } }.awaitAll()

            assertEquals(listOf(listOf(PING), listOf(PING)), first, log.toString())
            assertEquals(1, log.count { "serving the trusted project" in it }, log.toString())
            worktrees.forEach { assertEquals(listOf(PING), daemon.offeredIn(it), "asked again in $it") }
        }
    }

    @Test
    fun `the first request after a folder's trust came back is offered its tools`() = served { daemon ->
        daemon.ping()
        trust(false)
        daemon.rig.eventually { true.takeIf { daemon.withdrawn() } }
        trust(true)
        assertEquals(listOf(PING), daemon.offered())
    }

    /** One daemon's mods and project tools over [home], taking the calls of the one before it on [port]. */
    private inner class Served(private val port: Int?) {
        val rig = RunnerTestRig(home)
        private val projects = ModProjects(rig.paths, { log += it }, MeetingTrust(), home, WallClock(now::get))
        private val runner = ModRunner(rig.paths, rig.mods, {}, projects = projects)
        private val boot = ModeBoot(claimsFactory = ::ControlRouteClaims)
        private val tools = ProjectTools(rig.paths, boot, runner, LogSink { log += it })
        private val modes = DaemonModes(boot.fixed, emptyMap(), emptyList(), rig.paths.stateDir, projects = tools)
        private val key = MgmtKey(rig.paths, LogSink {})
        private var control: ControlServer? = null
        private var stopping = "daemon stop"

        suspend fun start() {
            // As the daemon does before its port opens: the next one then reads this key, and mints none of its own.
            key.get()
            runner.start()
            val listen = port ?: return
            val auth = ControlAuth(mgmtKey = key, log = LogSink {})
            control = controlServerFor(listen, emptyMap(), ConfigService(rig.paths), auth).apply {
                fixture.mods = rig.mods
                fixture.modRunner = runner
                fixture.projectCalls = modes.projectCalls
                start()
            }
        }

        suspend fun ping(): AgentOfferedTool = rig.eventually {
            ModeTools(modes, "claude").offer(session).tools.firstOrNull { it.name == PING }
        }

        /** The project's tools one request is offered, which are the only ones named for a project. */
        suspend fun offered(): List<String> =
            ModeTools(modes, "claude").offer(session).tools.map { it.name }.filter { it.startsWith("mcp__project_") }

        /** As [offered], to a session of its own in [folder]. */
        suspend fun offeredIn(folder: Path): List<String> {
            val identity = ProjectIdentity { VerifiedProject(folder, "folder") }
            val asking = AgentSession("s-$folder", "$folder", "claude", "opus", "door", identity)
            return ModeTools(modes, "claude").offer(asking).tools.map { it.name }
                .filter { it.startsWith("mcp__project_") }
        }

        /** Whether every copy of a mod has ended and its files are gone. */
        fun withdrawn(): Boolean = Files.list(rig.paths.modsDir.resolve("generations")).use { copies ->
            copies.noneMatch { it.fileName.toString().startsWith(".generation-") }
        }

        /** What this daemon's HTTP door answers [call], as the daemon before it asks. */
        fun handed(port: Int, call: ProjectToolCall): String {
            val request = HttpRequest.newBuilder(URI("http://127.0.0.1:$port$PROJECT_CALL_PATH"))
                .header("Authorization", "Bearer ${key.get()}")
                .POST(HttpRequest.BodyPublishers.ofString(Json.encodeToString(call))).build()
            return http.send(request, HttpResponse.BodyHandlers.ofString()).body()
        }

        fun handOver(next: Int) {
            runner.beginHandover(next, key)
            runner.leave()
            stopping = "handover"
        }

        suspend fun stop() {
            control?.stop()
            runner.stop(stopping)
        }
    }

    private fun served(port: Int? = null, use: suspend CoroutineScope.(Served) -> Unit) =
        runBlocking {
            val daemon = Served(port)
            try {
                daemon.start()
                use(daemon)
            } finally {
                daemon.stop()
            }
        }

    private fun handedOver(id: String, folder: Path, input: JsonObject) =
        ProjectToolCall(id, "$folder", PING, input, "s1", "$folder", "claude", "opus", "door")

    /** Calls the tool, which writes a line to [runs] as it begins and waits for [release] where one is given. */
    private suspend fun AgentOfferedTool.call(runs: Path? = null, release: Path? = null): AgentToolAnswer {
        val input = buildJsonObject {
            runs?.let { put("runs", "$it") }
            release?.let { put("release", "$it") }
        }
        return checkNotNull(source).answer(name, input, session)
    }

    /** The operator's trust, whose readers wait a moment for each other where a test sets [together]. */
    private inner class MeetingTrust(private val trust: ProjectTrust = ProjectRegistration(home)) :
        ProjectTrust by trust {
        override fun granted(root: Path): Boolean {
            together?.run {
                countDown()
                await(MEET_MS, TimeUnit.MILLISECONDS)
            }
            return trust.granted(root)
        }
    }

    /** A project folder that holds no mod yet. */
    private fun emptyProject(name: String): Path =
        Files.createDirectories(temp.resolve("$name/.splice/mods")).parent.parent.toRealPath()

    private fun toolkit(says: String, folder: Path = project) {
        val files = mapOf(
            ".splice-mod/mod.json" to
                """{"name":"toolkit","version":"1.0.0","description":"Pings","surfaces":["mcp"],"tools":["ping"],
                    "capabilities":["answer-tools"]}""",
            "hooks/hooks.json" to """{"modules":["./register.ts"]}""",
            "tools/ping.json" to """{"type":"object"}""",
            "tools/ping.md" to "Ping",
            "hooks/register.ts" to
                """
                import { appendFileSync, existsSync } from "node:fs";
                export function register(on) {
                  on("tool.call", { server: "toolkit", tool: "ping" }, async ($, e) => {
                    const { runs, release } = e.arguments;
                    if (runs) appendFileSync(runs, process.pid + "\n");
                    while (release && !existsSync(release)) await Bun.sleep(25);
                    return { content: [{ type: "text", text: "$says" }] };
                  });
                }
                """.trimIndent(),
        )
        files.forEach { (name, text) ->
            val file = folder.resolve(".splice/mods/toolkit").resolve(name)
            Files.createDirectories(file.parent)
            Files.writeString(file, text)
        }
    }

    private fun trust(trusted: Boolean, others: List<Path> = emptyList()) =
        writeTrusts(home, others.plusElement(project), trusted)
}

private const val PING = "mcp__project_toolkit__ping"
private const val IDLE_MS = 31 * 60 * 1_000L
private const val STEPS = 20
private const val EVICTIONS = 3
private const val MEET_MS = 500L
private const val CALLS_BETWEEN = 300
private const val FOLDER_LIMIT = 64 // why: a daemon watches this many projects at once (ModProjectFolders)
private const val FOLDER_LOOK_MS = 750L // why: a served folder is looked at this often (ModFolderWatch)
private val PONG = AgentToolAnswer("pong", false)
