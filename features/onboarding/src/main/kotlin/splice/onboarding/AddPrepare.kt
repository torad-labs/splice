// NEW: v0.4.0 FEATURES.md §1 — everything `splice add` decides BEFORE its first side effect — the
// profile, the key, the models, the refusals (taken key, missing base URL, quotes), and the candidate
// topology parsed from the operator's file plus the appended provider table. Split from AddCommand.kt
// (concentration, 2026-09-13); the model rows live in AddModelRows (concentration, 2026-09-14). Nov 30, 2026
// (0.7.0): heads are not supported, so the add writes a provider alone: no port, no launcher command, and a second
// add under another name is a second provider in its family, never a second command on the first. Dec 25, 2026: an add
// that names a provider the file holds puts its `--model` rows on that provider, which replaced `splice add-model`.
package splice.onboarding

import splice.core.model.ModelEntry
import splice.core.terminal.TerminalOutput
import splice.core.topology.AuthKindRegistry
import splice.core.topology.DialectWires
import splice.core.topology.ProviderConfig
import splice.core.topology.ProviderFamilyRule
import splice.core.topology.Topology
import splice.core.util.EnvReader
import splice.core.util.SafeFailureText
import splice.topology.ConfigParts
import splice.topology.TopologyLoader
import splice.topology.TopologyStatePaths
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
    /** Family tag used when rendering a sibling provider table, or null when extending or standalone. */
    val family: String? = null,
    /** True when [file] appends model rows onto an existing provider table rather than writing a new provider. */
    val extending: Boolean = false,
) {
    /** The provider's rows this add writes, as the file will hold them: what the checks read, so a row the provider
     *  held before never refuses the add. */
    val rows: List<ModelEntry> get() = provider.models.filter { it.id in models }

    val undeclaredWindowIds: Set<String>
        get() = resolved.models.filterNot(AddModel::windowDeclared).mapTo(HashSet(), AddModel::id)
}

/** The config file an add edits: its [path], the text it held when the add was prepared ([existing]), the tables the
 *  add appends to it ([appended]) and what those are, in the save's own line ([adds]). [replaces] is the broken table
 *  of the same name they take the place of. */
internal data class AddFileEdit(
    val path: Path,
    val existing: String,
    val appended: String,
    val adds: String,
    val replaces: AddReplaced? = null,
) {
    /** The file with the add in it. */
    val text: String get() = ConfigParts(existing).removed(listOfNotNull(replaces?.part)) + appended
}

/** A part of the file that is off, and the folder a copy of the file goes to before it is taken out. */
internal data class AddReplaced(val part: String, val backups: Path)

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
        val file = current(TopologyLoader.configPath(env))
        // A key an older file's head still holds is taken too: the gateway keeps a provider's books under its key, and
        // that head's books are kept under the same name.
        val headed = key in file.topology.heads || file.topology.switchedOff("heads.$key") != null
        return if (headed || key in file.topology.providers) {
            extended(asked, profile, key, file, env)
        } else {
            added(asked, profile, key, file, env)
        }
    }

    /** The operator's file as it stands, before the add. */
    private data class CurrentFile(val path: Path, val topology: Topology, val existing: String)

    private fun current(path: Path): CurrentFile {
        val topology = TopologyLoader.loadOrMaterialize(path)
        return CurrentFile(path, topology, Files.readString(path).trimEnd('\n') + "\n")
    }

    /** A provider the file does not hold: its own table, with its model rows. One the file holds in a table that cannot
     *  be read is off, and the new table takes that one's place. */
    private fun added(
        asked: AddArgs,
        profile: AddProfile,
        key: String,
        file: CurrentFile,
        env: EnvReader,
    ): AddPrepared {
        val args = discovered(asked, profile)
        val models = when (val rows = modelRows.resolve(args, profile)) {
            is AddRows.Resolved -> rows.models
            is AddRows.Refused -> return AddPrepared.Refused(AddRefusal.Models(rows.problem), conflict = false)
        }
        val resolved = profile.copy(baseUrl = args.baseUrl ?: profile.baseUrl.orEmpty(), models = models)
        val sibling = sibling(args, resolved, file.topology, key)
        refused(resolved, key, sibling)?.let { return it }
        val family = sibling?.let { ProviderFamilyRule().of(it.key, it.config) }
        val rendered = sibling?.let { onSibling(resolved, it.config) } ?: resolved
        val broken = broken(key, file.topology, env)
        val adds = "[providers.$key]" +
            broken?.let { " in place of the one that was off; the file as it was is in ${it.backups}" }.orEmpty()
        val edit = AddFileEdit(file.path, file.existing, profiles.toml(rendered, key, family), adds, broken)
        return candidate(edit, key, args, rendered, env, family = family)
    }

    /** The table that is off under [key], which this add replaces. */
    private fun broken(key: String, topology: Topology, env: EnvReader): AddReplaced? =
        topology.switchedOff("providers.$key")
            ?.let { AddReplaced(it.part, TopologyStatePaths(env).of(topology).configBackupsDir) }

    /** Why a new provider cannot be written; null when nothing stands in its way. */
    private fun refused(resolved: AddProfile, key: String, sibling: Sibling?): AddPrepared.Refused? {
        valueProblem(resolved)?.let { return AddPrepared.Refused(it, conflict = false) }
        return sibling?.let { secondLogin(key, it) }?.let { AddPrepared.Refused(it, conflict = true) }
    }

    /** The provider the file holds under [key], when this add describes that same provider: the `--model` rows join it,
     *  and nothing else about it changes. */
    private fun extended(
        args: AddArgs,
        profile: AddProfile,
        key: String,
        file: CurrentFile,
        env: EnvReader,
    ): AddPrepared {
        val held = file.topology.providers[key]?.takeIf { describes(args, profile, it) }
            ?: return AddPrepared.Refused(AddRefusal.Held(key, AddHeldProblem.Taken), conflict = true)
        val models = modelRows.given(args, profile)
        // The provider keeps the key it has, even one the `local` profile would not ask for: the checks use it, and
        // nothing is written to keys.toml.
        val own = profile.provider.copy(requiresKey = held.auth.kind == API_KEY)
        val resolved = profile.copy(baseUrl = held.baseUrl, provider = own, models = models)
        heldProblem(key, held, file.topology, models)
            ?.let { return AddPrepared.Refused(AddRefusal.Held(key, it), conflict = true) }
        valueProblem(resolved)?.let { return AddPrepared.Refused(it, conflict = false) }
        val adds = resolved.models.joinToString { it.id } + " in [providers.$key]"
        val edit = AddFileEdit(file.path, file.existing, profiles.modelsToml(resolved, key), adds)
        return candidate(edit, key, args, resolved, env, extending = true)
    }

    /** Why [models] cannot join [held]: none is named, one is there already, or its models are not its rows. */
    private fun heldProblem(
        key: String,
        held: ProviderConfig,
        topology: Topology,
        models: List<AddModel>,
    ): AddHeldProblem? {
        val declared = held.models.map { it.id }.toSet()
        return when {
            !servesItsRows(key, held, topology) ->
                if (models.isEmpty()) AddHeldProblem.Taken else AddHeldProblem.ModelsNotRows
            models.isEmpty() -> AddHeldProblem.NoNewModel
            else -> models.firstOrNull { it.id in declared }?.let { AddHeldProblem.ModelTaken(it.id) }
        }
    }

    /** Whether [held] serves the rows it declares, so one more is one more model. A `[server.upstreams]` pool serves
     *  what its servers list whatever its rows say, and a provider with no rows serves its published models, or the one
     *  it or a head pins: a first row would become its default model, or replace the pinned one. */
    private fun servesItsRows(key: String, held: ProviderConfig, topology: Topology): Boolean {
        val pinned = held.pinnedModel != null || topology.heads.values.any { it.provider == key }
        val servesOthers = pinned || held.discovery.enabled(held)
        return key !in topology.server.upstreams && (held.models.isNotEmpty() || !servesOthers)
    }

    /** Whether an add of [profile] with [args] means the provider [held]: the same wire, the same kind of sign-in and
     *  the address the add would send to, which is [held]'s own when neither the person nor the profile names one. A
     *  profile whose client picks its own models has none to add. */
    private fun describes(args: AddArgs, profile: AddProfile, held: ProviderConfig): Boolean =
        !profile.ownModels && DialectWires.name(held.dialect) == profile.provider.dialect &&
            held.auth.kind == profile.provider.authKind && sameAddress(args.baseUrl ?: profile.baseUrl, held)

    /** No [address] means the provider's own. */
    private fun sameAddress(address: String?, provider: ProviderConfig): Boolean =
        address == null || address.trimEnd('/') == provider.baseUrl.trimEnd('/')

    private fun candidate(
        edit: AddFileEdit,
        key: String,
        args: AddArgs,
        resolved: AddProfile,
        env: EnvReader,
        family: String? = null,
        extending: Boolean = false,
    ): AddPrepared =
        checks.parses(edit.text).fold(
            onSuccess = { topology ->
                val initial = AddCandidate(
                    file = edit,
                    topology = topology,
                    key = key,
                    provider = topology.providers.getValue(key),
                    models = resolved.models.map { it.id },
                    args = args,
                    resolved = resolved,
                    family = family,
                    extending = extending,
                )
                AddPrepared.Ready(checks.adoptUndeclaredWindows(initial, profiles, env))
            },
            onFailure = { e ->
                AddPrepared.Refused(AddRefusal.Unparseable(SafeFailureText.render(e)), conflict = true)
            },
        )

    /** A provider splice.toml already holds under the profile's own key, at the address this add sends to ([key] being
     *  another name for it): a second provider beside it. An address the operator gave that is not the provider's is
     *  another endpoint, and stands alone. */
    private fun sibling(args: AddArgs, profile: AddProfile, current: Topology, key: String): Sibling? {
        val own = profile.head.key.takeIf { it.isNotEmpty() && it != key } ?: return null
        val config = current.providers[own] ?: return null
        return Sibling(own, config).takeIf { sameAddress(args.baseUrl, config) }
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
