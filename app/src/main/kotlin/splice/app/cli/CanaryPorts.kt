// NEW: loopback ports no other process holds for the install boot canary. Every socket stays open until all are
// chosen, so the kernel never hands the same number twice, and the person's declared ports are excluded so the
// scratch daemon cannot land on a running install's port when that daemon is temporarily down.
package splice.app.cli

import splice.core.util.HandledFailures
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket

// why: bound port probing attempts while covering transient bind failures.
private const val PORT_TRIES = 256

internal class CanaryPorts(private val excluded: Set<Int>) {
    fun pick(count: Int): List<Int>? {
        val held = mutableListOf<ServerSocket>()
        val ports = mutableListOf<Int>()
        try {
            var tries = 0
            while (ports.size < count && tries < PORT_TRIES) {
                tries++
                val socket = open() ?: return null
                val port = socket.localPort
                if (port in excluded || port in ports) {
                    socket.close()
                } else {
                    held += socket
                    ports += port
                }
            }
            return if (ports.size == count) ports else null
        } finally {
            closeAll(held)
        }
    }

    private fun open(): ServerSocket? = try {
        ServerSocket(0, 1, InetAddress.getLoopbackAddress())
    } catch (failure: IOException) {
        HandledFailures.record("cli.boot_canary.port", failure)
        null
    }

    private fun closeAll(held: List<ServerSocket>) {
        held.forEach { socket ->
            try {
                socket.close()
            } catch (failure: IOException) {
                HandledFailures.record("cli.boot_canary.close_port", failure)
            }
        }
    }
}
