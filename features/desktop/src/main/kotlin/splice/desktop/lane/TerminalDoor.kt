// NEW: door-default (docs/specs/door-default.md, decisions 1 and 3). The terminal's `claude` as the door's second
// caller: its key, its lane record and the rule that reads it, kept apart from Desktop's so Desktop's switch and key
// leave it as it is; and, once the door opens, its lane, its caller and its launch. Split from DaemonDesktop, which
// builds the door both callers share.
package splice.desktop.lane

import splice.client.desktop.DoorHooks
import splice.client.desktop.DoorPickerRow
import splice.client.login.DoorLogin
import splice.client.resume.AuthHeaderFile
import splice.client.resume.ResumeHookTarget
import splice.core.config.UserHome
import splice.core.topology.Topology
import splice.core.util.LogSink
import splice.desktop.DoorCaller
import splice.desktop.catalog.DesktopLineup
import splice.desktop.catalog.DesktopProviders
import splice.launch.recipe.ClaudeDoor
import splice.launch.recipe.DoorLaunchSpec
import splice.launch.recipe.GatewayAt
import splice.launch.recipe.ProfileLaunch
import splice.storage.config.HeadConfigDirs
import splice.storage.config.StatePaths
import splice.storage.config.TurnKey
import splice.storage.mcp.McpUserRegistry
import splice.upstream.codemode.ProcessDispatchers

public class TerminalDoor(
    private val topology: Topology,
    statePaths: StatePaths,
    private val log: LogSink,
    private val turnKey: TurnKey? = null,
) : ClaudeDoor {
    private val key = TerminalKey(statePaths, log).held
    private val records = ClaudeLaneRecords(statePaths.claudeLaneFile, log)
    private val claudeHead = TopologyClaudeHead(topology)
    private val login = DoorLogin(UserHome.claudeDir(), statePaths.doorLoginDir)
    private val profiles = TerminalProfiles(
        topology.launch.profiles,
        UserHome.dir(),
        statePaths.launchProfilesDir,
        McpUserRegistry(statePaths),
        ProcessDispatchers().io(),
        topology.heads.map { (key, head) -> HeadConfigDirs.of(key, head.claude.configDir) },
    )
    private val joined = JoinedNotice(topology, statePaths.serverLoginsDir, ProcessDispatchers().io())
    private val doorHooks = DoorHooks(statePaths.doorLoginDir, log)

    /** `claude`'s launch once [open] has run; null before. */
    @Volatile
    private var launched: ClaudeDoorLaunch? = null

    /** The lane on [providers] at [door], and its caller. */
    public fun open(
        providers: DesktopProviders,
        door: String,
        hookTarget: ResumeHookTarget? = null,
        controlPort: Int? = null,
    ): Pair<ClaudeLane, DoorCaller> {
        val target = hookTarget ?: controlPort?.let { port ->
            turnKey?.let { ResumeHookTarget(port, AuthHeaderFile(it::headerFile)) }
        }
        val lane = ClaudeLane(records, key, providers, door, claudeHead, ClaudeLogin(login, log))
        launched = ClaudeDoorLaunch(lane, login, log, doorHooks, target)
        return lane to TerminalCaller(lane)
    }

    /** `claude`'s launch on the door; null before [open] and on the head lane. */
    override suspend fun launch(): DoorLaunchSpec? = joined.on(launched?.launch())

    /** Side-by-side launch (`splice launch claude` / `claude-splice`); always on the door once [open] has run. */
    override suspend fun launchSideBySide(): DoorLaunchSpec? = joined.on(launched?.launchSideBySide())

    /** `splice launch claude --profile <name>`: [side], the side-by-side launch as the route extended it, over the
     *  profile's folder, rebuilt first from the Claude folder [inheritedConfigDir] names when it is the person's. */
    override suspend fun launchProfile(name: String, side: DoorLaunchSpec, inheritedConfigDir: String?): ProfileLaunch =
        topology.switchedOff("launch.profiles.$name")?.let { ProfileLaunch.Refused(it.text()) }
            ?: profiles.launch(name, side, inheritedConfigDir)

    /** A launch of `[door.commands.<name>]` on the door; null for a name splice.toml gives no door command, and before
     *  [open]. */
    override suspend fun launchCommand(name: String): DoorLaunchSpec? =
        topology.door.commands[name]?.let { command ->
            joined.on(launched?.launchCommand(command.providerKey(topology.heads)))
        }

    override suspend fun launchLegacyHead(command: String): DoorLaunchSpec? =
        joined.on(launched?.launchLegacyHead(command, topology.providers.keys))

    /** Whether `claude` is on the door: read from the lane record, so it holds before [open] too. */
    override fun onDoor(): Boolean = records.lane(claudeHead) == DOOR_LANE

    /** The Splice gateway [head]'s command points its session at, on either lane, on the head's own pinned model;
     *  null before [open]. */
    override suspend fun gateway(head: String): GatewayAt? {
        val config = topology.heads[head]
        return launched?.gateway(config?.provider ?: head, config?.pinnedModel)
    }

    override fun headHere(): Boolean = claudeHead()

    /** The picker's rows of [lineup] as a launch of `claude` on the door lists them; none before [open]. */
    public fun rows(lineup: DesktopLineup): List<DoorPickerRow> = launched?.rowsOf(lineup).orEmpty()
}
