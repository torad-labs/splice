// PORT-OF: server/launcher/{assemble-env,ensure-proxy}.mjs exec-recipe @ pre-public-port-baseline, as a daemon
// endpoint (P4-LAUNCH). The bin shim POSTs /launch{head}; the daemon materializes the head's Claude
// config (P5-PREP) and returns the exec recipe. Env recipe restored to Node fidelity — the minimal
// version broke two things: (1) Claude Code fell back to Anthropic /login because it saw a custom
// ANTHROPIC_API_KEY instead of an ANTHROPIC_AUTH_TOKEN bearer; (2) only the pinned model showed
// because CLAUDE_CODE_ENABLE_GATEWAY_MODEL_DISCOVERY wasn't set, so the /model picker never queried
// /v1/models. The bearer stays. Discovery was retired on 2026-08-30 for a materialized roster per head, and came
// back with head-catalog (Nov 19, 2026: one list, the Splice gateway's, in every session): a head's command
// starts Claude Code in its gateway mode at the Splice gateway (GatewayMode), in the head's own folder and on the
// head's own model, and splice hands it no list of its own anywhere: no roster, no picker cache, no modelOverrides
// and no tier variables. The gateway's /v1/models is the one list (GatewayModels), and its routing runs a turn on the
// head and login of the model it names. A head that forwards the person's own Claude login, which the gateway never
// carries, keeps its own way to Anthropic, with no list of splice's either; a command another machine serves (LAN
// share) keeps its own address and its tiers.
package splice.launch.recipe

import splice.client.ClaudeConfigMaterializer
import splice.client.mcp.HubLaunchArgs
import splice.client.mcp.McpHubLaunch
import splice.client.mcp.OwnMcpLaunch
import splice.client.resume.MovingTrust
import splice.client.resume.ResumeAcrossHeads
import splice.client.resume.TranscriptModelRewrite
import splice.client.wrap.WrapProfile
import splice.client.wrap.WrapStateRead
import splice.client.wrap.WrappedHead
import splice.core.util.EnvReader
import splice.launch.LaunchHeads
import splice.launch.LaunchNotices
import splice.launch.LaunchOutcome
import splice.launch.LaunchRecipe
import splice.launch.LaunchSpec
import splice.launch.RemoteCommands
import splice.storage.io.PathProbe
import splice.storage.process.LaunchOwners
import splice.topology.TopologyStatePaths

// LaunchSpec + LaunchRecipe live in LaunchTypes.kt (concentration, 2026-08-19).

public class LaunchService(
    materializer: ClaudeConfigMaterializer,
    claudeBinary: String = "claude",
    envReader: EnvReader = EnvReader(System::getenv),
    /** V4-115 cross-head `-r SESSION_ID`. A defaulted collaborator, not a wired one: the daemon's
     *  composition root (ControlPlane) constructs LaunchService with a materializer alone, and a
     *  cross-head resume needs no daemon state — only the sibling config dirs the spec carries. */
    private val resumeAcrossHeads: ResumeAcrossHeads = ResumeAcrossHeads(),
    /** V4-129 review: the daemon's ONE wrap of the default `claude` command. The /api/claude-head
     *  routes act on this instance and the /launch route resolves a wrapped `claude` through it, so
     *  the wrap that is written and the wrap a launch reads are one object over one home (ControlPlane
     *  passes the daemon's). Carried here because LaunchService is the one launch object the control
     *  server is handed; the default is the real home, exactly what ClaudeHeadRoutes defaulted to. */
    public val wrap: WrappedHead = WrapProfile(TopologyStatePaths(envReader).current()).head(),
    /** V4-129: the real absolute claude binary when the default `claude` command is WRAPPED —
     *  app/src/main/dist/bin/splice-launch execs argv[0] by resolving it through PATH, and a wrapped `claude` on PATH
     *  IS the shim, so planting the bare [claudeBinary] string there would make EVERY head's launch
     *  (not only a wrapped one) recurse into itself. Defaulted to [wrap], a REAL reader (not a no-op),
     *  so this self-protection holds from day one: the state file it reads simply does not exist
     *  until wrap is used, at which point it answers bare `claude` exactly like today. Read PER LAUNCH,
     *  never cached — wrap/unwrap can flip between two requests — and its answer is acted on where argv[0] is chosen. */
    wrapState: WrapStateRead = wrap,
    /** Which moves are in flight (MovingTrust), so a resume of one carries the trust he granted in the folder it is
     *  moving out of. A defaulted collaborator that reads the daemon's own state dir; ControlPlane passes the
     *  daemon's, and a tree with no record in flight answers null for every launch. */
    moving: MovingTrust = MovingTrust(TopologyStatePaths(envReader).current().movingTrustDir),
    /** Immutable collaborators plugged in at construction (Wave 6-A). */
    public val plugins: LaunchPlugins = LaunchPlugins(),
    owners: LaunchOwners = LaunchOwners(TopologyStatePaths(envReader).current().stateDir),
) {
    /** The control plane binds a successful local recipe to the shim PID that execs the harness. */
    public fun interface PeerLaunch {
        public suspend fun attach(caller: LaunchCaller, recipe: LaunchRecipe): LaunchRecipe
    }

    public val loginGuard: LaunchLoginGuard? get() = plugins.loginGuard
    public val hubLaunch: McpHubLaunch? get() = plugins.hubLaunch
    public val ownMcp: OwnMcpLaunch? get() = plugins.ownMcp
    public val peerLaunch: PeerLaunch? get() = plugins.peerLaunch
    public val launchNotices: LaunchNotices? get() = plugins.launchNotices
    public val remotes: RemoteCommands? get() = plugins.remotes
    public val speeds: LaunchSpeeds? get() = plugins.speeds
    public val door: ClaudeDoor? get() = plugins.door

    /** head-catalog: what a head's command changes in its launch to start on the Splice gateway. */
    private val onGateway = GatewayLaunch(owners)

    /** What a launch of `claude` on the [door] runs. */
    internal val onDoor = DoorRecipe(wrap, wrapState, claudeBinary, envReader, plugins = plugins)

    private val doorMcp = DoorMcp(wrap, plugins)

    /** The MCP hub's servers for a session Claude Desktop starts over the config home [root], the person's own when
     *  null, in the words that go before its own. */
    internal fun desktopMcp(root: String?, caller: LaunchCaller, claude: String): HubLaunchArgs =
        doorMcp.hosted(root, caller, claude)

    /** What a launch merges with the environment it inherits: NO_PROXY and the custom headers. */
    private val ambient = LaunchAmbient(envReader)

    /** How the head's effort reaches the Claude Code this launch starts. */
    private val effort = LaunchEffort()

    /** V4-183 and V4-115: what a launch resumes, and what the operator is told about it. */
    private val resume = LaunchResume(resumeAcrossHeads, moving)

    private val prep = LaunchPrep(materializer, claudeBinary, wrapState, onGateway, effort, resume, plugins)
    private val recipeBuilder = LaunchRecipeBuilder(materializer, onGateway, ambient, effort, resume, plugins)

    /** Continue on targets the local door's own home. A profile or a caller's private config root is never a
     *  destination for a head's transcript. The door recipe clears an inherited head directory. */
    internal fun continueOnDoor(
        args: List<String>,
        caller: LaunchCaller,
        heads: LaunchHeads,
        recipe: LaunchRecipe,
    ): LaunchOutcome.Refused? {
        val home = wrap.ownHome().configDir
        val root = recipe.env["CLAUDE_CONFIG_DIR"]
            ?: caller.inheritedConfigDir?.takeUnless { "CLAUDE_CONFIG_DIR" in recipe.unset }
        if (!root.isNullOrEmpty() && PathProbe.spelled(root)?.normalize() != home) return null
        return resume.toDoor(args, caller, heads, home)
    }

    /** The resume hook shares the launch's rewrite and selected original-store root. */
    public val transcriptRewriter: TranscriptModelRewrite
        get() {
            return resumeAcrossHeads.rewriter
        }

    /** Materialize the head's config + build the exec recipe. Safe by default: the flag is added
     *  ONLY when [dangerouslySkipPermissions] is true, and doing so returns a non-null warning.
     *
     *  [keyPresentNow] (DR-81) is the LAUNCH-time key-presence read (LaunchHead.keyPresence).
     *  The spec is assembled once at boot and carries the capture capability ungated; whether the
     *  paste-your-key hook and advertiser materialize is decided here, per launch — `splice key
     *  set` promises live pickup, and a present key must disarm both (an accidental paste would
     *  silently OVERWRITE the working credential — review of #75). */
    public fun launchOutcome(
        spec: LaunchSpec,
        extraArgs: List<String>,
        dangerouslySkipPermissions: Boolean,
        keyPresentNow: Boolean = true,
        caller: LaunchCaller = LaunchCaller(),
    ): LaunchOutcome {
        val prepared = when (val stage = prep.prepare(spec, extraArgs, keyPresentNow, caller)) {
            is PreparedLaunch.Refused -> return stage.refusal
            is PreparedLaunch.Ready -> stage
        }
        val skipFlag = SKIP_PERMISSIONS_FLAG.takeIf { dangerouslySkipPermissions }
        return recipeBuilder.build(prepared, extraArgs, skipFlag, caller)
    }
}

/** Added to argv only when the caller explicitly opted in to `dangerouslySkipPermissions`. */
private const val SKIP_PERMISSIONS_FLAG = "--dangerously-skip-permissions"

// why: who a launch is for, in the words a mode's manifest uses for its callers (modes/README.md, `[callers] off`).
internal const val OWN_MCP_CALLER_DOOR: String = "door"
