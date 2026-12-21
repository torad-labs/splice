// NEW: desktop-3p-parity (Nov 23, 2026). `splice mcp sync --to claude` for Claude Desktop on the gateway: Claude Code
// sessions load Splice's MCP servers through the launch overlay, while each gateway profile's
// `claude_desktop_config.json` (`Claude-3p` in Desktop's config folder, and in each folder beside it where a second
// Desktop keeps one) holds Claude Desktop connectors and Desktop-only MCP modes and prunes any previously duplicated
// Splice `desktop-mcp` bridge entries, as DesktopProfileSync does at `splice desktop on` and each daemon start. A
// profile Desktop has not made is not made.
package splice.desktop.mcp

import splice.client.desktop.DesktopProfiles
import splice.core.util.EnvReader
import splice.desktop.setup.DesktopProfileSync
import splice.desktop.setup.SpliceDesktopMcp
import splice.storage.config.StatePaths
import java.io.IOException
import java.nio.file.Path

/** What one gateway profile's sync came to: [changed] it, or [failed] with the kind of failure. */
public data class McpDesktopProfile(
    public val profile: Path,
    public val changed: Boolean,
    public val failed: String? = null,
)

public class McpDesktopSync(
    private val home: Path,
    private val paths: StatePaths,
    private val env: EnvReader,
    private val osName: String,
) {
    private val desktop = DesktopProfiles(env, osName, home)

    /** Syncs each gateway profile's Desktop connectors and Desktop-only MCP modes (pruning stale bridge entries). */
    public fun sync(): List<McpDesktopProfile> {
        val sync = DesktopProfileSync(env, osName, home, mcp = SpliceDesktopMcp(env, home, paths))
        val found = try {
            profiles()
        } catch (failure: IOException) {
            return listOf(McpDesktopProfile(desktop.base, changed = false, failed = failure::class.simpleName))
        }
        return found.map { profile ->
            try {
                McpDesktopProfile(profile, sync.syncConfigInto(profile))
            } catch (failure: IOException) {
                McpDesktopProfile(profile, changed = false, failed = failure::class.simpleName)
            }
        }
    }

    /** The gateway profiles on this machine: Desktop's own and each beside it, where Desktop made one. */
    public fun profiles(): List<Path> = desktop.gatewayProfiles(DESKTOP_MAX_BESIDE)
}

// why: bound the number of sibling gateway profiles one sync can update, not unrelated apps in Electron's root.
private const val DESKTOP_MAX_BESIDE = 2_000L
