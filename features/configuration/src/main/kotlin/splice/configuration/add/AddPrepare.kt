// NEW: v0.4.0 FEATURES.md §1 — everything `splice add` decides BEFORE its first side effect — the
// profile, the key, the models, the refusals (taken key, missing base URL, quotes), and the candidate
// topology parsed from the operator's file plus the appended provider table. Split from AddCommand.kt
// (concentration, 2026-09-13); the model rows live in AddModelRows (concentration, 2026-09-14). Nov 30, 2026
// (0.7.0): heads are not supported, so the add writes a provider alone: no port, no launcher command, and a second
// add on a provider the file holds is a second provider in its family, never a second command on the first.
package splice.configuration.add

import splice.core.terminal.TerminalOutput
import splice.core.topology.AuthKindRegistry
import splice.core.topology.ProviderConfig
import splice.core.topology.ProviderFamilyRule
import splice.core.topology.Topology
import splice.core.util.EnvReader
import splice.core.util.SafeFailureText
import splice.topology.TopologyLoader
import java.nio.file.Files
import java.nio.file.Path

private val KEY_RE = Regex("[a-z0-9][a-z0-9-]*")

/** Everything decided before the first side effect. */
internal data class AddCandidate(
    val file: AddFileEdit,
    val topology: Topology,
    /** The provider's key in splice.toml. */
    val key: String,
    val provider: ProviderConfig,
    val models: List<String>,
    val args: AddArgs,
    /** The resolved profile the table was rendered from: its origin titles the run and its
     *  listAuthoritative decides the models check. */
    val resolved: AddProfile,
)

/** The config file an add edits: its [path], the text it held when the add was prepared ([existing]) and the
 *  table the add appends to it ([appended]). */
internal data class AddFileEdit(
    val path: Path,
    val existing: String,
    val appended: String,
)

/** What preparing an add decided, before any side effect: a candidate, or why there is none. */
internal sealed class AddPrepared {
    data class Ready(val candidate: AddCandidate) : AddPrepared()

    /** [conflict] is a refusal the operator's CURRENT file causes (a taken key, a provider already signed in, a file
     *  that will not parse with the new table), as against one the request itself carries. */
    data class Refused(val refusal: AddRefusal, val conflict: Boolean) : AddPrepared()

    data object UnknownProfile : AddPrepared()
}

internal class AddPrepare(
    private val output: TerminalOutput,
    private val checks: AddChecks,
    prompt: AddPrompter,
) {
    private val profiles = AddProfiles()
    private val modelRows = AddModelRows(output, prompt)
    private val texts = AddRefusalText()

    /** The CLI's reading: the refusal or the usage printed, and null. */
    fun candidate(args: AddArgs, env: EnvReader): AddCandidate? = when (val prepared = prepare(args, env)) {
        is AddPrepared.Ready -> prepared.candidate
        is AddPrepared.Refused -> null.also { output.line("splice add: ${texts.cli(prepared.refusal)}") }
        AddPrepared.UnknownProfile -> usage()
    }

    /** V4-220: the same decisions as a value, for a caller that answers them rather than prints them. */
    fun prepare(asked: AddArgs, env: EnvReader): AddPrepared {
        val profile = asked.profile?.let(profiles::find) ?: return AddPrepared.UnknownProfile
        val key = asked.name ?: profile.head.key
        keyProblem(profile, key)?.let { return AddPrepared.Refused(it, conflict = false) }
        val args = discovered(asked, profile)
        return when (val rows = modelRows.resolve(args, profile)) {
            is AddRows.Resolved -> assembled(args, applied(args, profile, rows.models), key, env)
            is AddRows.Refused -> AddPrepared.Refused(AddRefusal.Models(rows.problem), conflict = false)
        }
    }

    /** A profile a local runtime DESCRIBED (RuntimeHeadAdd), already resolved: no flags to apply and
     *  nothing to prompt for, then the same refusals, render and parse as a catalogue profile. */
    fun described(profile: AddProfile, env: EnvReader): AddCandidate? {
        val asked = AddArgs(profile = profile.name, options = AddOptions(yes = true))
        val prepared = assembled(asked, profile, profile.head.key, env)
        if (prepared is AddPrepared.Refused) output.line("splice add: ${texts.cli(prepared.refusal)}")
        return (prepared as? AddPrepared.Ready)?.candidate
    }

    private fun assembled(
        args: AddArgs,
        resolved: AddProfile,
        key: String,
        env: EnvReader,
    ): AddPrepared {
        val path = TopologyLoader.configPath(env)
        val current = TopologyLoader.loadOrMaterialize(path)
        val existing = Files.readString(path).trimEnd('\n') + "\n"
        val sibling = sibling(args, resolved, current, key)
        refused(current, resolved, key, sibling)?.let { return it }
        val family = sibling?.let { ProviderFamilyRule().of(it.key, it.config) }
        val rendered = sibling?.let { onSibling(resolved, it.config) } ?: resolved
        val appended = profiles.toml(rendered, key, family)
        return checks.parses(existing + appended).fold(
            onSuccess = { topology ->
                AddPrepared.Ready(
                    AddCandidate(
                        file = AddFileEdit(path, existing, appended),
                        topology = topology,
                        key = key,
                        provider = topology.providers.getValue(key),
                        models = rendered.models.map { it.id },
                        args = args,
                        resolved = rendered,
                    ),
                )
            },
            onFailure = { e ->
                AddPrepared.Refused(AddRefusal.Unparseable(SafeFailureText.render(e)), conflict = true)
            },
        )
    }

    /** Why the add cannot go on, the file's own reasons first; null when nothing stands in its way. */
    private fun refused(current: Topology, resolved: AddProfile, key: String, sibling: Sibling?): AddPrepared.Refused? {
        val conflict = keyConflict(current, key)
        val found = conflict ?: keyProblem(resolved, key) ?: valueProblem(resolved)
            ?: sibling?.let { secondLogin(key, it) } ?: return null
        return AddPrepared.Refused(found, conflict = conflict != null || found is AddRefusal.SecondLogin)
    }

    /** A provider splice.toml already holds under the profile's own key, at the address this add sends to ([key] being
     *  another name for it): a second provider beside it. An address the operator gave that is not the provider's is
     *  another endpoint, and stands alone. */
    private fun sibling(args: AddArgs, profile: AddProfile, current: Topology, key: String): Sibling? {
        val own = profile.head.key.takeIf { it.isNotEmpty() && it != key } ?: return null
        val config = current.providers[own] ?: return null
        val address = config.baseUrl.trimEnd('/')
        val same = args.baseUrl == null || args.baseUrl.trimEnd('/') == address
        return Sibling(own, config).takeIf { same }
    }

    /** A provider the file holds, which a second add from the same profile stands beside. */
    private data class Sibling(val key: String, val config: ProviderConfig)

    /** A second provider at a provider's address that signs in with a login would read the same login (its kind's one
     *  credential file), so it adds nothing: a second account on that provider is added on Accounts. A second API key
     *  is a provider of its own, with its own key variable. */
    private fun secondLogin(key: String, sibling: Sibling): AddRefusal? {
        val kind = sibling.config.auth.kind
        val login = AuthKindRegistry.from(kind) != null || AuthKindRegistry.isOAuth(kind)
        return AddRefusal.SecondLogin(key, sibling.key).takeIf { login }
    }

    /** Beside a provider the file holds: its address, and the profile's rows that provider declares (all of its own
     *  rows when it declares none of them), so the second provider names only models the endpoint serves. */
    private fun onSibling(profile: AddProfile, provider: ProviderConfig): AddProfile {
        val ids = provider.models.map { it.id }.toSet()
        val rows = profile.models.filter { it.id in ids }
        return profile.copy(baseUrl = provider.baseUrl, models = rows.ifEmpty { profile.models })
    }

    /** The profile with the operator's flags and model rows applied. */
    private fun applied(args: AddArgs, profile: AddProfile, models: List<AddModel>): AddProfile =
        profile.copy(baseUrl = args.baseUrl ?: profile.baseUrl.orEmpty(), models = models)

    /** A local profile with no --base-url looks for the runtime instead of asking for its address: the one that
     *  answers is used, and with none or several the add still asks for --base-url, naming what it found. */
    private fun discovered(args: AddArgs, profile: AddProfile): AddArgs {
        if (profile.name != "local" || args.baseUrl != null) return args
        val found = checks.localEndpoints()
        if (found.size > 1) {
            output.line("splice add: several runtimes answer (${found.joinToString()}); pass --base-url")
        }
        val only = found.singleOrNull() ?: return args
        output.line("splice add: found a local runtime at $only")
        return args.copy(baseUrl = only)
    }

    private fun usage(): AddCandidate? {
        output.line("splice add: which profile? one of:")
        profiles.describe().forEach { output.line("  $it") }
        output.line("  usage: splice add <profile> [--name NAME] [--base-url URL] [--model ID[:WINDOW]]...")
        output.line("         [--live] [--yes]")
        return null
    }

    private fun keyProblem(profile: AddProfile, key: String): AddRefusal? = when {
        KEY_RE.matches(key) -> null
        else -> AddRefusal.NameRequired(profile.name)
    }

    /** What the operator's current file already holds; checked first. A key an older file's head still holds is taken
     *  too: the gateway keeps a provider's books under its key, and that head's books are kept under the same name. */
    private fun keyConflict(current: Topology, key: String): AddRefusal? = when {
        !KEY_RE.matches(key) -> null
        key in current.providers || key in current.heads -> AddRefusal.KeyTaken(key)
        else -> null
    }

    /** [profile] here is the resolved one: base URL and models already filled in. */
    private fun valueProblem(profile: AddProfile): AddRefusal? {
        val rows = modelRows.problem(profile.models, allowEmpty = profile.policy.discoverModels)
        return when {
            profile.baseUrl.isNullOrEmpty() -> AddRefusal.BaseUrlRequired(profile.name)
            rows != null -> AddRefusal.Models(rows)
            !addValuePattern.matches(profile.baseUrl) -> AddRefusal.QuotedValue
            else -> null
        }
    }
}

/** What `splice add-model` ended in. A refusal is an answer, not a failure: its sentence is the whole explanation, composed
 *  by splice, and the CLI prints it verbatim. `splice add` decides AddRefusal values instead (V4-220). */
public sealed class AddModelsResult {
    /** The picked rows were written to splice.toml. */
    public data object Written : AddModelsResult()

    /** The operator picked nothing, or left the prompts: the file is untouched. */
    public data object NothingWritten : AddModelsResult()

    public class Refused(public val sentence: String) : AddModelsResult()
}
