// NEW: desktop-full (docs/specs/desktop-full.md, df-app-on). splice's configuration in Claude Desktop's 3P library
// (DesktopAppConfig), put in by `splice desktop on` and taken out by `off` and `splice uninstall`.
// Putting it in writes splice's own `<id>.json` and its `_meta.json` entry, applied, and leaves every other file and
// entry as it was; what `_meta.json` held before is kept in splice's desktop record (DesktopAppRecord). Taking it out
// removes both and applies again what splice replaced, unless the person applied another configuration meanwhile, in
// which case their choice stays; a `_meta.json` that splice found is written back byte for byte where nothing else in
// it changed, and one splice made is removed, with the folder when splice made it and it is empty. splice never writes
// the managed file, and never opens the keyring or any of Desktop's encrypted stores.
//
// desktop-policy (outcome 9): the configuration splice writes carries its policy for Desktop, the default the build
// ships with what the person set up in Claude Code laid over it, and a daemon start gives the same to any applied
// configuration that points Desktop at the door, filling what it leaves unset and changing nothing it sets but
// the values the person set in the console (DesktopPolicyLayers).
package splice.desktop.setup

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import splice.client.ManagedSettings
import splice.client.desktop.DesktopAppConfig
import splice.client.desktop.DesktopConfigId
import splice.client.desktop.DesktopManagedFile
import splice.core.util.Cancellables
import splice.core.util.LogSink
import splice.core.util.SafeFailureText
import splice.desktop.record.CONFIG_REVISION_HEADER
import splice.desktop.record.DesktopAppRecord
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path

public class DesktopAppLibrary(
    public val config: DesktopAppConfig = DesktopAppConfig(),
    /** The policy the build ships, which what the person set up in Claude Code is laid over. */
    private val defaults: DesktopPolicyDefaults = DesktopPolicyDefaults(),
    private val profileSync: DesktopProfileSync = DesktopProfileSync(config.env, config.osName),
    private val managedPaths: List<Path> = config.managedFiles,
    /** The Desktop policy values the person set in the console, laid over splice's policy; none when null. */
    private val overrides: DesktopPolicyOverrides? = null,
    /** Where a profile sync that failed is said: the daemon log, or the command's stderr. */
    private val log: LogSink = LogSink {},
) {
    private val files = DesktopLibraryFiles()
    internal val launch = overrides?.let {
        DesktopCodeLaunch(config.env, it.file.parent, ManagedSettings(config.osName))
    }

    /** splice's policy for this Desktop, layer by layer, the console's values among them. */
    public val layers: DesktopPolicyLayers = DesktopPolicyLayers(config, defaults, overrides)

    private val managedReader = DesktopManagedFile()

    /** The first managed configuration of this platform (or the test fixture when redirected) beside which Desktop
     *  reads no local one, after its path and why (DesktopManagedFile); null when Desktop still reads the library. */
    private fun shadowing(): String? = (DesktopManagedPolicy.redirected?.let(::listOf) ?: managedPaths)
        .filter { Files.exists(it, LinkOption.NOFOLLOW_LINKS) }
        .firstNotNullOfOrNull { file -> managedReader.shadows(file)?.let { "$file: $it" } }

    /** Why splice's configuration can't be put in now, or null when it can: a managed configuration decides Desktop's
     *  provider, the library holds a file splice can't read, or the library can't be written. */
    public fun refusal(): String? {
        val shadowed = shadowing()
        return when {
            shadowed != null -> "$shadowed, $MANAGED_DECIDES"
            !Files.isDirectory(config.library) -> files.unwritable(config.library)
            else -> unreadable(config.library) ?: files.unwritable(config.library)
        }
    }

    /** splice's configuration [id] put in and applied, pointing Desktop at [door] with the credential [helper]. [held]
     *  is what an earlier `on --app` recorded, kept while splice stays in; null puts splice in afresh. Callers that
     *  persist recovery state before mutating Desktop's library pass [prepared] from [LegacyBesideRepair.preparePutIn].
     *  The configuration is written as [revision] (see [publish]). Answers what to record, and the name of the
     *  configuration splice now stands in for, if there is one. */
    public fun putIn(
        id: String,
        door: String,
        helper: Path,
        held: DesktopAppRecord?,
        prepared: DesktopPutInPlan? = null,
        revision: String? = null,
    ): Pair<DesktopAppRecord, String?> {
        val plan = prepared ?: LegacyBesideRepair(files).preparePutIn(config, id, held)
        rewrite(id, door, helper, revision)
        files.write(config.meta, config.withSplice(plan.cleanMeta, id))
        syncProfileBestEffort()
        return plan.record to plan.replacedName
    }

    /** splice's configuration [id] taken out, as [held] recorded it was put in. */
    public fun takeOut(id: String, held: DesktopAppRecord) {
        if (DesktopConfigId.valid(id) || id == LEGACY_SIDE_BY_SIDE_ID) {
            DesktopConfigId.safeFile(config, id)?.let(Files::deleteIfExists)
        }
        files.read(config.meta)?.let { meta -> LegacyBesideRepair(files).restoreMeta(config, id, held, meta) }
        if (held.madeLibrary) files.removeIfEmpty(config.library)
    }

    /** Whether the library applies splice's configuration [id] now. */
    public fun applies(id: String): Boolean = files.read(config.meta)?.let(config::applied) == id

    /** Whether the configuration the library applies now is splice's: listed under an id splice writes, or with
     *  splice's own program for its credential. */
    public fun appliesSplice(): Boolean {
        val id = files.read(config.meta)?.let(config::applied) ?: return false
        if (id == SIDE_BY_SIDE_CONFIG_ID || id == LEGACY_SIDE_BY_SIDE_ID) return true
        val helper = DesktopConfigId.safeFile(config, id)?.let(files::read)?.let(config::credentialHelper)
        return helper?.substringAfterLast('/') == CREDENTIAL_FILE
    }

    /** The configuration the library applies now, by its name, when it is not [id]; null when it applies [id] or
     *  none. */
    public fun appliedOther(id: String?): String? {
        val meta = files.read(config.meta) ?: return null
        val applied = config.applied(meta)?.takeIf { it != id } ?: return null
        return config.nameOf(meta, applied) ?: applied
    }

    /** Whether a managed configuration leaves the library unread. */
    public fun managed(): Boolean = shadowing() != null

    /** The MCP servers this Desktop's `claude_desktop_config.json` holds, splice's and the person's, by name. */
    public fun servers(): Set<String> = profileSync.serversIn(config.profiles.gateway).keys

    /** The door address splice's configuration [id] gives Desktop, or null when it gives none. */
    public fun doorOf(id: String): String? = DesktopConfigId.safeFile(config, id)?.let(files::read)?.let(config::door)

    /** The library of each Claude Desktop started on a config folder of its own beside this one
     *  (DesktopAppConfig.beside). */
    public fun beside(): List<DesktopAppLibrary> =
        config.beside().map { DesktopAppLibrary(it, defaults, profileSync, it.managedFiles, overrides, log) }

    /** The isolated Claude (Splice) gateway library (`<home>/claude-splice/Claude-3p/configLibrary`) beside primary
     *  Desktop, inheriting this library's defaults, profile sync, managed-policy paths, overrides, and log. */
    public val isolated: DesktopAppLibrary
        get() {
            val root = config.profiles.base.resolve(SIDE_BY_SIDE_DIR_NAME)
            val isolatedConfig = DesktopAppConfig(env = config.env, osName = config.osName, baseDir = root)
            return DesktopAppLibrary(isolatedConfig, defaults, profileSync, managedPaths, overrides, log)
        }

    /** [models] written as the model list of the configuration this library applies, and splice's policy given to it
     *  where it says nothing (DesktopAppConfig.withPolicy), when that configuration points Desktop at [door]; whether
     *  anything was written. A library that applies none, or one that points elsewhere, is left as it is: this never
     *  applies a configuration, changes a key one sets only to the value the console holds for it, and never writes the
     *  managed file. Desktop reads it at its next launch. The console's policy values are given over what the
     *  configuration says, and each key of [reset], which the console no longer holds, goes back to splice's policy
     *  (DesktopPolicyLayers.forced). What is written carries [revision] among its headers ([CONFIG_REVISION_HEADER]),
     *  so the requests of a Desktop that loaded it say so; null keeps the one it has. */
    public fun publish(
        door: String,
        models: JsonArray? = null,
        reset: Set<String> = emptySet(),
        revision: String? = null,
    ): Boolean {
        val (file, current) = onDoor(door) ?: return false
        syncProfileBestEffort()
        val withModels = if (models != null) config.withModels(current, models) else current
        val published = layers.forced(config.withPolicy(withModels, layers.effective()), reset)
        val updated = withLauncher(published)
        return if (updated == current) {
            false
        } else {
            files.write(file, stamped(updated, revision))
            true
        }
    }

    /** The configuration this library applies, its file and what it holds, when it is one of the library's own and
     *  points Desktop at [door]; null otherwise. */
    public fun onDoor(door: String): Pair<Path, JsonObject>? {
        val id = files.read(config.meta)?.let(config::applied) ?: return null
        val file = config.file(id).normalize().takeIf { it.parent == config.library.normalize() } ?: return null
        return file.takeIf { Files.isRegularFile(it, LinkOption.NOFOLLOW_LINKS) }
            ?.let(files::read)
            ?.takeIf { config.door(it)?.trimEnd('/') == door.trimEnd('/') }
            ?.let { file to it }
    }

    /** The gateway profile given what the person has in Claude Code and the 1P Desktop (DesktopProfileSync). It never
     *  stops splice's configuration going in, and a failure is said, with the profile, so a missing server or skill can
     *  be traced. */
    private fun syncProfileBestEffort() {
        val appData = config.profiles.gateway
        Cancellables.runCatchingCancellable { profileSync.syncInto(appData) }.onFailure { failure ->
            val why = SafeFailureText.render(failure)
            log("[desktop] $appData was not given your MCP servers, extensions and skills ($why)\n")
        }
    }

    /** splice's configuration [id] written for [door] and [helper] as [revision], with its policy for Desktop. */
    public fun rewrite(id: String, door: String, helper: Path, revision: String? = null): Unit =
        files.write(config.file(id), stamped(profile(door, helper), revision))

    private fun profile(door: String, helper: Path): JsonObject =
        withLauncher(config.config(door, helper.toString(), layers.effective()))

    /** [configuration] with [revision] among the headers each of Desktop's requests carries; as it is with none. */
    private fun stamped(configuration: JsonObject, revision: String?): JsonObject {
        val headers = configuration[REQUEST_HEADERS] as? JsonObject
        if (revision == null || headers == null) return configuration
        val marked = JsonObject(headers + (CONFIG_REVISION_HEADER to JsonPrimitive(revision)))
        return JsonObject(configuration + (REQUEST_HEADERS to marked))
    }

    private fun withLauncher(profile: JsonObject): JsonObject = launch?.applyTo(profile) ?: profile

    /** Why [library] can't be read: it can't be listed, or its `_meta.json` can't be read as a JSON object.
     *  Unrelated files or dangling links in [library] that splice never reads do not block Desktop setup. */
    private fun unreadable(library: Path): String? {
        Cancellables.runCatchingCancellable { Files.list(library).close() }
            .getOrElse { return "$library can't be read (${SafeFailureText.render(it)})" }
        return when {
            !Files.exists(config.meta, LinkOption.NOFOLLOW_LINKS) -> null
            !Files.isRegularFile(config.meta, LinkOption.NOFOLLOW_LINKS) -> "${config.meta} is not a regular file"
            !Files.isReadable(config.meta) -> "${config.meta} can't be read"
            files.read(config.meta) == null -> "${config.meta} can't be read as a JSON object"
            else -> null
        }
    }
}

/** Test-only override for the platform's managed configuration path. */
internal object DesktopManagedPolicy {
    @Volatile
    internal var redirected: Path? = null
}

// Desktop's key for the headers every request of its carries.
private const val REQUEST_HEADERS = "inferenceCustomHeaders"

// Why a managed configuration refuses app mode, after its path and what it holds.
private const val MANAGED_DECIDES = "so a managed configuration decides Claude Desktop's provider over any local " +
    "one and splice's would not be used"
