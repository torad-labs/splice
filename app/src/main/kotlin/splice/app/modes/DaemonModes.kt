// NEW: the modes as the running daemon holds them (modes/README.md): the one catalog boot read, splice.toml's
// `[modes.<name>]` switches as they stand now (the switch updates them with its write, and the door reads them per
// request), the providers splice.toml declares, in its order (0.7.0: a mode is switched per provider, and a head's
// name is no provider), and each mode's store. An mcp mode whose server name is one of the person's own MCP servers
// yields the name to theirs (taken): it is not served at that address, not listed for a launch or for Claude Desktop,
// and its row says so, so their server is never replaced.
package splice.app.modes

import splice.core.mode.ModeSetting
import splice.modes.api.FoundMode
import splice.modes.api.ModeCaller
import splice.modes.api.ModeCatalog
import splice.modes.api.ModeKind
import splice.modes.api.ModeRule
import splice.modes.api.ModeState
import splice.modes.api.ModeStore
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference

internal class DaemonModes(
    catalog: ModeCatalog,
    settings: Map<String, ModeSetting>,
    /** Every provider splice.toml declares, in its order: the names `[modes.<name>] heads.<key>` may switch. */
    val providers: List<String>,
    private val stateDir: Path,
    /** The names of the person's own MCP servers; none where null. */
    private val theirs: PersonMcpNames? = null,
    /** The names of modes loaded from external mod archives. */
    private val externalNames: Set<String> = emptySet(),
) {
    private val fixed = catalog
    var folder: FolderModes? = null
    var projects: ProjectTools? = null
    val projectModes: ProjectModes? get() = projects?.jars
    val catalog: ModeCatalog get() = folder?.catalog ?: fixed
    private val switches = AtomicReference(settings)
    private val stores = ConcurrentHashMap<String, ModeStore>()

    /** splice.toml's switches as they stand now. */
    val settings: Map<String, ModeSetting> get() = switches.get()

    /** The switches after a write to splice.toml: the next request of any session follows them. */
    fun follow(settings: Map<String, ModeSetting>) {
        switches.set(settings)
    }

    fun mode(name: String): FoundMode? = catalog.mode(name)

    /** The mode's value for a session of [head] whose requests come from [caller] (ModeRule.forHead). */
    fun state(mode: FoundMode, head: String, caller: ModeCaller? = null): ModeState =
        ModeRule.forHead(mode.manifest, settings[mode.name], head, caller)

    /** The mode's every-head value for [caller] (ModeRule.everyHead). */
    fun everyHead(mode: FoundMode, caller: ModeCaller? = null): ModeState =
        ModeRule.everyHead(mode.manifest, settings[mode.name], caller)

    /** The door modes with tools that are on for a session of [head] whose requests come from [caller], in name
     *  order. Request-lifecycle-only modes (zero tools) run through [hooksOn] and never enter the tool surface. */
    fun offered(head: String, caller: ModeCaller): List<FoundMode> = catalog.modes.filter { mode ->
        mode.manifest.kind == ModeKind.DOOR && mode.tools.isNotEmpty() && state(mode, head, caller).on
    }

    /** Every mode on for a session of [head] whose requests come from [caller], door or mcp: what may hook it. */
    fun hooksOn(head: String, caller: ModeCaller): List<FoundMode> = catalog.modes.filter { mode ->
        state(mode, head, caller).on && mode.hooks.isNotEmpty()
    }

    /** Whether [mode] is an mcp mode whose server name the person's own MCP server has, which keeps it. */
    fun taken(mode: FoundMode): Boolean =
        mode.manifest.kind == ModeKind.MCP && theirs?.names()?.contains(mode.manifest.server) == true

    /** Whether [mode] was loaded from an external mod archive rather than built into splice. */
    fun isExternal(mode: FoundMode): Boolean = mode.name in externalNames || folder?.discovered(mode) == true

    fun store(mode: String): ModeStore = stores.computeIfAbsent(mode) { FileModeStore(stateDir, it) }
}
