// NEW: recipe assembly stage of LaunchService.launchOutcome (Wave 6-A): builds the launch environment,
// scrubbed unset list, argv, settings overlay, MCP hub args, and operator warnings from a PreparedLaunch.
package splice.launch.recipe

import splice.client.ClaudeConfigMaterializer
import splice.client.desktop.FIRST_PARTY_ENV
import splice.client.desktop.GATEWAY_DISCOVERY
import splice.client.desktop.providerSwitches
import splice.client.mcp.HubLaunchArgs
import splice.client.mcp.HubLaunchFor
import splice.client.wrap.WrappedLaunch
import splice.core.GATEWAY_VERSION
import splice.core.client.ClaudeTiers
import splice.core.client.LAUNCH_PROVIDER_HEADER
import splice.core.client.NO_HOLD_HEADER
import splice.core.client.SPLICE_CLIENT_HEADER
import splice.core.process.LaunchMarker
import splice.core.topology.CLAUDE_COMMAND
import splice.launch.LaunchOutcome
import splice.launch.LaunchSpec
import java.nio.file.Path

internal class LaunchRecipeBuilder(
    private val materializer: ClaudeConfigMaterializer,
    private val onGateway: GatewayLaunch,
    private val ambient: LaunchAmbient,
    private val effort: LaunchEffort,
    private val resume: LaunchResume,
    private val plugins: LaunchPlugins,
) {
    /** Assemble the final exec recipe from a [PreparedLaunch.Ready]. */
    fun build(
        prepared: PreparedLaunch.Ready,
        extraArgs: List<String>,
        skipPermissionsFlag: String?,
        caller: LaunchCaller,
    ): LaunchOutcome.Ready {
        val wrapped = caller.wrapped
        val specs = prepared.specs
        val resumed = prepared.resume
        val spec = specs.spec
        val held = specs.held
        // V4-445: Claude Code reads ~/.claude.json only while CLAUDE_CONFIG_DIR is unset. Set to the vanilla dir it
        // reads ~/.claude/.claude.json, a file that holds none of the operator's mcpServers, projects or account.
        val environment = prepared.speed.environment(launchEnvironment(spec, held, prepared.slots, caller))
        val hub = hubArgs(caller, wrapped, specs.effective, prepared.claude, extraArgs)
        val argv = buildList {
            // V4-129: the real absolute path when `claude` on PATH is currently the wrap shim itself
            // (see [LaunchService]'s wrapState KDoc) — bare claudeBinary otherwise, byte-identical to every launch
            // before this row.
            add(prepared.claude)
            skipPermissionsFlag?.let(::add)
            // a launch on macOS carries splice's mark in its --settings, the one sign of it a hardened claude's
            // arguments keep there (LaunchMarker); elsewhere the arguments are as they were
            val overlay = overlayOf(caller, held, specs.keyed)
                ?: onGateway.overlay(specs.captured, caller.gateway)
            addAll(LaunchMarker.settingsArgs(overlay))
            addAll(hub.args + effort.args(held)) // the effort after the hub's: a relaunch reads it as its own
            // NB: no --model — the active model is ANTHROPIC_MODEL + settings.json, so the /model
            // picker (populated by the materialized bare-id roster) can freely switch. Forcing it locked the row.
            // V4-169: a session another head wrote goes on as the copy the client resumes.
            addAll(resume.resumingAs(resumed.asked, resumed.adoption))
        }
        val warnings = listOf(resume.warning(resumed.adoption), resumed.bounded.warning, hub.warning)
        val warning = warningOf(spec, skipPermissionsFlag != null, warnings + prepared.notices, caller)
        onGateway.record(caller.launch, spec.signIn.headKey, caller.gateway)
        return LaunchOutcome.Ready(environment.recipe(argv, warning, caller, plugins.launchNotices))
    }

    /** The launch's warnings in one line, and on a line of its own after them the notice of a custom head:
     *  door-default, decision 7 as head-catalog changed it, every custom head's launch says custom heads are deprecated
     *  and will be removed in a coming release, and what to type instead, `claude` on its head too (a head itself);
     *  `claude` on the Splice gateway runs no head and says nothing of it (DoorRecipe). */
    private fun warningOf(spec: LaunchSpec, skip: Boolean, warnings: List<String?>, caller: LaunchCaller): String? {
        val notice = caller.command?.let { HeadsDeprecated().said(it, spec, caller.gateway, plugins.door) }
        return listOfNotNull(launchWarning(spec, skip, warnings), notice).takeIf { it.isNotEmpty() }?.joinToString("\n")
    }

    /** A wrapped launch's --settings overlay: the status line, splice's launch mark on macOS, the key helper of a head
     *  that checks the turn key (Oct 26), and [head]'s startup hook, so the session is recorded as the head's (round 6
     *  of #247). No model list (head-catalog). Null for a launch that materialized its own settings. */
    private fun overlayOf(caller: LaunchCaller, held: LaunchSpec, head: LaunchSpec): String? {
        val wrapped = caller.wrapped ?: return null
        val hooks = materializer.startupHook(head.trees.own, head.signIn.headKey)
        return wrapped.settingsOverlay(held.gateway.statuslineCommand, LaunchMarker.here, held.helpers, hooks)
    }

    /** MCP hub step 6: what the hub adds to this launch. A wrapped launch reads the user's own config home and falls
     *  back to the V4-445 file; a head's launch reads the head's home. [asked], the person's words, decide whether it
     *  takes any (OwnServersAsked), and whether the daemon's own servers join them. */
    private fun hubArgs(
        caller: LaunchCaller,
        wrapped: WrappedLaunch?,
        effective: LaunchSpec,
        claude: String,
        asked: List<String>,
    ): HubLaunchArgs {
        val launch = HubLaunchFor(
            configDir = wrapped?.configDir ?: effective.trees.own,
            folder = caller.absoluteCwd(),
            launch = caller.launch,
            claude = Path.of(claude),
            overlayHead = effective.signIn.headKey.takeIf { wrapped != null },
        )
        val hub = plugins.hubLaunch?.takeUnless { OwnServersAsked().leftOut(asked) }
        val carried = hub?.args(launch) ?: HubLaunchArgs(emptyList())
        // a wrapped launch is the door's; a head's own launch is its head's, in the words a mode's manifest uses
        val asking = if (wrapped == null) OWN_MCP_CALLER_HEAD else OWN_MCP_CALLER_DOOR
        val head = effective.signIn.headKey
        return plugins.ownMcp?.let { carried.copy(args = it.added(carried.args, head, asking, asked)) } ?: carried
    }

    /** Everything the operator must be told about this launch, in one sentence. A cross-head adoption
     *  is ANNOUNCED (it is an explicit act on one named session, not a shared tree); a resume that
     *  found nothing is refused in words before Claude Code refuses the id itself. Every id these
     *  sentences carry has passed ResumeAcrossHeads' session-id shape check, so none of them can
     *  forge a line in the shim's stderr. */
    private fun launchWarning(
        spec: LaunchSpec,
        dangerouslySkipPermissions: Boolean,
        others: List<String?>,
    ): String? {
        val danger = "dangerouslySkipPermissions engaged for ${spec.trees.own}: $DANGER"
            .takeIf { dangerouslySkipPermissions }
        return (listOf(danger) + others).filterNotNull().takeIf { it.isNotEmpty() }?.joinToString("; ")
    }

    /** Vars a launched head must SCRUB from the inherited environment: app/src/main/dist/bin/splice-launch execs
     *  `env` WITHOUT -i, so a head launched from inside another head's session inherits the OUTER
     *  recipe (the same mechanism that let the mgmt key reach a native head — DR-30). Three
     *  classes: (1) a foreign head strips the client's Anthropic session; a native head keeps it —
     *  those variables ARE the credential being forwarded, and it takes out the outer recipe's word that hides
     *  /login and /logout, its one way to heal that credential. (2) Gateway model discovery, retired:
     *  an ambient =1 would re-add the wrapped /v1/models spelling this recipe keeps out of the
     *  picker. (3) Every alias-tier triplet this head does NOT emit — an explicit-slots head that
     *  omits a tier must not let the outer head's value leak through and point that tier at a
     *  model this head cannot serve (codex redo verdict, 2026-08-30). */
    private fun launchEnvironment(
        spec: LaunchSpec,
        held: LaunchSpec,
        slots: List<Pair<String, String>>,
        caller: LaunchCaller,
    ): LaunchEnvironment {
        val wrapped = caller.wrapped
        val gateway = caller.gateway
        val auth = if (spec.gateway.forwardClientAuth) {
            emptyList()
        } else {
            listOf(
                "ANTHROPIC_API_KEY",
                "CLAUDE_CODE_OAUTH_TOKEN",
                "CLAUDE_CODE_OAUTH_REFRESH_TOKEN",
            ) + helperShadows(spec)
        }
        val emitted = slots.map { it.first }.toSet()
        val absentTiers = ClaudeTiers.names.filterNot { it in emitted }.flatMap(ClaudeTiers::variables)
        val dirs = listOf(spec.trees.own) + spec.trees.siblings
        val config = wrapped?.configRootUnsets(caller.inheritedConfigDir, dirs).orEmpty()
        // V4-449: what this head no longer plants must not leak in from an outer head's session either.
        // `claude` is the person's own command, whatever head it runs on: only another head's names its provider.
        val provider = gateway?.provider?.takeIf { caller.command != CLAUDE_COMMAND }
        val own = { tiers: List<Pair<String, String>> -> buildEnv(held, tiers, caller.ambient, provider) }
        val planted = (gateway?.let { onGateway.env(own(emptyList()), held, it) } ?: own(slots)) +
            effort.env(held)
        val clientModels = if (spec.gateway.clientModels) {
            LaunchModelEnvironment.inherited(planted)
        } else {
            emptyList()
        }
        val env = if (wrapped == null) planted else planted - CONFIG_DIR_ENV
        // Claude Code's provider switches, cleared from every launch: a shell inside a Code tab session carries the
        // desktop door's, and a session that inherits any of them goes past its head. (4) the word that the address is
        // Anthropic's own, which only a head that reaches Anthropic plants: a translated head launched from inside a
        // Claude session must not inherit it. On the gateway: every way past it and every list but its own.
        val unset = auth + GATEWAY_DISCOVERY + absentTiers + clientModels + config + providerSwitches +
            listOfNotNull(FIRST_PARTY_ENV.takeUnless { spec.gateway.reachesAnthropic }) +
            LOGIN_SWITCHES + LaunchTelemetry.cleared(held) + gateway?.let { onGateway.unset }.orEmpty()
        return LaunchEnvironment(env, unset.distinct() - env.keys)
    }

    /** Oct 26 (key rotation): Claude Code prefers an ANTHROPIC_AUTH_TOKEN over the key helper and then never runs the
     *  helper again, not even after a 401 (read in the 2.1.310 binary), so one an outer session would pass down is
     *  scrubbed from a launch whose turn key comes from the helper. */
    private fun helperShadows(spec: LaunchSpec): List<String> =
        if (spec.gateway.keyHelper != null) listOf("ANTHROPIC_AUTH_TOKEN") else emptyList()

    /** What [spec]'s launch sets with its tiers [slots], beside [callerAmbient] (LaunchCallerAmbient), for a command
     *  whose own calls stay on [provider]. */
    private fun buildEnv(
        spec: LaunchSpec,
        slots: List<Pair<String, String>>,
        callerAmbient: LaunchCallerAmbient,
        provider: String?,
    ): Map<String, String> {
        val noHold = callerAmbient.noHold == true
        val wallMs = LaunchClientTimers.wallMs(spec.gateway.apiTimeoutMs, noHold)
        return buildMap {
            // LAN share: a command another machine serves goes to that machine's address, never through this one.
            put("ANTHROPIC_BASE_URL", spec.gateway.remote ?: "http://127.0.0.1:${spec.gateway.port}")
            // AUTH_TOKEN (bearer), NOT API_KEY — a bearer avoids Claude Code's custom-api-key
            // approval flow. The head validates this per-install credential before any quota-
            // consuming work. Only a PLANTED bearer is put here (a LAN share's word): a gateway head's
            // session reads its turn key through the apiKeyHelper its settings carry, which Claude Code
            // runs again after a 401, so a rotated key never strands it (Oct 26). A native-auth head plants
            // NOTHING: the client's own credential must reach the head untouched, and this would override it.
            spec.gateway.plantedToken?.let { put("ANTHROPIC_AUTH_TOKEN", it) }
            put(CONFIG_DIR_ENV, spec.trees.own.toString())
            // NO gateway model discovery: the picker reads the materialized roster (settings.json
            // availableModels + .claude.json additionalModelOptionsCache) — see LaunchService header for why
            // the wrapped /v1/models spelling must never reach the picker.
            putAll(LaunchModelEnvironment.models(spec, slots))
            putAll(LaunchModelEnvironment.windows(spec))
            putAll(LaunchModelEnvironment.compactPercent)
            // The default only: splice-launch keeps a MAX_THINKING_TOKENS the caller already set, so a headless caller
            // that bounds its own thinking keeps that bound.
            put("MAX_THINKING_TOKENS", "128000")
            // The client's own timers and retry limits, so the head's wall decides every turn (LaunchClientTimers).
            putAll(LaunchClientTimers.of(spec.gateway.apiTimeoutMs, noHold))
            // Server mode (F8): Claude Code's own telemetry goes to its server's relay, when the server has one.
            putAll(LaunchTelemetry.env(spec))
            // Failure-handling slice 5: the same timeout, told to the head on every request, so a turn held for a reset
            // fits the session that sent it (a session launched before this reads as the 960 s every session had).
            // The shim adds the caller's own custom headers before these (LaunchAmbient).
            val headers = ownHeaders(spec, noHold) + listOfNotNull(provider?.let { "$LAUNCH_PROVIDER_HEADER: $it" })
            putAll(ambient.customHeaders(wallMs, headers, stripNoHold = callerAmbient.noHold != null))
            putAll(ambient.noProxy(spec.gateway.remote, callerAmbient.noProxy))
            // Hide Claude Code's built-in Anthropic-account commands: in a gateway head, auth is the
            // proxy bearer above, so /login (a local-jsx command hardwired to platform.claude.com —
            // no hook or base-url override can reach it) and /logout are dead doors. These are the
            // CLI's own boolean env flags (Pe.bool over process.env), so the commands never register.
            //
            // A native-auth head keeps BOTH: its upstream really is Anthropic, so /login is a live
            // door and the only one that can heal a rejected credential — splice runs no sign-in
            // flow of its own for this head precisely because the client's still works.
            if (!spec.gateway.forwardClientAuth) {
                LOGIN_SWITCHES.forEach { put(it, "1") }
            }
            // Auto mode asks Anthropic's server to check each action. A translated head is not Anthropic, so that
            // check can never come back, and Claude Code stops the first checked action to tell the user their
            // gateway is incompatible. Say up front that the checks are the client's own. A Claude head, here or on
            // another machine (LAN share), reaches Anthropic and keeps the server's checks.
            if (!spec.gateway.reachesAnthropic) put("CLAUDE_CODE_AUTO_MODE_SERVER", "0")
            // The same head is Anthropic's API at splice's address, and the base URL's own companion variable says so.
            // Without it Claude Code takes the address for a gateway's and sends its small requests (the usage check
            // at startup, titles, summaries) on the session's main model instead of its small one. Anthropic answers
            // that bare usage check on most models with a 429, which Claude Code shows as a limit reached (Nov 17,
            // 2026: sessions started without the user settings that happened to carry the variable on that machine).
            if (spec.gateway.reachesAnthropic) put(FIRST_PARTY_ENV, "1")
            put("SPLICE", "1")
        }
    }

    /** splice's headers for [spec]'s session besides its client wall (LaunchAmbient.customHeaders): its window, on a
     *  head here that forwards the client's login the launch's proof, a team server's word that this is splice, and
     *  [NO_HOLD_HEADER] when the caller opted out of holds. */
    private fun ownHeaders(spec: LaunchSpec, noHold: Boolean): List<String> {
        // Server mode (F9): a team server's command names this laptop's splice, so an older one is told to upgrade.
        val client = listOfNotNull(spec.teamServer?.let { "$SPLICE_CLIENT_HEADER: $GATEWAY_VERSION" })
        val optOut = if (noHold) listOf("$NO_HOLD_HEADER: 1") else emptyList()
        return LaunchModelEnvironment.windowHeader(spec) + spec.gateway.proofLines + client + optOut
    }
}

/** Claude Code's switches that hide its own /login and /logout. */
private val LOGIN_SWITCHES = listOf("DISABLE_LOGIN_COMMAND", "DISABLE_LOGOUT_COMMAND")

/** The variable that moves Claude Code's whole config root, and its global .claude.json with it. */
private const val CONFIG_DIR_ENV = "CLAUDE_CONFIG_DIR"

// why: who a launch is for, in the words a mode's manifest uses for its callers (modes/README.md, `[callers] off`).
private const val OWN_MCP_CALLER_HEAD = "head"
