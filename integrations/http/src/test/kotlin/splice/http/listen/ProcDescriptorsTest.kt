package splice.http.listen

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

class ProcDescriptorsTest {
    @TempDir
    lateinit var proc: Path

    private fun writeProc(
        fdLinks: Map<Int, String>,
        tcpRows: List<String> = emptyList(),
        tcp6Rows: List<String> = emptyList(),
    ): ProcDescriptors {
        val fdDir = Files.createDirectories(proc.resolve("self/fd"))
        fdLinks.forEach { (fd, target) -> Files.createSymbolicLink(fdDir.resolve(fd.toString()), Path.of(target)) }
        val netDir = Files.createDirectories(proc.resolve("net"))
        if (tcpRows.isNotEmpty()) {
            Files.write(netDir.resolve("tcp"), listOf("  sl  local_address rem_address st ... inode") + tcpRows)
        }
        if (tcp6Rows.isNotEmpty()) {
            Files.write(netDir.resolve("tcp6"), listOf("  sl  local_address rem_address st ... inode") + tcp6Rows)
        }
        return ProcDescriptors(proc, littleEndian = true)
    }

    private fun row(local: String, state: String, inode: String): String =
        "   0: $local 00000000:0000 $state 00000000:00000000 00:00000000 00000000  1000        0 $inode 1"

    @Test
    fun `inspects IPv4 and IPv6 listening sockets from proc net tcp and tcp6`() {
        // 127.0.0.1 -> 0100007F; 0.0.0.0 -> 00000000; 10.0.0.5 -> 0500000A; port 3443 -> 0D73
        // :: -> 32 zeros; ::1 -> 00000000000000000000000001000000; 2001:db8::5 -> B80D0120 00000000 00000000 05000000
        // ::ffff:10.0.0.5 -> 0000000000000000FFFF00000500000A
        val inspector = writeProc(
            fdLinks = mapOf(
                3 to "socket:[1001]",
                4 to "socket:[1002]",
                5 to "socket:[1003]",
                6 to "socket:[1004]",
                7 to "socket:[1005]",
                8 to "socket:[1006]",
                9 to "socket:[1007]",
                10 to "pipe:[9999]",
            ),
            tcpRows = listOf(
                row("0100007F:0C18", "0A", "1001"), // 127.0.0.1:3096 LISTEN
                row("00000000:0D73", "0A", "1002"), // 0.0.0.0:3443 LISTEN
                row("0500000A:0D73", "01", "1003"), // 10.0.0.5:3443 ESTABLISHED (not listening)
            ),
            tcp6Rows = listOf(
                row("00000000000000000000000000000000:0D73", "0A", "1004"), // [::]:3443 LISTEN
                row("00000000000000000000000001000000:0D73", "0A", "1005"), // [::1]:3443 LISTEN
                row("B80D0120000000000000000005000000:0D73", "0A", "1006"), // [2001:db8::5]:3443 LISTEN
                row("0000000000000000FFFF00000500000A:0D73", "0A", "1007"), // ::ffff:10.0.0.5:3443 LISTEN
            ),
        )

        assertEquals(DescriptorFacts("127.0.0.1", 3096, listening = true), inspector.inspect(3))
        assertEquals(DescriptorFacts("0.0.0.0", 3443, listening = true), inspector.inspect(4))
        assertEquals(DescriptorFacts("10.0.0.5", 3443, listening = false), inspector.inspect(5))
        assertEquals(DescriptorFacts("::", 3443, listening = true), inspector.inspect(6))
        assertEquals(DescriptorFacts("::1", 3443, listening = true), inspector.inspect(7))
        assertEquals(DescriptorFacts("2001:db8:0:0:0:0:0:5", 3443, listening = true), inspector.inspect(8))
        assertEquals(DescriptorFacts("10.0.0.5", 3443, listening = true), inspector.inspect(9))
        assertNull(inspector.inspect(10))
        assertNull(inspector.inspect(99))
    }

    private fun sampleValidation(): EndpointValidation {
        val inspector = writeProc(
            fdLinks = mapOf(
                3 to "socket:[2001]",
                4 to "socket:[2002]",
                5 to "socket:[2003]",
                6 to "socket:[2004]",
                7 to "socket:[2005]",
            ),
            tcpRows = listOf(
                row("0100007F:0C18", "0A", "2001"), // 127.0.0.1:3096
                row("0500000A:0D73", "0A", "2002"), // 10.0.0.5:3443
                row("00000000:0D73", "0A", "2003"), // 0.0.0.0:3443
            ),
            tcp6Rows = listOf(
                row("00000000000000000000000000000000:0D73", "0A", "2004"), // [::]:3443
                row("B80D0120000000000000000005000000:0D73", "0A", "2005"), // [2001:db8::5]:3443
            ),
        )
        return EndpointValidation(inspector)
    }

    @Test
    fun `server listener adopts matching non-loopback IPv4, IPv6 and dual-stack wildcard`() {
        val validation = sampleValidation()

        val ipv4 = validation.validate(
            mapOf("control" to 3, "server" to 4),
            mapOf(
                "control" to ExpectedEndpoint(3096),
                "server" to ExpectedEndpoint(3443, "10.0.0.5", allowNonLoopback = true),
            ),
        )
        assertEquals(emptyList<String>(), ipv4.reasons)
        assertEquals(emptyMap<String, String>(), ipv4.left)

        // Dual-stack [::]:3443 socket satisfies listen = "0.0.0.0:3443" for server.
        val dualStack = validation.validate(
            mapOf("control" to 3, "server" to 6),
            mapOf(
                "control" to ExpectedEndpoint(3096),
                "server" to ExpectedEndpoint(3443, "0.0.0.0", allowNonLoopback = true),
            ),
        )
        assertEquals(emptyList<String>(), dualStack.reasons)
        assertEquals(emptyMap<String, String>(), dualStack.left)

        val ipv6 = validation.validate(
            mapOf("control" to 3, "server" to 7),
            mapOf(
                "control" to ExpectedEndpoint(3096),
                "server" to ExpectedEndpoint(3443, "2001:db8::5", allowNonLoopback = true),
            ),
        )
        assertEquals(emptyList<String>(), ipv6.reasons)
        assertEquals(emptyMap<String, String>(), ipv6.left)
    }

    @Test
    fun `non-loopback mismatches are refused while stale server ports stay with the manager`() {
        val validation = sampleValidation()

        // Mismatched server port on matching host is left with the manager (stale socket).
        val stalePort = validation.validate(
            mapOf("control" to 3, "server" to 5),
            mapOf(
                "control" to ExpectedEndpoint(3096),
                "server" to ExpectedEndpoint(3444, "0.0.0.0", allowNonLoopback = true),
            ),
        )
        assertEquals(emptyList<String>(), stalePort.reasons)
        assertTrue(stalePort.left["server"]?.startsWith("wrong_endpoint") == true, stalePort.left.toString())

        // Server bound to wider wildcard 0.0.0.0 when splice.toml asks for 10.0.0.5 is refused.
        val tooWide = validation.validate(
            mapOf("control" to 3, "server" to 5),
            mapOf(
                "control" to ExpectedEndpoint(3096),
                "server" to ExpectedEndpoint(3443, "10.0.0.5", allowNonLoopback = true),
            ),
        )
        assertTrue(tooWide.reasons.single().startsWith("wrong_endpoint"), tooWide.reasons.toString())

        // Non-server listeners (control and head-*) strictly refuse 0.0.0.0 and ::.
        val nonLoopbackControl = validation.validate(
            mapOf("control" to 5, "head-a" to 6),
            mapOf("control" to ExpectedEndpoint(3443), "head-a" to ExpectedEndpoint(3443)),
        )
        assertEquals(2, nonLoopbackControl.reasons.size, nonLoopbackControl.reasons.toString())
        assertTrue(
            nonLoopbackControl.reasons.all { it.startsWith("wrong_endpoint") },
            nonLoopbackControl.reasons.toString(),
        )
    }
}
