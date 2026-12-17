package splice.app.desktop

import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.Path

// why: Linux proc_net_tcp lists the state fourth and the socket inode tenth (zero based below).
private const val TCP_STATE = 3

// why: the inode identifies the kernel socket across the registration and the connection.
private const val TCP_INODE = 9

/** Client half of one Ktor connection, from transport endpoints only, not Host or forwarding headers.
 *  Linux prints addresses in native-endian 32-bit words. A dual-stack client may use IPv4-mapped IPv6. */
internal data class LinuxDoorSocket(
    val client: String,
    val clientPort: Int,
    val server: String,
    val serverPort: Int,
) {
    /** Resolve only this connection and this candidate's descriptors, never all processes. */
    fun ownedBy(pid: Long): String? {
        val inode = when {
            client == IPV4 && server == IPV4 -> socket("tcp", v4) ?: socket("tcp6", mapped)
            client in ipv6 && server in ipv6 -> socket("tcp6", v6)
            else -> null
        } ?: return null
        val link = "socket:[$inode]"
        return Files.newDirectoryStream(Path.of("/proc/$pid/fd")).use { descriptors ->
            inode.takeIf { descriptors.any { fd -> Files.readSymbolicLink(fd).toString() == link } }
        }
    }

    private fun socket(table: String, address: String): String? {
        val local = endpoint(address, clientPort)
        val remote = endpoint(address, serverPort)
        return Files.newBufferedReader(Path.of("/proc/net/$table")).useLines { lines ->
            lines.filter { line -> line.contains(local) }.mapNotNull { line ->
                val fields = line.trim().split(spaces, limit = TCP_INODE + 2)
                fields.getOrNull(TCP_INODE)?.takeIf {
                    fields[1] == local && fields[2] == remote && fields[TCP_STATE] == "01"
                }?.takeIf { (it.toLongOrNull() ?: 0L) > 0L }
            }.singleOrNull()
        }
    }

    private fun endpoint(address: String, port: Int): String =
        address + ":" + port.toString(TCP_PORT_RADIX).uppercase().padStart(PORT_WIDTH, '0')
}

// why: the kernel writes each TCP port as exactly four hexadecimal digits.
private const val TCP_PORT_RADIX = 16

// why: four hexadecimal digits cover the entire unsigned 16-bit port range.
private const val PORT_WIDTH = 4

// why: accept only the local gateway's two loopback addresses.
private const val IPV4 = "127.0.0.1"
private val ipv6 = setOf("::1", "0:0:0:0:0:0:0:1")
private val spaces = Regex("\\s+")
private val littleEndian = ByteOrder.nativeOrder() == ByteOrder.LITTLE_ENDIAN
private val v4 = if (littleEndian) "0100007F" else "7F000001"
private val v6 = if (littleEndian) "00000000000000000000000001000000" else "00000000000000000000000000000001"
private val mapped = (if (littleEndian) "0000000000000000FFFF0000" else "00000000000000000000FFFF") + v4
