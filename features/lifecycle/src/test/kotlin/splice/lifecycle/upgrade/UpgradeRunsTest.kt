// NEW: V4-220 item 4 — a console upgrade run read off its directory: a shell that died without an exit
// is lost, a shell that has not written its pid yet is starting only while the run is young, a finished
// run is never pruned into a running one's place, and the launcher's scope runs the real shell contract.
package splice.lifecycle.upgrade

import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.util.EnvReader
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.LockSupport

private const val MINUTE_MS = 60_000L
private const val GIANT_LINE = 8 * 1024 * 1024
private const val POLL_MS = 25L

// why: a record is on disk for microseconds before its text is, so one start rarely meets a poll there; this many do.
private const val RACED_STARTS = 2_000
private const val STARTS_PER_INSTALL = 4
private const val POLLING_CONSOLES = 4

class UpgradeRunsTest {

    private val launched = mutableListOf<List<String>>()

    private fun runs(share: Path, pid: (Path) -> Long? = { null }) = UpgradeRuns(
        EnvReader { if (it == "SPLICE_SHARE_DIR") share.toString() else null },
    ) { dir, args ->
        launched += args
        pid(dir)?.let { Files.writeString(dir.resolve(RUN_PID), it.toString()) }
        null
    }

    /** The pid of a process that has already exited. */
    private fun gone(): Long {
        val process = ProcessBuilder("true").start()
        assertTrue(process.waitFor(10, TimeUnit.SECONDS))
        return process.pid()
    }

    @Test
    fun `a shell that died without writing its exit is lost, not running`(@TempDir share: Path) {
        val dead = gone()
        val started = runs(share) { dead }.start(UpgradeRequest(null, false))
        assertTrue(started is UpgradeRunStart.Started, "$started")
        val dir = Files.list(share.resolve("upgrade-runs")).use { it.toList() }.single()
        Files.writeString(dir.resolve(RUN_OUTPUT), "splice upgrade: an unfinished report")
        assertEquals(UpgradeRunState.LOST, runs(share).latest()?.state)
        assertEquals(null, runs(share).latest()?.said)
        val next = runs(share).start(UpgradeRequest(null, false)) as UpgradeRunStart.Started
        assertFalse(next.joined, "the lost run was joined")
        assertNotEquals(dir.fileName.toString(), next.run.id)
    }

    @Test
    fun `a finished run that printed no summary says nothing`(@TempDir share: Path) {
        val dead = gone()
        runs(share) { dead }.start(UpgradeRequest(null, false))
        val dir = Files.list(share.resolve("upgrade-runs")).use { it.toList() }.single()
        Files.writeString(dir.resolve(RUN_OUTPUT), "a release with no summary")
        Files.writeString(dir.resolve(RUN_EXIT), "1")
        assertEquals(UpgradeRunState.FAILED, runs(share).latest()?.state)
        assertEquals(null, runs(share).latest()?.said)
    }

    /** RED before: the run read as running for as long as the other process lived, and no upgrade could start. */
    @Test
    fun `a pid another process took over since the run died is not the run`(@TempDir share: Path) {
        val other = ProcessBuilder("sleep", "60").start()
        try {
            runs(share) { other.pid() }.start(UpgradeRequest(null, false))
            val dir = Files.list(share.resolve("upgrade-runs")).use { it.toList() }.single()
            assertEquals(UpgradeRunState.RUNNING, runs(share).latest()?.state)
            val beforeOther = FileTime.fromMillis(System.currentTimeMillis() - MINUTE_MS)
            Files.setLastModifiedTime(dir.resolve(RUN_PID), beforeOther)
            assertEquals(UpgradeRunState.LOST, runs(share).latest()?.state)
        } finally {
            other.destroyForcibly()
        }
    }

    /** RED before: every poll read the whole log, and answered with a giant line whole. */
    @Test
    fun `a poll answers a run that printed one giant line with its end and its summary`(@TempDir share: Path) =
        testApplication {
            val daemon = runs(share)
            val run = (daemon.start(UpgradeRequest(null, false)) as UpgradeRunStart.Started).run
            val dir = share.resolve("upgrade-runs/${run.id}")
            Files.writeString(dir.resolve(RUN_OUTPUT), "x".repeat(GIANT_LINE) + "\nsplice upgrade: nothing to do\n")
            Files.writeString(dir.resolve(RUN_EXIT), "1")
            val routes = UpgradeRunRoutes({ daemon }) { }
            application { routing { get("/api/upgrade/run") { routes.status(call) } } }
            val body = client.get("/api/upgrade/run").bodyAsText()
            assertTrue(body.length < GIANT_LINE, "the whole line was sent: ${body.length} characters")
            assertTrue("\"said\":\"nothing to do\"" in body, body.takeLast(200))
        }

    /** RED before: an abandoned folder with no record was read as a run once five newer ones existed, and the start
     *  that had just launched an upgrade answered 500. */
    @Test
    fun `a folder left without a record neither fails a start nor counts as a run`(@TempDir share: Path) =
        testApplication {
            Files.createDirectories(share.resolve("upgrade-runs/0000000000001-abandoned"))
            val daemon = UpgradeRuns(EnvReader { if (it == "SPLICE_SHARE_DIR") share.toString() else null }) { dir, _ ->
                Files.writeString(dir.resolve(RUN_EXIT), "0")
                null
            }
            val routes = UpgradeRunRoutes({ daemon }) { }
            application { routing { post("/api/upgrade") { routes.start(call) } } }
            val answers = List(6) { client.post("/api/upgrade").status }
            assertEquals(List(6) { HttpStatusCode.Accepted }, answers)
        }

    @Test
    fun `a run with no pid yet is starting while young and lost once old`(@TempDir share: Path) {
        runs(share).start(UpgradeRequest(null, false))
        val dir = Files.list(share.resolve("upgrade-runs")).use { it.toList() }.single()
        assertEquals(UpgradeRunState.RUNNING, runs(share).latest()?.state)
        val old = System.currentTimeMillis() - MINUTE_MS
        val stamp = Regex("\"started_at_epoch_millis\":\\d+")
        val record = Files.readString(dir.resolve(RUN_FILE)).replace(stamp, "\"started_at_epoch_millis\":$old")
        Files.writeString(dir.resolve(RUN_FILE), record)
        assertEquals(UpgradeRunState.LOST, runs(share).latest()?.state)
    }

    @Test
    fun `the newest five runs are kept and older finished ones go`(@TempDir share: Path) {
        val daemon = runs(share)
        val ids = (1..7).map {
            val started = daemon.start(UpgradeRequest(null, false)) as UpgradeRunStart.Started
            Files.writeString(share.resolve("upgrade-runs/${started.run.id}/$RUN_EXIT"), "0")
            started.run.id
        }
        val left = Files.list(share.resolve("upgrade-runs")).use { it.toList() }.map { it.fileName.toString() }
        assertEquals(ids.takeLast(5), left.sorted())
        assertEquals(ids.last(), runs(share).latest()?.id)
        assertEquals(List(ids.size) { listOf("upgrade") }, launched)
    }

    /** The console polls GET /api/upgrade/run while POST /api/upgrade starts a run. A record published before its
     *  text was written answered that poll with a failure to parse an empty file. Each install starts fewer runs than
     *  are kept, so no poll is reading a run while a later start prunes it. */
    @Test
    fun `a poll that meets a starting run reads its whole record or the run before it`(@TempDir shares: Path) =
        testApplication {
            val installs = List(RACED_STARTS / STARTS_PER_INSTALL) { install ->
                val share = shares.resolve("$install").toString()
                UpgradeRuns(EnvReader { if (it == "SPLICE_SHARE_DIR") share else null }) { dir, _ ->
                    Files.writeString(dir.resolve(RUN_EXIT), "0")
                    null
                }
            }
            val serving = AtomicReference(installs.first())
            val routes = UpgradeRunRoutes({ serving.get() }) { }
            application {
                routing {
                    post("/api/upgrade") { routes.start(call) }
                    get("/api/upgrade/run") { routes.status(call) }
                }
            }
            coroutineScope {
                val starting = AtomicBoolean(true)
                val consoles = List(POLLING_CONSOLES) {
                    async(Dispatchers.IO) {
                        val answers = mutableSetOf<HttpStatusCode>()
                        while (starting.get()) answers += client.get("/api/upgrade/run").status
                        answers
                    }
                }
                val started = installs.flatMap { install ->
                    serving.set(install)
                    List(STARTS_PER_INSTALL) { client.post("/api/upgrade").status }
                }.toSet()
                starting.set(false)
                assertEquals(setOf(HttpStatusCode.Accepted), started)
                assertEquals(List(POLLING_CONSOLES) { setOf(HttpStatusCode.OK) }, consoles.awaitAll())
            }
        }

    /** Runs the scope's tail (the run's own shell) for real, as systemd-run --scope would, and keeps what it ran. */
    private class ShellOnly : DetachedSpawn {
        val calls = mutableListOf<List<String>>()
        private val spawned = mutableListOf<Process>()

        override fun spawn(command: List<String>, log: Path): Process {
            calls += command
            return ProcessBuilder(command.drop(command.indexOf("--") + 1)).redirectErrorStream(true)
                .redirectOutput(ProcessBuilder.Redirect.appendTo(log.toFile()))
                .start().also { spawned += it }
        }

        fun awaitEnd() = assertTrue(spawned.single().waitFor(10, TimeUnit.SECONDS), "the run's shell did not end")
    }

    /** The scope's argv, then its tail (the run's shell) run for real under /bin/sh, as systemd-run
     *  --scope would run it: pid first, the command's output in the run's log, the exit code last. */
    @Test
    fun `the scope runs the upgrade under the run's own shell, and its files are the contract`(@TempDir dir: Path) {
        val shellOnly = ShellOnly()
        val scope = SystemdScope("/bin/echo", Path.of("/share/splice.jar"), shellOnly)
        assertEquals(null, scope.launch(dir, listOf("upgrade", "--to", "v1.2.3")))
        assertEquals(
            listOf(
                "systemd-run", "--user", "--scope", "--collect", "--quiet", "--unit=splice-upgrade-${dir.fileName}",
                "--", "/bin/sh", "-c", RUN_SCRIPT, "sh", dir.toString(),
                "/bin/echo", "-jar", "/share/splice.jar", "upgrade", "--to", "v1.2.3",
            ),
            shellOnly.calls.single(),
        )
        shellOnly.awaitEnd()
        assertEquals("0", Files.readString(dir.resolve(RUN_EXIT)).trim())
        assertTrue(Files.readString(dir.resolve(RUN_PID)).trim().toLong() > 0)
        assertEquals("-jar /share/splice.jar upgrade --to v1.2.3", Files.readAllLines(dir.resolve(RUN_OUTPUT)).single())
        assertFalse(Files.exists(dir.resolve("$RUN_EXIT.tmp")))
    }

    /** systemd-run gone before the shell wrote its pid never started the run, and says why. */
    @Test
    fun `a scope that could not start reports its exit and its last line`(@TempDir dir: Path) {
        val noBus = DetachedSpawn { _, log ->
            ProcessBuilder("/bin/sh", "-c", "echo 'Failed to connect to bus' >&2; exit 1")
                .redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.appendTo(log.toFile())).start()
        }
        val scope = SystemdScope("java", Path.of("/j"), noBus)
        assertEquals(
            "systemd-run exited 1 (Failed to connect to bus); " +
                "run without it, /bin/sh exited 1 (Failed to connect to bus)",
            scope.launch(dir, listOf("upgrade")),
        )
    }

    /** No user bus (a Mac, a container, a session without one): the console's upgrade starts all the same, the same
     *  shell run on its own, and the run is read off its directory like any other. */
    @Test
    fun `a host with no user bus runs the upgrade detached, and the run is read back`(@TempDir share: Path) {
        val calls = mutableListOf<List<String>>()
        val noBus = DetachedSpawn { command, log ->
            calls += command
            val line = if (command.first() == "systemd-run") "echo 'Failed to connect to bus' >&2; exit 1" else null
            val argv = line?.let { listOf("/bin/sh", "-c", it) } ?: command
            ProcessBuilder(argv).redirectErrorStream(true)
                .redirectOutput(ProcessBuilder.Redirect.appendTo(log.toFile())).start()
        }
        val env = EnvReader { if (it == "SPLICE_SHARE_DIR") share.toString() else null }
        val daemon = UpgradeRuns(env, SystemdScope("/bin/echo", Path.of("/share/splice.jar"), noBus))

        val started = daemon.start(UpgradeRequest("v1.2.3", false)) as UpgradeRunStart.Started

        assertEquals(listOf("systemd-run", "/bin/sh"), calls.map { it.first() })
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (daemon.latest()?.state == UpgradeRunState.RUNNING && System.nanoTime() < deadline) {
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(POLL_MS))
        }
        val run = daemon.latest()
        assertEquals(started.run.id, run?.id)
        assertEquals(UpgradeRunState.SUCCEEDED, run?.state)
        assertTrue(run?.output.orEmpty().any { it == "-jar /share/splice.jar upgrade --to v1.2.3" }, "${run?.output}")
        val said = run?.output.orEmpty()
        assertTrue(said.none { "bus" in it }, "the bus complaint reached the run: $said")
    }

    /** Neither a scope nor a detached shell: the sentence gives both reasons, the scope's first. */
    @Test
    fun `a run no launch could start says why the scope would not`(@TempDir dir: Path) {
        val none = DetachedSpawn { _, _ -> throw java.io.IOException("no such program") }
        val scope = SystemdScope("java", Path.of("/j"), none)
        val why = scope.launch(dir, listOf("upgrade")).orEmpty()
        assertTrue(why.startsWith("systemd-run could not start"), why)
        assertTrue("run without it, /bin/sh could not start" in why, why)
    }

    @Test
    fun `the scope resolves a symlinked live jar to the immutable release jar before running upgrade`(
        @TempDir root: Path,
    ) {
        val share = Files.createDirectories(root.resolve("share"))
        val releaseJar = Files.writeString(
            Files.createDirectories(share.resolve("releases/0.7.3")).resolve("splice.jar"),
            "jar",
        )
        val liveJar = Files.createSymbolicLink(share.resolve("splice.jar"), share.relativize(releaseJar))
        val runDir = Files.createDirectories(root.resolve("run"))
        val shellOnly = ShellOnly()

        assertEquals(null, SystemdScope("/bin/echo", liveJar, shellOnly).launch(runDir, listOf("upgrade")))
        shellOnly.awaitEnd()
        assertEquals(
            "-jar ${releaseJar.toRealPath()} upgrade",
            Files.readAllLines(runDir.resolve(RUN_OUTPUT)).single(),
        )
    }
}
