// NEW: the modes as the running daemon holds them (modes/README.md): the one catalog boot read, splice.toml's
// `[modes.<name>]` switches as they stand now (the switch updates them with its write, and the door reads them per
// request), the providers splice.toml declares, in its order (0.7.0: a mode is switched per provider, and a head's
// name is no provider), and each mode's store. An mcp mode whose server name is one of the person's own MCP servers
// yields the name to theirs (taken): it is not served at that address, not listed for a launch or for Claude Desktop,
// and its row says so, so their server is never replaced.
package splice.modeshost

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

public class DaemonModes(
    catalog: ModeCatalog,
    settings: Map<String, ModeSetting>,
    /** Every provider splice.toml declares, in its order: the names `[modes.<name>] heads.<key>` may switch. */
    public val providers: List<String>,
    private val stateDir: Path,
    /** The names of the person's own MCP servers; none where null. */
    private val theirs: McpNames? = null,
    /** The modes loaded from the archives `[[mods.jar]]` pins, by name, each with its archive. */
    private val pinned: Map<String, Path> = emptyMap(),
    public val folder: FolderModes? = null,
    internal val projects: ProjectTools? = null,
) {
    private val fixed = catalog
    public val projectModes: ProjectModes? get() = projects?.jars

    /** The calls of projects' tools this daemon answers for the one before it; none where it serves no projects. */
    public val projectCalls: ProjectToolCalls? = projects?.let { ProjectToolCalls(it, this) }
    public val catalog: ModeCatalog get() = folder?.catalog ?: fixed
    private val switches = AtomicReference(settings)
    private val stores = ConcurrentHashMap<String, ModeStore>()

    /** splice.toml's switches as they stand now. */
    public val settings: Map<String, ModeSetting> get() = switches.get()

    /** The switches after a write to splice.toml: the next request of any session follows them. */
    public fun follow(settings: Map<String, ModeSetting>) {
        switches.set(settings)
    }

    /** Mode [name]'s switches after a write to its table, null when it has none; every other mode keeps its own. */
    internal fun follow(name: String, setting: ModeSetting?) {
        switches.updateAndGet { held -> if (setting == null) held - name else held + (name to setting) }
    }

    public fun mode(name: String): FoundMode? = catalog.mode(name)

    /** The mode's value for a session of [head] whose requests come from [caller] (ModeRule.forHead), or its every-head
     *  value where no head is named. */
    public fun state(mode: FoundMode, head: String?, caller: ModeCaller? = null): ModeState {
        if (head == null) return everyHead(mode, caller)
        return ModeRule.forHead(mode.manifest, settings[mode.name], head, caller)
    }

    /** The mode's every-head value for [caller] (ModeRule.everyHead). */
    public fun everyHead(mode: FoundMode, caller: ModeCaller? = null): ModeState =
        ModeRule.everyHead(mode.manifest, settings[mode.name], caller)

    /** The door modes with tools that are on for a session of [head] whose requests come from [caller], in name
     *  order. Request-lifecycle-only modes (zero tools) run through [hooksOn] and never enter the tool surface. */
    public fun offered(head: String, caller: ModeCaller): List<FoundMode> = catalog.modes.filter { mode ->
        mode.manifest.kind == ModeKind.DOOR && mode.tools.isNotEmpty() && state(mode, head, caller).on
    }

    /** Every mode on for a session of [head] whose requests come from [caller], door or mcp: what may hook it. */
    public fun hooksOn(head: String, caller: ModeCaller): List<FoundMode> = catalog.modes.filter { mode ->
        state(mode, head, caller).on && mode.hooks.isNotEmpty()
    }

    /** Whether [mode] is an mcp mode whose server name the person's own MCP server has, which keeps it. */
    public fun taken(mode: FoundMode): Boolean =
        mode.manifest.kind == ModeKind.MCP && theirs?.names()?.contains(mode.manifest.server) == true

    /** Whether [mode] was loaded from an external mod archive rather than built into splice. */
    public fun isExternal(mode: FoundMode): Boolean = mode.name in pinned || folder?.discovered(mode) == true

    /** The archive `[[mods.jar]]` pins [mode] in, or null when that is not where it came from. */
    public fun pinnedArchive(mode: FoundMode): Path? = pinned[mode.name]

    public fun store(mode: String): ModeStore = stores.computeIfAbsent(mode) { FileModeStore(stateDir, it) }
}

/** Live MCP names owned by the user take precedence over a mode with the same name. */
public fun interface McpNames {
    public fun names(): Set<String>
}
