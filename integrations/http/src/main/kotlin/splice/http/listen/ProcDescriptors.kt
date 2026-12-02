// NEW: reads what an inherited descriptor is from /proc, so the daemon can check a socket manager's hand-off before it
// serves on anything. /proc/self/fd/N names the socket's inode; /proc/net/tcp and /proc/net/tcp6 have one row per IPv4
// or IPv6 TCP socket with its local address, port and state, keyed by that same inode.
package splice.http.listen

import splice.core.util.HandledFailures
import java.io.IOException
import java.net.Inet6Address
import java.net.InetAddress
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.Path

/** What one inherited descriptor IS: the endpoint it holds (IPv4 or IPv6), and whether it is listening on it. */
internal data class DescriptorFacts(val address: String, val port: Int, val listening: Boolean)

/** Answers for one descriptor, or null when it is not a TCP socket this process holds. */
internal fun interface DescriptorInspector {
    fun inspect(fd: Int): DescriptorFacts?
}

// /proc/net/tcp and /proc/net/tcp6 print state 0A for a socket in LISTEN.
private const val LISTEN_STATE = "0A"

// The columns of a /proc/net/tcp{,6} row, in the kernel's format.
// why: the local "address:port" endpoint is the second column of a row.
private const val LOCAL_COLUMN = 1

// why: the socket's state is the fourth column.
private const val STATE_COLUMN = 3

// why: the inode a descriptor's /proc link names is the tenth column.
private const val INODE_COLUMN = 9

// why: /proc prints every address and port in hexadecimal.
private const val HEX = 16

// why: an IPv4 address prints as 8 hex digits (one 32-bit word in host byte order).
private const val IPV4_ADDRESS_DIGITS = 8

// why: an IPv6 address prints as 32 hex digits (four 32-bit words, each in host byte order).
private const val IPV6_ADDRESS_DIGITS = 32

// why: 128-bit IPv6 addresses split into four 32-bit words in /proc/net/tcp6.
private const val IPV6_WORDS = 4

// why: each /proc/net/tcp{,6} address word is 4 bytes (32 bits).
private const val BYTES_PER_WORD = 4

// why: each 32-bit address word prints as 8 hex digits in /proc/net/tcp{,6}.
private const val DIGITS_PER_WORD = 8

// why: two hex digits per byte.
private const val DIGITS_PER_BYTE = 2

// why: the highest byte index inside one 32-bit word (0..3).
private const val HIGHEST_WORD_BYTE = 3

// A /proc/net/tcp{,6} endpoint is exactly "address:port".
private const val ENDPOINT_PARTS = 2

private val COLUMNS = Regex("\\s+")
private val SOCKET_INODE = Regex("socket:\\[(\\d+)]")

internal class ProcDescriptors(
    private val proc: Path = Path.of("/proc"),
    private val littleEndian: Boolean = ByteOrder.nativeOrder() == ByteOrder.LITTLE_ENDIAN,
) : DescriptorInspector {
    override fun inspect(fd: Int): DescriptorFacts? {
        val inode = inodeOf(fd) ?: return null
        return rowFor("net/tcp", inode)?.let { factsOf(it, ipv6 = false) }
            ?: rowFor("net/tcp6", inode)?.let { factsOf(it, ipv6 = true) }
    }

    /** One row's endpoint and state, or null when the row is not the "address:port state" shape this reads. */
    private fun factsOf(row: List<String>, ipv6: Boolean): DescriptorFacts? {
        val endpoint = row[LOCAL_COLUMN].split(':')
        if (endpoint.size != ENDPOINT_PARTS) return null
        val address = if (ipv6) parseIpv6(endpoint[0]) else parseIpv4(endpoint[0])
        val port = endpoint[1].toIntOrNull(HEX)
        val listening = row[STATE_COLUMN] == LISTEN_STATE
        return if (address == null) null else port?.let { DescriptorFacts(address, it, listening) }
    }

    /** The row [tablePath] holds for [inode], or null when this process's socket table has none or cannot be read. */
    private fun rowFor(tablePath: String, inode: String): List<String>? {
        val file = proc.resolve(tablePath)
        if (!Files.exists(file)) return null
        val table = try {
            Files.readAllLines(file)
        } catch (failure: IOException) {
            // A restricted /proc or IPv6-disabled kernel: the socket cannot be inspected here, so the caller lists
            // it as not an inspectable TCP socket with every other defect instead of aborting boot on the first one.
            HandledFailures.record("http.procDescriptors.readTable", failure)
            return null
        }
        return table
            .asSequence()
            .drop(1)
            .map { it.trim().split(COLUMNS) }
            .firstOrNull { it.size > INODE_COLUMN && it[INODE_COLUMN] == inode }
    }

    /** The socket inode descriptor [fd] points at, or null when it points at something that is not a socket. */
    private fun inodeOf(fd: Int): String? {
        val link = proc.resolve("self/fd/$fd")
        if (!Files.isSymbolicLink(link)) return null
        val target = try {
            Files.readSymbolicLink(link).toString()
        } catch (failure: IOException) {
            // The descriptor is not open, or is not a symlink this process may read: either way it is not a socket
            // this daemon can serve on, and the caller refuses the hand-off naming it.
            HandledFailures.record("http.procDescriptors.readFdLink", failure)
            return null
        }
        return SOCKET_INODE.matchEntire(target)?.groupValues?.get(1)
    }

    /** /proc/net/tcp prints an IPv4 address as eight hex digits in host byte order, so 127.0.0.1 reads 0100007F. */
    private fun parseIpv4(hex: String): String? {
        if (hex.length != IPV4_ADDRESS_DIGITS) return null
        val bytes = ByteArray(BYTES_PER_WORD)
        if (!decodeWord(hex, 0, bytes, 0)) return null
        return InetAddress.getByAddress(bytes).hostAddress
    }

    /** /proc/net/tcp6 prints an IPv6 address as four 32-bit words, each in host byte order. Java's
     *  [InetAddress.getByAddress] unwraps IPv4-mapped addresses (`::ffff:a.b.c.d`) to IPv4 automatically. */
    private fun parseIpv6(hex: String): String? {
        if (hex.length != IPV6_ADDRESS_DIGITS) return null
        val bytes = ByteArray(IPV6_WORDS * BYTES_PER_WORD)
        for (word in 0 until IPV6_WORDS) {
            if (!decodeWord(hex, word * DIGITS_PER_WORD, bytes, word * BYTES_PER_WORD)) return null
        }
        val address = InetAddress.getByAddress(bytes)
        return when {
            address is Inet6Address && address.isAnyLocalAddress -> "::"
            address is Inet6Address && address.isLoopbackAddress -> "::1"
            else -> address.hostAddress
        }
    }

    /** Decodes one 8-hex-digit 32-bit word from [hex] at [hexOffset] into [dest] at [destOffset]. */
    private fun decodeWord(hex: String, hexOffset: Int, dest: ByteArray, destOffset: Int): Boolean {
        for (i in 0 until BYTES_PER_WORD) {
            val wordByte = if (littleEndian) HIGHEST_WORD_BYTE - i else i
            val pos = hexOffset + wordByte * DIGITS_PER_BYTE
            val parsed = hex.substring(pos, pos + DIGITS_PER_BYTE).toIntOrNull(HEX) ?: return false
            dest[destOffset + i] = parsed.toByte()
        }
        return true
    }
}
