// NEW: loopback ports no other process holds for the install boot canary. The person's declared ports are excluded so the
// scratch daemon cannot land on a running install's port when that daemon is temporarily down.
//
// The scratch daemon binds them a second or more after they are chosen. They are drawn below the range the kernel gives
// to outgoing connections and port-0 listeners: until Dec 29, 2026 they came from inside it, and an upgrade was refused
// when any program on the machine was given one of them in between.
package splice.app.cli

import splice.core.util.HandledFailures
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.nio.file.Files
import java.nio.file.Path
import kotlin.random.Random

// why: bound port probing attempts while covering transient bind failures.
private const val PORT_TRIES = 256

/** Linux's default start of the kernel's own range, and below macOS's 49152. Also used where the range is widened to
 *  nearly every port, which leaves none the kernel can't give. */
private const val DEFAULT_KERNEL_START = 32_768

/** Above the ports people give their own servers. */
private const val FLOOR = 20_000

/** The floor on a machine whose kernel range starts too low to leave room above [FLOOR]. */
private const val LOW_FLOOR = 4_000
private const val MIN_ROOM = 1_000

internal class CanaryPorts(private val excluded: Set<Int>) {
    private val kernelRange = Path.of("/proc/sys/net/ipv4/ip_local_port_range")

    fun pick(count: Int): List<Int>? {
        val start = kernelStart()
        val ceiling = if (start - LOW_FLOOR >= MIN_ROOM) start else DEFAULT_KERNEL_START
        val floor = if (ceiling - FLOOR >= MIN_ROOM) FLOOR else LOW_FLOOR
        val ports = generateSequence { Random.nextInt(floor, ceiling) }
            .take(PORT_TRIES)
            .distinct()
            .filter { it !in excluded && binds(it) }
            .take(count)
            .toList()
        return ports.takeIf { it.size == count }
    }

    /** Read through a buffer: these files answer only the first read, and Files.readString's first asks for one byte. */
    private fun kernelStart(): Int =
        if (Files.isReadable(kernelRange)) {
            Files.newBufferedReader(kernelRange).use { it.readLine() }.split(Regex("\\s+")).first().toInt()
        } else {
            DEFAULT_KERNEL_START
        }

    /** Without SO_REUSEADDR, which on a Mac binds beside another program's listener on every address. */
    private fun binds(port: Int): Boolean = try {
        ServerSocket().use { socket ->
            socket.reuseAddress = false
            socket.bind(InetSocketAddress(InetAddress.getLoopbackAddress(), port))
        }
        true
    } catch (failure: IOException) {
        HandledFailures.record("cli.boot_canary.port", failure)
        false
    }
}
