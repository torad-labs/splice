// NEW: (split from DoctorCommand.kt, which sits at detekt's 14-function file budget) the doctor
// CONFIGURATION section — does splice.toml exist, does it parse, and is what it says internally
// consistent (provider references resolve, JW-13 port collisions named before a bind error).
package splice.diagnostics.doctor

import splice.core.head.TraceSetting
import splice.core.prompt.SystemPromptMode
import splice.core.topology.HeadConfig
import splice.core.topology.Topology
import splice.core.topology.TopologyMessages
import splice.core.util.EnvReader
import splice.core.util.HandledFailures
import splice.storage.config.StatePaths
import splice.topology.TopologyFindings
import splice.topology.TopologyStatePaths
import java.nio.file.InvalidPathException
import java.nio.file.Path
import java.nio.file.Paths

private const val CHECK_TOPOLOGY = "topology"

/** V4-424: a syntax error carries no key or line to fix (its parser text is withheld, DR-92), so this points
 *  at the sample a release user can reach, and never at a source-tree path or deleting their config. */
private const val SYNTAX_FIX =
    "fix the TOML syntax; the sample topology, splice.example.toml, is linked from splice's README"

/** The verb that offers the fix of each finding in the file, one answer at a time, after a backup. */
private const val FIX_VERB = "splice check-config --fix"

private const val REPLACE_FIX =
    "set system_prompt_mode = \"append\" to add your text beside the client's own instructions instead"

/** V4-172: a strip layer's value is a REGEX LIST, so REPLACE_FIX's advice would ship the patterns
 *  upstream as prompt text. The remedy for a strip layer is to stop stripping or to narrow it. */
internal const val STRIP_FIX =
    "remove the layer to leave the client's field untouched, or narrow the pattern list; a strip " +
        "layer's value is regexes, never prompt text, so it cannot be reused under append"

internal enum class CheckStatus { OK, INFO, WARN, FAIL }

/** The doctor configuration section as a constructed collaborator (Kotlin style law, 2026-08-15:
 *  main sources carry no top-level functions). Stateless — DoctorCommand builds one and asks it,
 *  inside the same `guarded { }` lambda the section always ran in; the member keeps the old
 *  function's name so the diff at the call site is a receiver insertion. */
internal class DoctorConfigChecks(
    private val localRuntime: DoctorLocalRuntime,
    /** The same environment the daemon reads, so the ConfigService built below reports the same
     *  rejects the daemon would (V4-109). */
    private val env: EnvReader = EnvReader(System::getenv),
) {
    /** V4-124's project prompt layer rows, in their own file (splice.app.cli.doctor) since V4-156. */
    private val projectPrompts = DoctorProjectPromptChecks(REPLACE_FIX, STRIP_FIX)

    /** V4-173: the row that keeps an opted-in wire tap visible on every run. */
    private val wireTaps = DoctorWireTapChecks()
    private val traces = DoctorTraceChecks(TopologyStatePaths(env).current(), env)
    private val museCompatibility = DoctorMuseCompatibilityChecks()
    private val authPairings = DoctorAuthPairingChecks()
    private val budgets = DoctorBudgetChecks(env)

    /** A topology that is not there yet or holds no head: INFO, with the one splice verb that fills it. */
    private fun unfinishedSetup(detail: String, command: String): DoctorCheck =
        DoctorCheck(CHECK_TOPOLOGY, CheckStatus.INFO, detail, command, fixKind = FixKind.COMMAND)

    internal fun configurationChecks(
        topo: DoctorTopology,
        configPath: Path,
        live: Boolean = false,
        runningTrace: Map<String, TraceSetting>? = null,
        unmappedTiers: Map<String, Map<String, String>>? = null,
    ): List<DoctorCheck> = when (topo) {
        is DoctorTopology.Absent -> listOf(
            unfinishedSetup("no topology yet at $configPath", "splice init"),
        )
        is DoctorTopology.Broken -> listOf(
            DoctorCheck(
                CHECK_TOPOLOGY,
                CheckStatus.FAIL,
                "$configPath does not parse: ${topo.problem}",
                SYNTAX_FIX,
            ),
        )
        is DoctorTopology.Parsed -> {
            val topology = topo.topology
            val summary = declared(topology, configPath)
            val undeclared = topology.heads.filterValues { !topology.declaresProvider(it.provider) }
            val brokenRefs = undeclared.map { (key, head) ->
                DoctorCheck(
                    CHECK_TOPOLOGY,
                    CheckStatus.FAIL,
                    "head '$key' references missing provider '${head.provider}'",
                    "add [providers.${head.provider}] to $configPath or fix the head's provider",
                )
            }
            // JW-13: a duplicate port is a pre-flight FAIL naming both heads (mirrors the
            // wrapper-command collision install validates), not an opaque per-head bind error.
            val portDupes = topology.portCollisions().map { (port, keys) ->
                DoctorCheck(
                    CHECK_TOPOLOGY,
                    CheckStatus.FAIL,
                    TopologyMessages.portCollisionMessage(port, keys),
                    "change one head's port in $configPath",
                )
            }
            // v0.4.0 (FEATURES.md §10): local runtimes answer for themselves, in their own words.
            listOf(summary) + offChecks(topology) + brokenRefs + authPairings.checks(topology, configPath) + portDupes +
                museCompatibility.checks(topology, configPath) +
                DoctorTierChecks.checks(unmappedTiers, configPath) + ignoredSettingChecks(topology, configPath) +
                stateDirChecks(topology, configPath) + headMoveChecks(topology) + systemPromptChecks(topology) +
                projectPrompts.projectPromptChecks(topology) + wireTaps.wireTapChecks(topology) +
                traces.traceChecks(topology, runningTrace) + localRuntime.localChecks(topology, live) +
                localRuntime.servedWindowChecks(topology) + budgets.budgetChecks(topology)
        }
    }

    /** 0.8.0: each part of the file that cannot be read, in a row named after it: red for a whole part, a warning for
     *  one line. */
    private fun offChecks(topology: Topology): List<DoctorCheck> = topology.off.map {
        val status = if (it.setting) CheckStatus.WARN else CheckStatus.FAIL
        DoctorCheck(it.part, status, it.text(), FIX_VERB, fixKind = FixKind.COMMAND)
    }

    /** What the file declares (Nov 30, 2026): its providers, which the gateway serves. Whether it serves any of them is
     *  the daemon section's to say (DoctorHeadChecks.gatewayChecks); a file with no provider has nothing to serve and
     *  is not set up. */
    private fun declared(topology: Topology, configPath: Path): DoctorCheck {
        if (topology.providers.isEmpty() && topology.remote.isNotEmpty()) {
            return unfinishedSetup("$configPath, remote commands only", "splice remote")
        }
        if (topology.providers.isEmpty() && topology.offProviders.isEmpty()) {
            return unfinishedSetup("$configPath, not set up yet: no provider connected", "splice setup")
        }
        val providers = topology.providers.keys.joinToString(", ").ifEmpty { "none" }
        val count = topology.providers.size
        return DoctorCheck(CHECK_TOPOLOGY, CheckStatus.OK, "$configPath, $count provider(s): $providers")
    }

    /** upgrade-compat (Nov 23, 2026): each value a head holds that its provider should hold for the gateway, which boot
     *  serves past (TopologyFindings.warnings): WARN, with the verb that moves it. The key path goes last, since a
     *  path ending `_prefix` and then a colon would read as a fix inside the detail. */
    private fun headMoveChecks(topology: Topology): List<DoctorCheck> = TopologyFindings.warnings(topology).map {
        DoctorCheck(CHECK_TOPOLOGY, CheckStatus.WARN, "${it.message} (${it.path})", FIX_VERB, fixKind = FixKind.COMMAND)
    }

    /** V4-110: a `[daemon].state_dir` the operator wrote but that cannot be resolved to a path. The
     *  daemon's boot (TopologyStatePaths.of) falls back to the default state dir for such a value —
     *  BY DESIGN, not as a swallowed failure, but that fallback is silent at boot. This row makes it
     *  visible: it names the unusable value AND the default that was used instead, and gives the
     *  operator the next action. WARN, not FAIL: the configuration is legal and the daemon runs; the
     *  override is merely inert. */
    private fun stateDirChecks(topology: Topology, configPath: Path): List<DoctorCheck> {
        val declared = topology.daemon.stateDir?.takeIf { it.isNotBlank() } ?: return emptyList()
        val resolvable = try {
            Paths.get(declared)
            true
        } catch (failure: InvalidPathException) {
            HandledFailures.record("doctor_config_checks.state_dir_path", failure)
            false
        }
        if (resolvable) return emptyList()
        val fallback = StatePaths(envReader = env).stateDir
        return listOf(
            DoctorCheck(
                CHECK_TOPOLOGY,
                CheckStatus.WARN,
                "setting 'state_dir' = '$declared' is not a usable path, so the daemon uses the " +
                    "default state dir '$fallback' instead",
                "fix state_dir in $configPath (a usable absolute or relative path) or remove it to " +
                    "keep the default",
            ),
        )
    }

    /** V4-109: A KEY THE OPERATOR WROTE AND DID NOT GET. The merge used to drop an unknown key or an
     *  uncoercible value in silence — the knob kept its default and nothing said the operator's line
     *  had never been read, so a typo looked exactly like compliance. This is the SAME ConfigService
     *  the daemon builds (`Daemon.kt:59`, the `DoctorLocalRuntime` idiom), so these rows name what
     *  boot would actually ignore rather than what a second, differently-configured reader thinks.
     *  WARN, not FAIL: the configuration is legal and the daemon runs; the setting is merely inert. */
    private fun ignoredSettingChecks(topology: Topology, configPath: Path): List<DoctorCheck> =
        TopologyStatePaths(env).settings(topology).coerceRejects().map { (where, why) ->
            DoctorCheck(
                CHECK_TOPOLOGY,
                CheckStatus.WARN,
                "setting '$where' is ignored ($why); the knob keeps its default",
                "fix or remove '$where' in $configPath",
            )
        }

    /** V4-36 (2026-09-15): `system_prompt_mode = "replace"` SUBSTITUTES the
     *  client's whole system field, and Claude Code ships its entire operating instruction set in
     *  that field — so the head then runs as a bare model with tools attached. That is the
     *  operator's choice to make, but it must never be a thing they DISCOVER; doctor says it
     *  plainly. INFO, not WARN or FAIL: the configuration is legal and deliberate, so the row
     *  discloses it and asks for no act (V4-444: a warn read as Needs you). V4-171: `strip` gets the
     *  same row for the same reason — the client's instructions are being edited, and the repo
     *  ships no pattern list, so the stance lives here rather than in a shipped default.
     *
     *  Fires only on a head that actually carries a prompt: `replace` with no `system_prompt` or
     *  `system_prompt_file` resolves to null and never reaches the wire, so warning about it would
     *  be noise. The declarations are read straight off the schema rather than resolved, because
     *  resolving would read the prompt FILE and doctor must not throw on an unreadable one. */
    private fun systemPromptChecks(topology: Topology): List<DoctorCheck> = topology.heads
        .filterValues { editsClientField(it.systemPromptMode) && carriesPrompt(it) }
        .map { (key, head) ->
            DoctorCheck(
                "system-prompt:$key",
                CheckStatus.INFO,
                if (head.systemPromptMode == SystemPromptMode.REPLACE) {
                    "head '$key' sets system_prompt_mode = \"replace\": the client's own system field is " +
                        "substituted, and Claude Code ships its entire operating instruction set in that " +
                        "field, so this head runs as a bare model with tools attached"
                } else {
                    "head '$key' sets system_prompt_mode = \"strip\": the client's own system field is " +
                        "edited on every turn; each paragraph a pattern matches is removed, and what is " +
                        "removed is yours to own (V4-171)"
                },
                if (head.systemPromptMode == SystemPromptMode.REPLACE) REPLACE_FIX else STRIP_FIX,
            )
        } + strippingNothingChecks(topology) + stripKeyChecks(topology)

    /** The strip key (`system_prompt_strip` / `system_prompt_strip_file`) edits the client's field the way
     *  `system_prompt_mode = "strip"` does, on a provider (the gateway and every head on it that sets none) or on a
     *  head, so it gets the same disclosure row (V4-171) wherever it is written. */
    private fun stripKeyChecks(topology: Topology): List<DoctorCheck> {
        val daemon = listOfNotNull(
            ("the daemon" to "daemon").takeIf {
                topology.daemon.systemPromptStrip != null || topology.daemon.systemPromptStripFile != null
            },
        )
        val providers = topology.providers
            .filterValues { it.systemPromptStrip != null || it.systemPromptStripFile != null }
            .keys.map { "provider '$it'" to "providers.$it" }
        val heads = topology.heads
            .filterValues { it.systemPromptStrip != null || it.systemPromptStripFile != null }
            .keys.map { "head '$it'" to "heads.$it" }
        return (daemon + providers + heads).map { (table, id) ->
            DoctorCheck(
                "system-prompt-strip:$id",
                CheckStatus.INFO,
                "$table sets system_prompt_strip: the client's own system field is edited on every turn " +
                    "before its standing prompt lands; each paragraph a pattern matches is removed, and what is " +
                    "removed is yours to own (V4-171)",
                STRIP_FIX,
            )
        }
    }

    /** V4-172: `strip` with no text at all. The layer resolves to null and never reaches a seam, so
     *  the head runs exactly as if the key were absent — and the row above, which fires only on a
     *  head that CARRIES a prompt, would say nothing at all.
     *
     *  STRIP ONLY, deliberately. `replace` with no text is a landed decision to stay silent (the
     *  cell above this one in DoctorSystemPromptCheckTest pins it, V4-36): replacing the field with
     *  nothing is at least a coherent thing to have meant. A strip layer with no pattern list is
     *  not — the mode has no meaning without patterns, which is why an EMPTY one is now a load
     *  error (HeadSystemPrompt) and an ABSENT one is this row. An empty `system_prompt = ""` refuses boot (v0.4.0
     *  section 13), so doctor fails it the way boot does instead of warning. */
    private fun strippingNothingChecks(topology: Topology): List<DoctorCheck> = topology.heads
        .filterValues { it.systemPromptMode == SystemPromptMode.STRIP && !carriesPrompt(it) }
        .map { (key, head) ->
            if (head.systemPrompt != null) {
                DoctorCheck(
                    "system-prompt:$key",
                    CheckStatus.FAIL,
                    "head '$key' sets system_prompt_mode = \"strip\" with an empty system_prompt, and splice " +
                        "refuses to start on it: a strip layer with no patterns would edit nothing",
                    "add the layer's pattern list, or remove system_prompt and system_prompt_mode",
                )
            } else {
                DoctorCheck(
                    "system-prompt:$key",
                    CheckStatus.WARN,
                    "head '$key' sets system_prompt_mode = \"strip\" with no system_prompt or " +
                        "system_prompt_file, so the client's field is not edited at all",
                    "add the layer's pattern list, or remove system_prompt_mode",
                )
            }
        }

    private fun carriesPrompt(head: HeadConfig): Boolean =
        !head.systemPrompt.isNullOrEmpty() || head.systemPromptFile != null

    /** Replace and strip both change the client's own system field; append leaves it byte-identical. */
    private fun editsClientField(mode: SystemPromptMode?): Boolean =
        mode == SystemPromptMode.REPLACE || mode == SystemPromptMode.STRIP
}
