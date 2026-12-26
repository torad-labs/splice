package splice.sessions.registry

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths

class SessionRegistryTest {

    private val now = 1_789_312_411_660L
    private val hourMs = 3_600_000L

    private fun write(dir: Path, pid: Long, body: String) {
        Files.writeString(dir.resolve("$pid.json"), body)
    }

    private val hostMachineId = "5f2b9c0e4a7d4e1b8c3f6a9d2e7b1c40"
    private val hostPidNamespace = "pid:[4026531836]"
    private val hostDomain = "linux:$hostMachineId:$hostPidNamespace"

    /** The host the registry reads its pid identity from: a /proc tree and a machine-id file written under [root]
     *  as the kernel and Claude Code write them. A null [machineId] is a host whose domain is not readable. */
    private fun fakeIdentity(
        root: Path,
        procStarts: Map<Long, String> = emptyMap(),
        machineId: String? = hostMachineId,
        started: Map<Long, Long> = emptyMap(),
    ): PidIdentity {
        val proc = Files.createDirectories(root.resolve("proc"))
        val machineFile = root.resolve("machine-id")
        if (machineId != null) {
            Files.writeString(machineFile, "$machineId\n")
            val link = Files.createDirectories(proc.resolve("self/ns")).resolve("pid")
            Files.deleteIfExists(link)
            Files.createSymbolicLink(link, Paths.get(hostPidNamespace))
        }
        // Field 22 follows state and 18 numbers. The command itself can look like stat fields.
        for ((pid, start) in procStarts) {
            val stat = Files.createDirectories(proc.resolve(pid.toString())).resolve("stat")
            Files.writeString(stat, "$pid (claude) R 1) S  ${List(18) { "0" }.joinToString(" ")} $start\n")
        }
        return ProcPidIdentity(proc, machineFile, PidStartedAt { started[it] }, DarwinPs(here = false))
    }

    @Test
    fun `a bad stat birth is not evidence of reuse but a changed birth is`(@TempDir dir: Path) {
        val identity = fakeIdentity(dir, mapOf(11L to "broken", 12L to "123"))
        for (pid in listOf(11L, 12L)) {
            write(dir, pid, """{"pid":$pid,"updatedAt":$now,"pidDomain":"$hostDomain","procStart":"100"}""")
        }
        val rows = registry(dir, setOf(11L, 12L), identity).read().associateBy { it.process.pid }
        assertEquals(SessionAvailability.LIVE, rows.getValue(11L).availability)
        assertEquals(SessionAvailability.GONE, rows.getValue(12L).availability)
    }

    private fun registry(
        dir: Path,
        alive: Set<Long>,
        identity: PidIdentity = fakeIdentity(dir.resolve("host")),
        heard: Map<String, Long> = emptyMap(),
        foreground: ForegroundTools? = null,
    ): SessionRegistry {
        return SessionRegistry(
            sessionsDir = dir,
            routeOf = { pid -> if (pid == 11L) SessionRoute.Head("claudex") else SessionRoute.Direct },
            pidAlive = { it in alive },
            clock = { now },
            identity = identity,
            heard = { heard },
            foreground = foreground,
        )
    }

    /** Other programs keep JSON in the folder too, a terminal manager's conversation maps for one; each such file was
     *  listed as an ended session with no id (Dec 22, 2026). */
    @Test
    fun `a file not named for a pid is no session`(@TempDir dir: Path) {
        write(dir, 11, """{"pid":11,"sessionId":"s-11","updatedAt":$now}""")
        Files.writeString(dir.resolve("acp-map-11.json"), """{"agySessionId":"a-1","lastSyncedUuid":"u-1"}""")
        Files.writeString(dir.resolve("11-copy.json"), """{"pid":11,"sessionId":"s-copy","updatedAt":$now}""")
        assertEquals(listOf("s-11"), registry(dir, alive = setOf(11L)).read().map { it.sessionId })
    }

    /** Claude Code writes pidDomain and procStart; they decide before the start-time tolerance does. */
    @Test
    fun `another domain's pid, or a pid whose start time moved, is GONE whatever process holds it - review 2026-09-14`(
        @TempDir dir: Path,
    ) {
        val other = "linux:ffffffffffffffffffffffffffffffff:pid:[4026531836]"
        val host = hostDomain
        write(dir, 11, """{"pid":11,"updatedAt":$now,"startedAt":$now,"pidDomain":"$host","procStart":"187740"}""")
        write(dir, 12, """{"pid":12,"updatedAt":$now,"startedAt":$now,"pidDomain":"$other","procStart":"187740"}""")
        write(dir, 13, """{"pid":13,"updatedAt":$now,"startedAt":$now,"pidDomain":"$host","procStart":"100"}""")
        write(dir, 14, """{"pid":14,"updatedAt":$now,"startedAt":$now,"pidDomain":"$host","procStart":"555"}""")
        val starts = mapOf(11L to "187740", 12L to "187740", 13L to "187740")
        val identity = fakeIdentity(dir.resolve("host"), starts)
        val rows = registry(dir, alive = setOf(11L, 12L, 13L, 14L), identity = identity).read()
            .associateBy { it.process.pid }
        assertEquals(SessionAvailability.LIVE, rows.getValue(11L).availability, "same domain, same start")
        assertEquals(SessionAvailability.GONE, rows.getValue(12L).availability, "a container's pid: not this host's")
        assertEquals(SessionAvailability.GONE, rows.getValue(13L).availability, "the pid was reused since")
        assertEquals(SessionAvailability.LIVE, rows.getValue(14L).availability, "start unreadable here: trusted")
        val noHost = registry(
            dir,
            alive = setOf(12L),
            identity = fakeIdentity(dir.resolve("host-unreadable"), starts, machineId = null),
        ).read()
        val unjudged = noHost.single { it.process.pid == 12L }.availability
        assertEquals(SessionAvailability.LIVE, unjudged, "no host domain: not judged")
    }

    /** Claude Code 2.1.296 wrote pidDomain "linux" on a Mac, and a running session keeps the registration its start
     *  wrote, so a Mac reads that spelling as its own. Another host's full domain stays foreign. The host here is a Mac
     *  as ProcPidIdentity reads one: no /proc, no machine-id, and ps for each start. */
    @Test
    fun `on a Mac a session registered under the old linux domain is judged by its start, another host's is GONE`(
        @TempDir dir: Path,
    ) {
        val old = ProcessBuilder("sleep", "600").start()
        val foreign = ProcessBuilder("sleep", "600").start()
        try {
            val darwin = DarwinPs(here = true)
            val mac = ProcPidIdentity(dir.resolve("no-proc"), dir.resolve("no-machine-id"), darwin = darwin)
            val other = "linux:ffffffffffffffffffffffffffffffff:pid:[4026531836]"
            for ((process, domain) in listOf(old to "linux", foreign to other)) {
                val pid = process.pid()
                val start = checkNotNull(darwin.lstart(pid)) { "ps reads the start of $pid" }
                write(dir, pid, """{"pid":$pid,"updatedAt":$now,"pidDomain":"$domain","procStart":"$start"}""")
            }
            val rows = registry(dir, alive = setOf(old.pid(), foreign.pid()), identity = mac).read()
                .associateBy { it.process.pid }
            assertEquals(SessionAvailability.LIVE, rows.getValue(old.pid()).availability, "the old spelling, its start")
            assertEquals(SessionAvailability.GONE, rows.getValue(foreign.pid()).availability, "another host's pid")
        } finally {
            old.destroyForcibly()
            foreign.destroyForcibly()
        }
    }

    /** V4-444: Claude Code rewrites its registration only when the session's status changes, so a
     *  session busy for hours kept a 12-hour-old updatedAt and read STALE while this daemon served its
     *  turns. A turn served for the session's id is the session being heard from too. */
    @Test
    fun `a turn the daemon served for the session counts as hearing from it, inside the window only`(
        @TempDir dir: Path,
    ) {
        val old = now - 12 * 3_600_000L
        for (pid in 11L..14L) write(dir, pid, """{"pid":$pid,"sessionId":"s-$pid","status":"busy","updatedAt":$old}""")
        val heard = mapOf("s-11" to now - 5_000, "s-12" to now - 2 * hourMs, "s-14" to now - 5_000)
        val rows = registry(dir, alive = setOf(11L, 12L, 13L), heard = heard).read().associateBy { it.process.pid }
        assertEquals(SessionAvailability.LIVE, rows.getValue(11L).availability, "a turn 5 s ago, its file 12 h old")
        assertEquals(SessionAvailability.STALE, rows.getValue(12L).availability, "its last turn is past the window")
        assertEquals(SessionAvailability.STALE, rows.getValue(13L).availability, "no turn heard")
        assertEquals(SessionAvailability.GONE, rows.getValue(14L).availability, "a turn never revives an ended pid")
        assertEquals(
            old,
            rows.getValue(11L).process.updatedAt,
            "the registration's own updatedAt is reported as written",
        )
    }

    @Test
    fun `live, stale and gone are derived from the pid and updatedAt, never from status`(@TempDir dir: Path) {
        write(
            dir,
            11,
            """{"pid":11,"sessionId":"s-11","name":"alpha","status":"busy","updatedAt":${now - 5_000},"cwd":"/w/a"}""",
        )
        val idleAt = now - 2 * hourMs
        write(dir, 12, """{"pid":12,"sessionId":"s-12","name":"beta","status":"idle","updatedAt":$idleAt}""")
        write(dir, 13, """{"pid":13,"sessionId":"s-13","name":"gamma","status":"busy","updatedAt":${now - 1_000}}""")
        val rows = registry(dir, alive = setOf(11L, 12L)).read().associateBy { it.process.pid }
        assertEquals(SessionAvailability.LIVE, rows.getValue(11L).availability)
        assertEquals(SessionAvailability.STALE, rows.getValue(12L).availability)
        assertEquals(SessionAvailability.GONE, rows.getValue(13L).availability)
        assertEquals("busy", rows.getValue(13L).status.state)
    }

    @Test
    fun `a live pid whose process is younger than the registration is a reused pid, so GONE`(@TempDir dir: Path) {
        val day = 86_400_000L
        write(dir, 11, """{"pid":11,"updatedAt":$now,"startedAt":${now - 10_000}}""")
        write(dir, 12, """{"pid":12,"updatedAt":$now,"startedAt":${now - day}}""")
        write(dir, 13, """{"pid":13,"updatedAt":$now,"startedAt":${now - day}}""")
        val started = mapOf(11L to now - 20_000, 12L to now - 60_000)
        val identity = fakeIdentity(dir.resolve("host"), started = started)
        val rows = registry(dir, alive = setOf(11L, 12L, 13L), identity = identity).read()
            .associateBy { it.process.pid }
        assertEquals(SessionAvailability.LIVE, rows.getValue(11L).availability, "process older than the session")
        assertEquals(SessionAvailability.GONE, rows.getValue(12L).availability, "process a day younger: reused pid")
        assertEquals(SessionAvailability.LIVE, rows.getValue(13L).availability, "unknown start time: trusted")
    }

    @Test
    fun `the head join applies to sessions that still exist and reads unknown otherwise`(@TempDir dir: Path) {
        write(dir, 11, """{"pid":11,"updatedAt":$now}""")
        write(dir, 12, """{"pid":12,"updatedAt":$now}""")
        write(dir, 13, """{"pid":13,"updatedAt":$now}""")
        val rows = registry(dir, alive = setOf(11L, 12L)).read().associateBy { it.process.pid }
        assertEquals("claudex", rows.getValue(11L).head)
        assertEquals(SessionRoute.Head("claudex"), rows.getValue(11L).route)
        assertNull(rows.getValue(12L).head)
        assertEquals(SessionRoute.Direct, rows.getValue(12L).route, "the reading is carried, not re-derived")
        assertEquals(SessionRoute.Unknown, rows.getValue(13L).route, "a gone pid's environment is never read")
        assertNull(rows.getValue(13L).head)
    }

    @Test
    fun `missing fields are tolerated and malformed files are skipped`(@TempDir dir: Path) {
        write(dir, 21, """{"pid":21}""")
        write(dir, 22, """{"sessionId":"no-pid","updatedAt":$now}""")
        Files.writeString(dir.resolve("23.json"), "{ not json")
        Files.writeString(dir.resolve("24.key"), "ignored")
        // A runaway file in the shared directory is skipped by size, never read whole on every poll.
        val huge = """{"pid":25,"updatedAt":$now,"name":"""" + "x".repeat(70_000) + "\"}"
        Files.writeString(dir.resolve("25.json"), huge)
        val rows = registry(dir, alive = setOf(21L, 25L)).read()
        assertEquals(2, rows.size)
        val bare = rows.single { it.process.pid == 21L }
        assertEquals(SessionAvailability.STALE, bare.availability)
        assertNull(bare.name)
        assertNull(bare.address)
        assertEquals(SessionAvailability.GONE, rows.single { it.process.pid == null }.availability)
    }

    @Test
    fun `a non-positive pid is gone for that row only and never aborts the listing`(@TempDir dir: Path) {
        write(dir, 0, """{"pid":0,"name":"zero","updatedAt":$now}""")
        write(dir, 41, """{"pid":-5,"name":"neg","updatedAt":$now}""")
        write(dir, 42, """{"pid":42,"name":"real","updatedAt":$now}""")
        val rows = SessionRegistry(sessionsDir = dir, routeOf = { SessionRoute.Unknown }, clock = { now }).read()
        assertEquals(3, rows.size, "the default liveness probe tolerates every row")
        rows.filter { (it.process.pid ?: 0L) <= 0L }.forEach {
            assertEquals(SessionAvailability.GONE, it.availability, it.name)
        }
    }

    @Test
    fun `rows come newest activity first and carry the messaging address`(@TempDir dir: Path) {
        write(dir, 31, """{"pid":31,"updatedAt":${now - 10},"messagingSocketPath":"/run/user/1000/cc-socks/31.sock"}""")
        write(dir, 32, """{"pid":32,"updatedAt":${now - 1}}""")
        val rows = registry(dir, alive = setOf(31L, 32L)).read()
        assertEquals(listOf(32L, 31L), rows.map { it.process.pid })
        assertEquals("uds:/run/user/1000/cc-socks/31.sock", rows[1].address)
    }

    @Test
    fun `a directory that cannot be listed is an error, a missing one is genuinely no sessions`(@TempDir dir: Path) {
        val file = Files.writeString(dir.resolve("sessions"), "not a directory")
        val blocked = registry(file, alive = emptySet(), identity = fakeIdentity(dir.resolve("host"))).list()
        assertTrue(blocked.sessions.isEmpty())
        assertTrue(checkNotNull(blocked.error).contains("sessions"), "names the directory: ${blocked.error}")
        val absent = registry(dir.resolve("never"), alive = emptySet(), identity = fakeIdentity(dir.resolve("host")))
            .list()
        assertTrue(absent.sessions.isEmpty())
        assertNull(absent.error, "absence is quiet")
    }

    /** V4-444: Claude Code names what a waiting session waits for and how it was started; the card says both. */
    @Test
    fun `what a waiting session waits for and how it was started are read as Claude Code wrote them`(
        @TempDir dir: Path,
    ) {
        val waiting =
            """{"pid":11,"updatedAt":$now,"status":"waiting","waitingFor":"input needed","entrypoint":"cli"}"""
        write(dir, 11, waiting)
        write(dir, 12, """{"pid":12,"updatedAt":$now,"status":"busy"}""")
        val rows = registry(dir, alive = setOf(11L, 12L)).read().associateBy { it.process.pid }
        assertEquals("input needed", rows.getValue(11L).status.waitingFor)
        assertNull(rows.getValue(12L).status.waitingFor)
    }

    /** An interrupt leaves the wire's tool call unanswered until the next request; idle in the file is the proof. */
    @Test
    fun `an open tool keeps a session live unless its own registration says it is idle`(@TempDir dir: Path) {
        val old = now - 12 * hourMs
        write(dir, 11, """{"pid":11,"sessionId":"s-11","status":"busy","updatedAt":$old}""")
        write(dir, 12, """{"pid":12,"sessionId":"s-12","status":"idle","updatedAt":$old}""")
        write(dir, 13, """{"pid":13,"sessionId":"s-13","updatedAt":$old}""")
        val tools = ForegroundTools(clock = { now })
        for (id in listOf("s-11", "s-12", "s-13")) tools.opened(id, listOf("tool-$id"))
        val rows = registry(dir, alive = setOf(11L, 12L, 13L), foreground = tools).read().associateBy { it.process.pid }
        assertEquals(SessionAvailability.LIVE, rows.getValue(11L).availability, "busy inside a tool")
        assertEquals(SessionAvailability.STALE, rows.getValue(12L).availability, "idle after an interrupt")
        assertEquals(SessionAvailability.LIVE, rows.getValue(13L).availability, "a registration with no status")
    }

    /** The identity Claude Code 2.1.309 writes beside [pid] on this host, spelled as its bundle spells it (read Oct 23):
     *  on Linux, pidDomain `linux:<machine-id>:<pid namespace>` and procStart field 22 of /proc/<pid>/stat; anywhere
     *  else but Windows, pidDomain "darwin" and procStart `ps -o lstart= -p <pid>` under LC_ALL=C and TZ=UTC, trimmed. */
    private fun claudeCodeWrites(pid: Long): Pair<String, String> {
        if (System.getProperty("os.name").orEmpty().startsWith("Linux")) {
            val machine = Files.readString(Paths.get("/etc/machine-id")).trim()
            val namespace = Files.readSymbolicLink(Paths.get("/proc/self/ns/pid"))
            val stat = Files.readString(Paths.get("/proc/$pid/stat")).substringAfterLast(')').trim().split(' ')
            return "linux:$machine:$namespace" to stat[19]
        }
        val ps = ProcessBuilder("ps", "-o", "lstart=", "-p", "$pid")
        ps.environment()["LC_ALL"] = "C"
        ps.environment()["TZ"] = "UTC"
        return "darwin" to ps.start().inputStream.use { it.readAllBytes() }.decodeToString().trim()
    }

    /** A session Claude Code started on this machine, read the way the Sessions page reads it: the real pid identity,
     *  the real process table. On a Mac every one read GONE while the host domain was spelled "linux" (Oct 23). */
    @Test
    fun `a session Claude Code registered on this machine is live while its process runs, and gone once it ends`(
        @TempDir dir: Path,
    ) {
        val session = ProcessBuilder("sleep", "60").start()
        try {
            val pid = session.pid()
            val (domain, start) = claudeCodeWrites(pid)
            val heard = System.currentTimeMillis()
            val identity = """"pidDomain":"$domain","procStart":"$start""""
            write(dir, pid, """{"pid":$pid,"sessionId":"s-1","updatedAt":$heard,$identity}""")
            val registry = SessionRegistry(dir, routeOf = { SessionRoute.Direct })
            assertEquals(SessionAvailability.LIVE, registry.read().single().availability, "$domain / $start")
            session.destroy()
            session.waitFor()
            assertEquals(SessionAvailability.GONE, registry.read().single().availability, "the process ended")
        } finally {
            session.destroyForcibly()
        }
    }
}
