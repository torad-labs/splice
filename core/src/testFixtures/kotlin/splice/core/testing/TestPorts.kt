// NEW: 2026-09-23 — the ONE way a test gets a port it must know before anything binds it.
//
// THE RACE THIS CLOSES. A port leased with `ServerSocket(0).use { it.localPort }` comes from the
// kernel's EPHEMERAL range (net.ipv4.ip_local_port_range, 32768-60999 on Linux), and it is free only
// until the lease closes. Every other bind(0) on the machine — another test's mock upstream, a
// parallel Gradle worker — and every outbound connection's source port are drawn from that same range,
// so the number can be taken before the test's server binds it. CI run 35881955038 failed
// HeadServerLoadTest in @BeforeAll that way (BindException), and the full-daemon boots in :app held
// the same window for every port they rendered into a topology.
//
// A port BELOW the ephemeral range is never handed out by the kernel: no bind(0) and no outbound
// connection can land on it. The only thing that can take it is a process binding that exact number,
// which among tests means another reservation, and those are serialised by a lock file per port in a
// directory every JVM on this machine shares, whichever user runs it: a port belongs to the machine, so two
// accounts that both run tests reserve in the same place. The directory is made like /tmp itself (every user
// may add files, none may delete another's) and each lock file writable by every user, so neither depends on
// who ran first or on permissions added by hand that a reboot clears. A reservation is held until the JVM exits, so no two
// tests anywhere on the machine are ever handed the same port, and a port reserved to stay DEAD (a
// connection-refused probe) stays dead.
//
// JVMs draw from the lower half of the band below the ephemeral range; tools/lib/testing/ports.ts
// takes the upper half so that its workers and JVMs never race across different lock mechanisms.
// The band starts at 20000. A machine whose range was widened down
// (one build machine runs 10240-65535) leaves too little room there, so its band starts at 4000 instead,
// still below the range; a development port inside it that is listening fails the bind check.
//
// A server a test CONSTRUCTS still binds port 0 and reads back what it bound (kt-tests-bind-port-zero).
// This is for what cannot: a daemon that renders its ports into launch specs before it binds, a login
// flow that renders redirect_uri before it listens, and a probe that needs a port nothing listens on.
package splice.core.testing

import splice.core.util.Cancellables
import splice.core.util.HandledFailures
import splice.core.util.LogSink
import splice.core.wire.NETWORK_PORT_MAX
import java.io.File
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.channels.FileChannel
import java.nio.file.FileAlreadyExistsException
import java.nio.file.FileSystems
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.PosixFilePermissions
import kotlin.random.Random

/** Ports reserved for tests, below the kernel's ephemeral range and locked across every JVM. */
object TestPorts {

    /** Below this sit the well-known and common development ports — splice's own daemon among them
     *  (3096-3110), 5432, 6379, 8080 — which a test must never collide with. */
    private const val FLOOR = 20_000

    /** The floor where the ephemeral range starts too low to leave [MIN_RANGE] ports above [FLOOR]:
     *  above splice's own daemon (3096-3110) and the 3000s where development servers crowd. */
    private const val LOW_FLOOR = 4_000

    /** Where the ephemeral range starts when the kernel does not say: Linux's default, and below
     *  macOS's and Windows' 49152. */
    private const val DEFAULT_EPHEMERAL_START = 32_768

    /** The smallest reservable range worth having: below it, a machine whose ephemeral range was
     *  widened down to LOW_FLOOR has no safe ports, and pretending otherwise reopens the race. */
    private const val MIN_RANGE = 1_000

    private const val ATTEMPTS = 200

    /** A loopback connect is answered or refused at once; this bounds only a machine too loaded to answer. */
    private const val CONNECT_TIMEOUT_MS = 1_000

    private val EPHEMERAL_RANGE_FILE = File("/proc/sys/net/ipv4/ip_local_port_range")

    /** The lock directory's mode, as /tmp's: every user reads, adds and searches; the sticky bit keeps
     *  each user's files theirs to delete. Octal 1777. */
    private const val SHARED_DIR_MODE = 0b1_111_111_111

    /** A lock file's permissions: any user's JVM may open it to lock it. */
    private val SHARED_FILE = PosixFilePermissions.fromString("rw-rw-rw-")

    private val posix = "posix" in FileSystems.getDefault().supportedFileAttributeViews()

    /** One directory for the whole machine, since its ports are one set. `java.io.tmpdir` is not that where /tmp exists:
     *  a Mac gives each account its own, and a build may give each JVM its own. */
    private val lockDir: Path =
        (if (posix) Path.of("/tmp") else Path.of(System.getProperty("java.io.tmpdir"))).resolve("splice-test-ports")

    /** Open channels whose locks are this JVM's reservations. A lock lives exactly as long as its channel, and a
     *  reservation must outlive the test that took it, so only a run that was never handed out closes any. */
    private val held = HashMap<Int, FileChannel>()

    /** A port no test on this machine holds, that nothing was bound to when it was reserved, and that
     *  neither the kernel's bind(0) nor an outbound connection can be given. */
    @Synchronized
    fun reserve(): Int {
        val (floor, ceiling) = jvmBand()
        return reserveFrom(generateSequence { Random.nextInt(floor, ceiling) }.take(ATTEMPTS).iterator())
    }

    /** The first of [count] consecutive ports, each reserved the way [reserve] reserves one, for a test
     *  that derives neighbouring ports from the first (a control port and the heads after it). Every
     *  port of the run is locked and bindable, so a foreign listener inside it (a database on its
     *  default port) cannot shift the test's arithmetic. A draw that meets a taken port moves on. */
    @Synchronized
    fun reserveRun(count: Int): Int {
        val (floor, ceiling) = jvmBand()
        return reserveRunIn(floor, ceiling, count)
    }

    /** A run of [count] ports from [floor] up to but not including [ceiling]. Split from [reserveRun] so a test can
     *  name the band. */
    @Synchronized
    fun reserveRunIn(floor: Int, ceiling: Int, count: Int): Int {
        require(count in 1..ceiling - floor) { "a run of $count ports does not fit from $floor up to $ceiling" }
        val firsts = generateSequence { Random.nextInt(floor, ceiling - count + 1) }.take(ATTEMPTS)
        return reserveRunFrom(firsts.iterator(), count)
    }

    /** The first of [firsts] whose [count] consecutive ports are all reservable as [reserveFrom] judges
     *  one. Split from [reserveRun] so a test can name where a run starts. A run that meets a taken port gives
     *  back the ports it had reserved, so the next one may start among them. */
    @Synchronized
    fun reserveRunFrom(firsts: Iterator<Int>, count: Int): Int {
        for (first in firsts) {
            require(count > 0 && first in 1..NETWORK_PORT_MAX - count + 1) { "no run of $count ports starts at $first" }
            val reserved = (first until first + count).takeWhile(::reservable)
            if (reserved.size == count) return first
            reserved.forEach { port -> held.remove(port)!!.close() }
        }
        error("no run of $count free test ports among the candidates")
    }

    /** The first of [candidates] that this JVM does not hold, no other JVM holds, and that binds.
     *  Split from [reserve] so a test can name the candidates instead of drawing them. */
    @Synchronized
    fun reserveFrom(candidates: Iterator<Int>): Int {
        for (port in candidates) {
            if (reservable(port)) return port
        }
        error("no free test port among the candidates")
    }

    /** Whether this JVM does not hold [port], no other JVM holds it, and it binds. */
    private fun reservable(port: Int): Boolean = port !in held && lock(port) && bindable(port)

    /** Take [port]'s lock file, or report that another JVM holds it. A port that is locked here but
     *  found bound stays locked: it is in use, and holding it keeps the next draw from re-probing it. */
    private fun lock(port: Int): Boolean {
        val file = lockFile(port)
        shareDir(file.parent)
        createShared(file)
        // A lock file another user made and kept to themselves (before files here were shared, or in the
        // instant between making one and sharing it) is theirs: the port counts as taken, like a held lock.
        if (!Files.isWritable(file)) return false
        val channel = FileChannel.open(file, StandardOpenOption.WRITE)
        if (channel.tryLock() == null) {
            channel.close()
            return false
        }
        held[port] = channel
        return true
    }

    /** [dir], made when missing with [SHARED_DIR_MODE]. One another user made and kept to themselves stops
     *  here, saying what to do, rather than turning every draw into a taken port. */
    private fun shareDir(dir: Path) {
        if (Files.notExists(dir)) {
            Files.createDirectories(dir.parent)
            try {
                Files.createDirectory(dir)
                if (posix) Files.setAttribute(dir, "unix:mode", SHARED_DIR_MODE)
            } catch (raced: FileAlreadyExistsException) {
                HandledFailures.record("test_ports.dir_made_by_another", raced, LogSink {})
            }
        }
        check(Files.isWritable(dir)) {
            "test port locks at $dir are not writable by ${System.getProperty("user.name")}: another user " +
                "made the directory before it was shared. Its owner can share it with `chmod 1777 $dir`."
        }
    }

    /** [file] made, when missing, with [SHARED_FILE], so another user's JVM can lock it later. One another
     *  JVM made first is left as it is. */
    private fun createShared(file: Path) {
        if (Files.exists(file)) return
        try {
            Files.createFile(file)
            if (posix) Files.setPosixFilePermissions(file, SHARED_FILE)
        } catch (raced: FileAlreadyExistsException) {
            HandledFailures.record("test_ports.lock_made_by_another", raced, LogSink {})
        }
    }

    /** The file whose lock is [port]'s reservation, shared by every JVM on this machine. */
    fun lockFile(port: Int): Path = lockDir.resolve("$port.lock")

    /** Whether [port] binds on loopback, where every splice server listens. A plain bind with no
     *  connection leaves nothing in TIME_WAIT, so the port is free again the moment this returns. SO_REUSEADDR
     *  is off because the JDK turns it on, and on a Mac (BSD rules) it lets this bind succeed beside another
     *  program's listener on the wildcard address, which would then answer the test's loopback calls. */
    private fun bindable(port: Int): Boolean = Cancellables.runCatchingCancellable {
        ServerSocket().use { socket ->
            socket.reuseAddress = false
            socket.bind(InetSocketAddress(InetAddress.getLoopbackAddress(), port))
        }
    }.onFailure { failure ->
        HandledFailures.record("test_ports.bindable", failure, LogSink {})
    }.isSuccess

    /** Whether a server accepts connections on loopback [port]: what a test waits on before it calls a
     *  server it started, and after one stops. Asked by connecting, never by binding: on a Mac a wildcard
     *  bind succeeds beside a listener on 127.0.0.1, so a bind that fails or succeeds proves nothing there. */
    fun listening(port: Int): Boolean = Cancellables.runCatchingCancellable {
        Socket().use { it.connect(InetSocketAddress(InetAddress.getLoopbackAddress(), port), CONNECT_TIMEOUT_MS) }
    }.onFailure { failure ->
        HandledFailures.record("test_ports.listening", failure, LogSink {})
    }.isSuccess

    /** The ephemeral range's start, refusing a machine that leaves too few test ports below it. */
    private fun ceiling(): Int = ephemeralStart().also { ceiling ->
        check(ceiling - floor(ceiling) >= MIN_RANGE) {
            "no test ports below the ephemeral range: it starts at $ceiling " +
                "(net.ipv4.ip_local_port_range), which leaves fewer than $MIN_RANGE ports above $LOW_FLOOR"
        }
    }

    private fun jvmBand(): Pair<Int, Int> {
        val limit = ceiling()
        val first = floor(limit)
        return first to (first + limit) / 2
    }

    /** Where the band below [ceiling] starts: [FLOOR] where that leaves [MIN_RANGE] ports, else [LOW_FLOOR]. */
    private fun floor(ceiling: Int): Int = if (ceiling - FLOOR >= MIN_RANGE) FLOOR else LOW_FLOOR

    private fun ephemeralStart(): Int {
        if (!EPHEMERAL_RANGE_FILE.isFile) return DEFAULT_EPHEMERAL_START
        return Cancellables.runCatchingCancellable {
            EPHEMERAL_RANGE_FILE.readText().trim().split(Regex("\\s+")).firstOrNull()?.toIntOrNull()
                ?: DEFAULT_EPHEMERAL_START
        }.onFailure { failure ->
            HandledFailures.record("test_ports.ephemeral_start", failure, LogSink {})
        }.getOrDefault(DEFAULT_EPHEMERAL_START)
    }
}
