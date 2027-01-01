// NEW: v0.4.0 FEATURES.md §1 — `splice add <profile>` — a second provider without editing TOML.
// pick profile -> authenticate (the login verb's own flows) -> models -> local checks ALWAYS
// (candidate TOML parses, credential present, base URL answers, models listed where the dialect
// has a list) -> atomic save (a temp file next to splice.toml, then one rename) -> restart handling
// -> ONE optional short live turn through the Splice gateway -> the doctor + the model to pick in claude. Anything
// that stops the flow before the save leaves the previous file byte-identical. In features/configuration
// since LAYOUT-01: every line goes to [output], and app hands in the login flow, the daemon probe, the restart and
// the live turn (AddWiring). Nov 30, 2026 (0.7.0): heads are not supported, so the add writes `[providers.<key>]`
// alone; it links no command, and its live turn runs on the gateway as a `claude` session's turn does.
package splice.onboarding

import splice.core.terminal.BOLD
import splice.core.terminal.CYAN
import splice.core.terminal.DIM
import splice.core.terminal.GREEN
import splice.core.terminal.RED
import splice.core.terminal.RESET
import splice.core.terminal.TerminalOutput
import splice.core.terminal.YELLOW
import splice.core.topology.AuthKind
import splice.core.topology.gateway.GatewaySelectorPrefixes
import splice.core.util.Cancellables
import splice.core.util.EnvReader
import splice.core.util.SafeFailureText
import splice.daemonclient.BoundDaemon
import splice.daemonclient.DaemonSettings
import splice.storage.config.KeyStore
import splice.storage.config.KeyStorePath

internal const val ADD_PAD = 11

/** What keys.toml holds for a local runtime that takes no key. Readable on purpose: an operator who opens the file sees
 *  why a key with no secret in it is there. */
internal const val RUNTIME_KEY_PLACEHOLDER = "local-runtime-no-auth"

/** [output] is every line the verb prints; [errors] takes only what resolving the control port says
 *  about a broken splice.toml. [bindable] is for the heads a team's provider definition declares. */
internal class AddCommand(
    private val output: TerminalOutput,
    errors: TerminalOutput,
    private val checks: AddChecks,
    private val ports: AddPorts,
    bindable: HeadPortBindable = jdkPortBindable,
) {
    private val prepare = AddPrepare(output, checks, ports.prompt)
    private val settings = DaemonSettings(errors)
    private val texts = AddRefusalText()

    /** custom-provider (cp-install): `splice add provider <file|url>`, a team's published definition. */
    private val definitions = AddProviderCommand(output, errors, ports, bindable)

    suspend fun add(args: List<String>, env: EnvReader): Boolean {
        if (args.firstOrNull() == PROVIDER_WORD) return definitions.add(args.drop(1), env)
        val fitted = saveProfile(args, env) ?: return false
        val options = fitted.args.options
        val live = options.live ||
            (!options.yes && confirm("Run one short live turn on '${fitted.key}' through splice now?", false))
        return finish(fitted, env, live)
    }

    /** Setup batches these saves before one activation, even when no daemon is ready yet. */
    suspend fun saveProfile(args: List<String>, env: EnvReader): AddCandidate? {
        val parser = AddArgParser()
        val parsed = parser.parse(args)
        if (parsed == null) {
            parser.usage(output)
            return null
        }
        val candidate = prepare.candidate(parsed, env) ?: return null
        output.line("$BOLD${candidate.resolved.origin}$RESET$DIM: provider '${candidate.key}'$RESET")
        val authed = authenticate(candidate, env)
        val fitted = if (authed) checks.adoptUndeclaredWindows(candidate, AddProfiles(), env) else candidate
        val ok = authed && verified(fitted, env) && save(fitted, env)
        if (!ok) output.line("${YELLOW}nothing written$RESET: ${fitted.file.path} is unchanged")
        return fitted.takeIf { ok }
    }

    private suspend fun authenticate(c: AddCandidate, env: EnvReader): Boolean {
        if (c.provider.auth.kind == AuthKind.Client.wire) {
            output.line("  ${"auth".padEnd(ADD_PAD)} $CLAUDE_ACCOUNTS")
            return true
        }
        val credential = checks.credential(c, env)
        if (credential.ok) {
            val detail = if (c.resolved.provider.requiresKey) "credential already present" else credential.detail
            output.line("  ${"auth".padEnd(ADD_PAD)} $detail")
            return true
        }
        val ask = c.args.options.yes || confirm("Sign in to '${c.key}' now?", default = true)
        return if (ask) {
            ports.login(c.key, c.provider, c.topology)
        } else {
            output.line("  ${"auth".padEnd(ADD_PAD)} sign-in is required to add '${c.key}'")
            false
        }
    }

    private fun verified(c: AddCandidate, env: EnvReader): Boolean {
        val results = checks.all(c, live = false, env)
        results.forEach { r ->
            val glyph = if (r.ok) "$GREEN✓$RESET" else "$RED✗$RESET"
            output.line("  $glyph ${r.name.padEnd(ADD_PAD)} ${r.detail}")
        }
        return results.all { it.ok }
    }

    /** The only write (AddWrite): the file re-read first, then one rename. For a local runtime that takes no operator
     *  key, plants the non-secret placeholder in keys.toml only when absent and takes it back if the write is refused. */
    private fun save(c: AddCandidate, env: EnvReader): Boolean {
        val label = "saved".padEnd(ADD_PAD)
        val placeholder = LocalKeyPlaceholder(output, env, c)
        val planted = placeholder.plant(label) ?: return false
        return when (val written = AddWrite().write(c.file)) {
            is AddWritten.Refused -> {
                if (planted) placeholder.unplant()
                output.line("  $RED✗$RESET $label ${c.file.path} ${texts.cliStale(written)}")
                false
            }
            AddWritten.Written -> true.also {
                output.line("  $GREEN✓$RESET $label ${c.file.path} (+${c.file.adds})")
            }
        }
    }

    /** True when the provider is reachable as printed: the daemon not running (it serves the provider when it starts),
     *  restarted, or deliberately left for `splice restart`. A restart that was asked for and failed is false, and the
     *  footer says what to run instead of a model that would not be served yet. */
    private fun finish(c: AddCandidate, env: EnvReader, live: Boolean): Boolean {
        val port = settings.controlPort(c.topology, env)
        val daemon = ports.daemonStatus(port)
        ports.activationProblem(daemon, port)?.let { problem ->
            output.line(problem)
            ports.doctor(env)
            return false
        }
        val daemonLabel = "daemon".padEnd(ADD_PAD)
        val activated = when {
            daemon == BoundDaemon.Free -> true.also {
                output.line("  $daemonLabel not running; it serves '${c.key}' when it starts")
            }
            c.args.options.yes || confirm("Restart the daemon so it serves '${c.key}' now?", default = true) ->
                ports.restart()
            // Needed (V4-227 sweep): the daemon reads splice.toml at start, so a new provider waits for one.
            else -> true.also {
                output.line("  $daemonLabel serves '${c.key}' from its next start: ${CYAN}splice restart$RESET")
            }
        }
        output.line("")
        useLine(c, activated, daemonLabel)
        if (live) liveCheck(c, env, activated)
        output.line("  ${"checkup".padEnd(ADD_PAD)} ${CYAN}splice doctor$RESET")
        ports.doctor(env)
        return activated
    }

    /** How to reach the provider's models now, or what to run first when the restart failed. */
    private fun useLine(c: AddCandidate, activated: Boolean, daemonLabel: String) {
        if (!activated) {
            val then = "run ${CYAN}splice restart$RESET, then $CYAN$LAUNCH_CLAUDE$RESET"
            output.line("  $RED✗$RESET $daemonLabel restart failed. '${c.key}' is saved; $then")
            return
        }
        if (c.resolved.ownModels) {
            output.line(
                "  Claude provider saved. Uses your Claude Code sign-in from ~/.claude read-only, or accounts added " +
                    "on splice's accounts page. Check models: splice status",
            )
            return
        }
        val pick = staticSelector(c)?.let { "/model $CYAN$it$RESET" }
            ?: "'${c.key}' models are discovered automatically in /model"
        output.line("  ${"use".padEnd(ADD_PAD)} $CYAN$LAUNCH_CLAUDE$RESET, then $pick")
    }

    /** The first model this add writes, as `/model` names it; null when it writes none (API-discovered providers). */
    private fun staticSelector(c: AddCandidate): String? = c.models.firstOrNull()
        ?.let { if (c.resolved.ownModels) it else GatewaySelectorPrefixes.canonical(c.key) + it }

    /** The model a live check runs: the declared selector if any, else the first model returned by the provider's
     *  live `/models` endpoint (or `"claude"` for client-auth Claude). */
    private fun liveSelector(c: AddCandidate, env: EnvReader): String? {
        staticSelector(c)?.let { return it }
        val discovered = (checks.listedModels(c.provider, c.key, env) as? ListedModels.Listed)
            ?.ids?.firstOrNull()
        return when {
            c.resolved.ownModels -> discovered ?: "claude"
            discovered != null -> GatewaySelectorPrefixes.canonical(c.key) + discovered
            else -> null
        }
    }

    private fun liveCheck(c: AddCandidate, env: EnvReader, activated: Boolean) {
        val chosen = if (activated) liveSelector(c, env) else null
        val result = when {
            !activated -> AddLiveResult(false, "the daemon must be restarted before the gateway serves '${c.key}'")
            chosen == null -> AddLiveResult(false, "no model discovered from '${c.key}' yet for a live turn")
            else -> Cancellables.runCatchingBestEffort {
                ports.liveTurn(c.key, chosen, env)
            }.getOrElse { failure ->
                AddLiveResult(false, "the check could not run: ${SafeFailureText.render(failure)}")
            }
        }
        val glyph = if (result.ok) "$GREEN✓$RESET" else "$RED✗$RESET"
        output.line("  $glyph ${"live turn".padEnd(ADD_PAD)} ${result.detail}")
        if (!result.ok) {
            output.line("  '${c.key}' is saved; ${CYAN}splice doctor$RESET says what it needs.")
        }
    }

    private fun confirm(question: String, default: Boolean): Boolean {
        val answer = ports.prompt("$question ${if (default) "[Y/n]" else "[y/N]"}", if (default) "y" else "n")
        return answer.lowercase().startsWith("y")
    }
}

/** The `add` word that installs a published provider definition rather than a profile. */
private const val PROVIDER_WORD = "provider"

/** The command that starts Claude Code on the Splice gateway, beside the person's own `claude`: what `splice add` and
 *  `splice setup` tell a person to run. */
public const val LAUNCH_CLAUDE: String = "splice launch claude"

/** What the add says of a provider whose models run on Claude logins: the gateway reads Claude Code's own sign-in
 *  from ~/.claude without copying or renewing it, and also serves the accounts added to splice. */
private const val CLAUDE_ACCOUNTS =
    "uses your Claude Code sign-in in ~/.claude read-only, or accounts added on splice's accounts page (splice console)"

/** Plants and rolls back the non-secret placeholder key in keys.toml for a local runtime that takes no operator key. */
private class LocalKeyPlaceholder(
    private val output: TerminalOutput,
    env: EnvReader,
    candidate: AddCandidate,
) {
    private val needed = candidate.provider.auth.kind == API_KEY && !candidate.resolved.provider.requiresKey
    private val envVar = candidate.provider.auth.effectiveApiKeyEnv(candidate.key)
    private val store = if (needed) KeyStore(KeyStorePath.defaultPath(env)) else null

    fun plant(label: String): Boolean? {
        val target = store ?: return false
        return Cancellables.runCatchingCancellable {
            target.placeholders.writeIfAbsent(envVar, RUNTIME_KEY_PLACEHOLDER)
        }.fold(
            onSuccess = { it },
            onFailure = { failure ->
                output.line(
                    "  $RED✗$RESET $label could not store $envVar placeholder in ${target.path}: " +
                        SafeFailureText.render(failure),
                )
                null
            },
        )
    }

    fun unplant() {
        val target = store ?: return
        Cancellables.runCatchingCancellable { target.placeholders.unsetIfValue(envVar, RUNTIME_KEY_PLACEHOLDER) }
            .onFailure { failure ->
                output.line("  $envVar placeholder left in ${target.path}: ${SafeFailureText.render(failure)}")
            }
    }
}
