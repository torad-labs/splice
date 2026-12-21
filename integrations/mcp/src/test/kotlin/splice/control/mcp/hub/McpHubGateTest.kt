package splice.control.mcp.hub

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.install.HostSystem
import java.nio.file.Files
import java.nio.file.Path

class McpHubGateTest {
    @Test
    fun `boot refuses unsupported hosts before binaries and a directory before the manager`(@TempDir bin: Path) {
        val front = Files.createDirectory(bin.resolve("splice-mcp-front"))
        assertEquals(
            "it runs on Linux x86-64 only, and this is Linux arm64",
            McpHubGate(bin, HostSystem("Linux", "arm64")).refusal(),
        )
        assertEquals(
            "it runs on Linux x86-64 only, and this is Mac OS X x86_64",
            McpHubGate(bin, HostSystem("Mac OS X", "x86_64")).refusal(),
        )
        assertEquals(
            "$front is missing or not executable",
            McpHubGate(bin, HostSystem("Linux", "X86_64")).refusal(),
        )
    }
}
