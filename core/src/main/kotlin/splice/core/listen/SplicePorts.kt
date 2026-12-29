// Canonical default port and environment override for the MCP hub front listener.
//
// WHY THIS EXISTS. Port 3095 was previously hardcoded as independent literals in both :app
// (ControlLaunchWiring) and :features-diagnostics (DoctorClientVersion). Keeping the single
// source here allows operators to override the hub port via SPLICE_MCP_HUB_PORT without editing
// code, and is enforced by the `kt-no-hardcoded-splice-port` rule.
package splice.core.listen

import splice.core.util.EnvReader
import splice.core.wire.NETWORK_PORT_MAX

/** Default loopback port the MCP hub front listens on (`splice-mcp-front.socket`). */
internal const val DEFAULT_MCP_HUB_FRONT_PORT: Int = 3095

// why: TCP port 0 is ephemeral; valid configured listener ports start at 1.
private const val HUB_MIN_PORT = 1

public class McpHubPort(
    private val env: EnvReader = EnvReader(System::getenv),
) {
    /** Configured MCP hub front port, or [DEFAULT_MCP_HUB_FRONT_PORT] when unset or out of range. */
    public fun resolve(): Int = env("SPLICE_MCP_HUB_PORT")
        ?.trim()
        ?.toIntOrNull()
        ?.takeIf { it in HUB_MIN_PORT..NETWORK_PORT_MAX }
        ?: DEFAULT_MCP_HUB_FRONT_PORT
}
