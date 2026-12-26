package splice.mcp.testing

import splice.mcp.harness.McpServiceClients
import java.nio.file.Path

class McpServiceFixture(home: Path) {
    private val clients = McpServiceClients(home)

    fun nativeHome(declared: String?): Path? = clients.nativeHome(declared)
}
