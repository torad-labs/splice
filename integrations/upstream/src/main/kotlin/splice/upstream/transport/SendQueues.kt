// NEW: V4-289 (2026-09-26) — what the kernel still holds of an upstream request: the bytes each socket
// wrote, and how many of them the upstream has not acknowledged. RequestWriteBound's watch reads both to
// tell a request the upstream stopped taking from one it is still taking, however slowly, and from one
// it has whole and is answering late. V4-272 bounded the write CALL instead, and a write returns once
// its bytes are in the kernel: a request that fit in the socket buffers (200 KiB and 1 MiB, measured)
// was never cut, and the header wait ran on the turn cap. Its own file: the socket factory and the watch
// both use it, and the /proc parse is a concern of its own.
package splice.upstream.transport

import splice.core.util.Cancellables
import splice.core.util.HandledFailures
import splice.core.util.LogSink
import splice.core.util.SafeFailureText
import java.io.FilterOutputStream
import java.io.OutputStream
import java.net.Socket
import java.net.SocketAddress
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.util.HexFormat
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * An upstream socket that counts the bytes the kernel accepted from its writes, and says whether a write
 * is waiting in the kernel now. The count is taken below TLS: a TLS socket is layered over this one and
 * writes its records through [getOutputStream] (JDK 21 BaseSSLSocketImpl: `self.getOutputStream()`), and
 * okio writes a plain socket at most a segment at a time, so the count moves every 8 KiB (plain) or one
 * TLS record (16 KiB) at the most.
 */
internal class CountedSocket(private val ledger: SocketLedger) : Socket() {
    private val written = AtomicLong()
    private val writing = AtomicInteger()
    private var stream: OutputStream? = null

    /** This socket's addresses once it connected; its key in [SocketLedger] and in the kernel's table. */
    @Volatile
    var key: SocketKey? = null
        private set

    /** Bytes the kernel accepted from this socket's writes since it connected. */
    val bytesWritten: Long get() = written.get()

    /** Whether a write is waiting in the kernel for room in the send buffer right now. */
    val isWriting: Boolean get() = writing.get() > 0

    override fun connect(endpoint: SocketAddress, timeout: Int) {
        super.connect(endpoint, timeout)
        key = SocketKeys.of(this)?.also { ledger.add(it, this) }
    }

    /**
     * Ends the connection itself before giving up the descriptor. A cancelled turn closes its upstream socket while a
     * virtual thread is parked reading it, and on Linux the JDK's own close (half-close, then release the descriptor)
     * can lose a race with the virtual-thread poller: the poller's epoll_wait holds the last reference to the socket
     * when it is closed, sees nothing to report, and goes back to sleep with the release still pending. The kernel
     * socket then outlives every descriptor, half-open: the upstream's tokens keep arriving and are acknowledged, so
     * the upstream keeps generating for a client that is gone, until some other virtual-thread read wakes that poller
     * (HeadServerLoadTest on the 64-thread box, Nov 24, 2026: a cancelled turn's connection open 30 s later).
     * Shutting both directions first makes the socket readable and writable, so a poller holding it reports it and
     * returns, and a socket that still lingers answers the upstream's next byte with a reset.
     */
    override fun close() {
        key?.let { ledger.remove(it, this) }
        try {
            if (isConnected && !isClosed) {
                HandledFailures.recordResult(
                    Cancellables.runCatchingCancellable { if (!isInputShutdown) shutdownInput() },
                    "upstream.send_queues.shutdown_input",
                )
                HandledFailures.recordResult(
                    Cancellables.runCatchingCancellable { if (!isOutputShutdown) shutdownOutput() },
                    "upstream.send_queues.shutdown_output",
                )
            }
        } finally {
            super.close()
        }
    }

    @Synchronized
    override fun getOutputStream(): OutputStream = stream ?: Counting(super.getOutputStream()).also { stream = it }

    private inner class Counting(out: OutputStream) : FilterOutputStream(out) {
        override fun write(b: Int) = counted(1) { out.write(b) }

        override fun write(b: ByteArray, off: Int, len: Int) = counted(len) { out.write(b, off, len) }

        private inline fun counted(bytes: Int, write: () -> Unit) {
            writing.incrementAndGet()
            try {
                write()
                written.addAndGet(bytes.toLong())
            } finally {
                writing.decrementAndGet()
            }
        }
    }
}

/** A client's connected [CountedSocket]s by their addresses, so the socket a TLS layer sits over can be
 *  found from the TLS socket OkHttp hands an interceptor, which reports the same addresses. */
internal class SocketLedger {
    private val sockets = ConcurrentHashMap<SocketKey, CountedSocket>()

    fun add(key: SocketKey, socket: CountedSocket) {
        sockets[key] = socket
    }

    /** Forgets [socket] under [key], never a later socket that took the same addresses. */
    fun remove(key: SocketKey, socket: CountedSocket) {
        val _ = sockets.remove(key, socket)
    }

    /** The counted socket under [socket]: itself when plain, the one it is layered over when TLS. */
    fun find(socket: Socket): CountedSocket? =
        socket as? CountedSocket ?: SocketKeys.of(socket)?.let(sockets::get)
}

/** A connection's two ends, each `<address hex>:<port>`, an IPv4-mapped IPv6 address written as IPv4. */
internal data class SocketKey(val local: String, val remote: String)

/** The one spelling of a [SocketKey], for a Java socket and for a row of the kernel's table alike. */
internal object SocketKeys {
    fun of(socket: Socket): SocketKey? {
        val remote = socket.inetAddress ?: return null
        return SocketKey(end(socket.localAddress.address, socket.localPort), end(remote.address, socket.port))
    }

    fun end(address: ByteArray, port: Int): String {
        val mapped = address.size == IPV6_BYTES &&
            address.copyOfRange(0, IPV4_MAPPED_PREFIX.size).contentEquals(IPV4_MAPPED_PREFIX)
        val bytes = if (mapped) address.copyOfRange(IPV6_BYTES - IPV4_BYTES, IPV6_BYTES) else address
        return "${HexFormat.of().formatHex(bytes)}:$port"
    }
}

/** The kernel's send queues, read at most once per watch tick; null where this system keeps no table to read. */
internal fun interface SendQueues {
    fun read(): SendQueueTable?
}

/** One read of the send queues: the bytes each connection holds that its peer has not acknowledged. */
internal class SendQueueTable(private val unacked: Map<SocketKey, Long>) {
    /** [socket]'s unacknowledged bytes, or null when the table does not list it. */
    fun unacked(socket: CountedSocket): Long? = socket.key?.let(unacked::get)
}

/**
 * Linux's table, /proc/net/tcp and /proc/net/tcp6: `tx_queue` there is `write_seq - snd_una`, the bytes
 * written that the peer has not acknowledged. Anywhere else (macOS) neither file exists and [read] says
 * null: the watch then bounds the write call alone, as V4-272 did, and never guesses at the kernel.
 *
 * V4-292: a table present but unreadable listed nothing and said nothing, so every watched socket fell
 * back to the write call alone while the boot line said the acknowledged bytes bound it. [read] now says
 * null when no table read, as when none exists, and [log] hears once when a table stops reading, with
 * its cause, and once when it reads again.
 */
internal class ProcNetTcp(
    private val log: LogSink,
    private val tables: List<Path> = LINUX_TABLES,
    private val tableRead: ProcTableRead = ProcTableRead { Files.newInputStream(it) },
) : SendQueues {
    var allocatedRows: Int = 0
        private set

    /** Readers of the same kernel tables share a tick without a stale time-based cache. */
    val source: List<Path> get() = tables

    fun readTracked(keys: Set<SocketKey>): SendQueueTable? = sample(keys).also(::observe).table

    /** Whether each table read at its last try; a table not yet tried is absent. */
    private val reading = ConcurrentHashMap<Path, Boolean>()

    override fun read(): SendQueueTable? = readTracked(emptySet())

    /** One fresh read for the union of sockets watched by every client in this tick: the tables in turn, until each
     *  of those sockets is listed. */
    fun sample(keys: Set<SocketKey>): ProcQueueRead {
        val statuses = linkedMapOf<Path, Throwable?>()
        val (readable, absent) = tables.partition(Files::isReadable)
        val unacked = HashMap<SocketKey, Long>()
        val parser = ProcSocketRows(keys)
        var read = 0
        for (table in readable) {
            val _ = Cancellables.runCatchingCancellable { tableRead.open(table).use(parser::read) }.fold(
                onSuccess = { rows ->
                    statuses[table] = null
                    unacked.putAll(rows)
                    read++
                },
                onFailure = { failure -> statuses[table] = failure },
            )
            if (unacked.keys.containsAll(keys)) break
        }
        allocatedRows = parser.allocatedRows
        // A missing table matters only while a socket it may list was not found in another.
        val missed = if (read == 0 || !unacked.keys.containsAll(keys)) absent else emptyList()
        return ProcQueueRead(if (read == 0) null else SendQueueTable(unacked), statuses, missed)
    }

    /** Each client retains its stop/recovery logging even though their data read was shared. */
    fun observe(sample: ProcQueueRead) {
        sample.statuses.forEach { (table, failure) -> noted(table, failure) }
        // A table this system never had is no loss; one that read before is.
        sample.absent.filter { reading[it] == true }
            .forEach { noted(it, NoSuchFileException(it.toString(), null, "gone or no longer readable")) }
    }

    /** Logs [table] stopping, with [failure], when it read at its last try or was never tried, and its
     *  reading again when it did not; a table that keeps reading, or keeps failing, says nothing more. */
    private fun noted(table: Path, failure: Throwable?) {
        val readBefore = reading.put(table, failure == null)
        if (failure != null && readBefore != false) {
            log(
                "[upstream] $table could not be read (${SafeFailureText.render(failure)}); a request on a socket " +
                    "it lists is cut only while its write waits in the kernel, until it reads again (V4-292)\n",
            )
        } else if (failure == null && readBefore == false) {
            log("[upstream] $table reads again; a request the upstream stops acknowledging is cut again (V4-292)\n")
        }
    }
}

// why: Linux's send-queue tables (Documentation/networking/proc_net_tcp.rst), IPv6 first: Java dials from IPv6 sockets,
// so a connection to an IPv4 upstream is listed there too, and the IPv4 table is read only for one that is not.
private val LINUX_TABLES = listOf(Path.of("/proc/net/tcp6"), Path.of("/proc/net/tcp"))

/** A tick's table and read outcomes, forwarded to each participant's own logger. [absent]: the tables it needed that
 *  are missing or that this process may not read. */
internal data class ProcQueueRead(
    val table: SendQueueTable?,
    val statuses: Map<Path, Throwable?>,
    val absent: List<Path>,
)

// why: an IPv6 address is 16 bytes (RFC 8200), the size an IPv4-mapped one is recognised by.
private const val IPV6_BYTES = 16

// why: an IPv4 address is 4 bytes, the tail of an IPv4-mapped IPv6 address (RFC 4291 §2.5.5.2).
private const val IPV4_BYTES = 4

// why: ::ffff:a.b.c.d is ten zero bytes and two 0xff before the IPv4 address (RFC 4291 §2.5.5.2).
private val IPV4_MAPPED_PREFIX = ByteArray(IPV6_BYTES - IPV4_BYTES).also {
    it[it.size - 2] = 0xff.toByte()
    it[it.size - 1] = 0xff.toByte()
}
