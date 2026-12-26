// NEW: preparation stage of LaunchService.launchOutcome (Wave 6-A): resolves the Claude binary, effective
// spec/slots, materializes head config (unless wrapped), and resolves bounded/named/cross-head resume.
package splice.launch.recipe

import splice.client.ClaudeConfigMaterializer
import splice.client.GlobalSettings
import splice.client.MaterializeSignIn
import splice.client.MaterializeSpec
import splice.client.SessionHelpers
import splice.client.SettingsQuestion
import splice.client.TrustedLaunch
import splice.client.resume.ContinueResolution
import splice.client.resume.SessionAdoption
import splice.client.wrap.WrapStateRead
import splice.client.wrap.WrappedLaunch
import splice.launch.LaunchOutcome
import splice.launch.LaunchSpec

/** Progressive views of one [LaunchSpec] computed during [LaunchPrep.prepare]. */
internal data class PreparedSpecs(
    val spec: LaunchSpec,
    val captured: LaunchSpec,
    val keyed: LaunchSpec,
    val effective: LaunchSpec,
    val held: LaunchSpec,
)

/** Resume state resolved after config materialization in [LaunchPrep.prepare]. */
internal data class PreparedResume(
    val bounded: ContinueResolution,
    val asked: List<String>,
    val adoption: SessionAdoption?,
)

/** Output of [LaunchPrep.prepare]: either refused before touching disk, or materialized and ready for recipe assembly. */
internal sealed class PreparedLaunch {
    data class Refused(val refusal: LaunchOutcome.Refused) : PreparedLaunch()

    data class Ready(
        val claude: String,
        val specs: PreparedSpecs,
        val slots: List<Pair<String, String>>,
        val speed: SpeedOffer,
        val resume: PreparedResume,
        val notices: List<String?>,
    ) : PreparedLaunch()
}

internal class LaunchPrep(
    private val materializer: ClaudeConfigMaterializer,
    private val claudeBinary: String,
    private val wrapState: WrapStateRead,
    private val onGateway: GatewayLaunch,
    private val effort: LaunchEffort,
    private val resume: LaunchResume,
    private val plugins: LaunchPlugins,
) {
    /** Resolve binary, materialize config when unwrapped, and resolve resume state for one launch. */
    fun prepare(
        spec: LaunchSpec,
        extraArgs: List<String>,
        keyPresentNow: Boolean,
        caller: LaunchCaller,
    ): PreparedLaunch {
        // ONE read, acted on here: argv[0] is chosen from it below, and a record that cannot name the real binary
        // while the shim stands in for `claude` ends the launch before anything is materialized.
        val choices = caller.ambient.choices
        val program = when (val chosen = choices.choose(wrapState, claudeBinary)) {
            is Program.Failed -> return PreparedLaunch.Refused(chosen.refusal)
            is Program.Ready -> chosen
        }
        val wrapped = caller.wrapped
        val captured = if (keyPresentNow) withoutTokenCapture(spec) else spec
        // head-catalog: a session on the gateway holds the gateway's key alone, as `claude` does: the head folder's
        // helper of its own turn key, kept there for the sessions launched before (GatewayLaunch.folderHelpers), is set
        // aside by the session's overlay (Claude Code 2.1.329 warns "Both ANTHROPIC_AUTH_TOKEN and apiKeyHelper set")
        val keyed = onGateway.keyed(captured, caller.gateway)
        val tree = wrapped?.let { keyed.copy(trees = keyed.trees.copy(own = it.configDir)) } ?: keyed
        // Telemetry the command's managed settings set is theirs, and splice then sends none (server mode, F8).
        val effective = withManagedTelemetry(tree)
        val slots = onGateway.slots(effective, caller.gateway)
        // V4-358: every choice above is made on the rows' own ids; what the client is HANDED is spelled here.
        val held = effort.given(effective.heldByClient(), extraArgs)
        // head-catalog: no head authors a roster, a picker cache or a saved model choice; the gateway's list is the one.
        val materialize = MaterializeSpec(
            configDir = effective.trees.own,
            policy = effective.policy,
            statuslineCommand = effective.gateway.statuslineCommand,
            signIn = MaterializeSignIn(
                loginCommand = effective.signIn.loginCommand,
                signsInOn = effective.signIn.signsInOn,
                tokenCapture = effective.signIn.tokenCapture,
                advertiseKeySetup = effective.signIn.advertiseKeySetup,
                loginOutcomeFile = effective.signIn.loginOutcomeFile,
                headKey = effective.signIn.headKey,
            ),
        )
        // V4-283: the folder-trust records the operator granted for this cwd, in any head, are carried in, and for
        // the resume of a move in flight, the folder it is moving out of: the one way home is ever trusted.
        val trust = caller.absoluteCwd()
            ?.let { TrustedLaunch(it, effective.trees.siblings, resume.movingFolder(extraArgs)) }
        // V4-445: a wrapped launch materializes NOTHING: it runs over the operator's own ~/.claude and ~/.claude.json,
        // which stay as they are, and carries the head's settings as a --settings overlay below.
        val built = try {
            materializeLaunch(materialize, trust, onGateway.folderHelpers(effective, captured), wrapped, choices)
        } catch (question: SettingsQuestion) {
            return PreparedLaunch.Refused(choices.settingsChoice(question))
        }
        // V4-276: a launch never writes a head's .credentials.json. V4-129 copied the selected stored
        // login over it here, and Claude Code's refresh tokens rotate, so every launch put back a
        // superseded token and upstream revoked the login (V4-237, V4-250). The live login is
        // Claude Code's own, and nothing puts a stored one back.
        // V4-115 AFTER the materialize, never before: the materializer is what guarantees
        // <configDir>/projects is a REAL head-owned directory (ProjectsLink un-links one an earlier
        // launch pointed elsewhere). Copying first would write through the very link this row removes.
        // V4-183 BEFORE the adoption: a bounded -c becomes a named resume, and a named resume is what
        // adoptResume judges. Read from the head's own index, a wrapped launch's too (round 6 of #247): the hook
        // route records every session of the head there, and nothing records one under ~/.claude.
        val bounded = resume.bounded(keyed.trees.own, extraArgs, caller.cwd)
        // a -r NAME of a session another command wrote is the id it stands for, so it is adopted as that id is
        val asked = resume.named(held, bounded.args, caller.cwd)
        val adoption = resume.adopt(held, asked, caller.cwd)
        return PreparedLaunch.Ready(
            claude = program.file,
            notices = listOf(program.notice, built.second),
            specs = PreparedSpecs(spec = spec, captured = captured, keyed = keyed, effective = effective, held = held),
            slots = slots,
            speed = built.first,
            resume = PreparedResume(bounded = bounded, asked = asked, adoption = adoption),
        )
    }

    /** Writes the head's config unless the launch is [wrapped], which materializes nothing. gpt-speed: a head signed in
     *  with ChatGPT also offers its pinned model's tiers as /fast and /ultrafast, which this answers; a wrapped launch
     *  offers none. */
    private fun materializeLaunch(
        spec: MaterializeSpec,
        trust: TrustedLaunch?,
        helpers: SessionHelpers,
        wrapped: WrappedLaunch?,
        choices: LaunchAnswers,
    ): Pair<SpeedOffer, String?> {
        val tiers = plugins.speeds?.takeIf { wrapped == null }?.offered(spec.signIn.headKey)
        val warning = if (wrapped == null) {
            materializer.materialize(spec, trust, helpers, tiers, choices.broken()).warning
        } else {
            GlobalSettings(wrapped.configDir.parent).problem()
        }
        return SpeedOffer(tiers) to warning
    }

    /** [spec] with no telemetry of splice's where its config tree's managed settings set telemetry of their own. */
    private fun withManagedTelemetry(spec: LaunchSpec): LaunchSpec {
        val server = spec.teamServer?.takeIf { it.telemetry != null } ?: return spec
        val own = plugins.managed.setsTelemetry(spec.trees.own)
        return if (own) spec.copy(teamServer = server.copy(telemetry = null)) else spec
    }

    private fun withoutTokenCapture(spec: LaunchSpec) =
        spec.copy(signIn = spec.signIn.copy(tokenCapture = null, advertiseKeySetup = false))
}
