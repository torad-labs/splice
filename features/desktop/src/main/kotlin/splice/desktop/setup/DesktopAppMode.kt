// NEW: desktop-full (docs/specs/desktop-full.md, df-app-on and df-diagnostics). The one owner of what splice changes in
// Claude Desktop: its configuration in Desktop's 3P library (DesktopAppLibrary), the programs Desktop runs for splice
// (DesktopPrograms: the credential helper that configuration names, and the launcher), when splice last changed the
// library, and which mode Desktop is in.
// `splice desktop on` puts it in, `off` and `splice uninstall` take out exactly what it put in, and a daemon start keeps
// it current. It never touches the terminal's environment or `~/.claude/settings.json`: Desktop's Code tab runs Claude
// Code over the same `~/.claude` as the terminal, so its settings and sessions stay shared. Used by the daemon's switch
// and, with no daemon, by `splice uninstall`.
package splice.desktop.setup

import kotlinx.serialization.json.JsonArray
import splice.client.desktop.DesktopConfigId
import splice.core.topology.desktop.DesktopConfig
import splice.core.util.Cancellables
import splice.core.util.HandledFailures
import splice.core.util.SafeFailureText
import splice.core.util.WallClockIso
import splice.desktop.DOOR_PATH
import splice.desktop.REMOTE_DOOR_PATH
import splice.desktop.catalog.DesktopLineup
import splice.desktop.catalog.DoorCatalog
import splice.desktop.record.DesktopAppRecord
import splice.desktop.record.DesktopRecord
import splice.desktop.record.DesktopRecords
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.time.Instant
import java.util.UUID

/** Which mode Claude Desktop is in, as JSON names it. [STANDARD] is the Code-tab door an older splice opened through
 *  Desktop's environment store, still answered until `splice desktop on` replaces it. */
public enum class DesktopMode(public val wire: String) {
    OFF("off"),
    STANDARD("standard"),
    APP("app"),
    SIDE_BY_SIDE("side_by_side"),
    OTHER("other"),
    ;

    /** This mode in words, where [other] names the configuration that decides Desktop's provider in [OTHER]. */
    public fun said(other: String?): String = when (this) {
        APP -> "on: all of Claude Desktop (Chat, Cowork and the Code tab) runs on splice"
        SIDE_BY_SIDE -> "on: Claude (Splice) gateway mode (your regular Claude Desktop stays untouched)"
        STANDARD -> STANDARD_SAID
        OTHER -> "another configuration decides Claude Desktop's provider ($other), so it does not use splice"
        OFF -> "off"
    }
}

/** The MCP servers a Desktop on the gateway has, by [names], and whether the one open now has read them ([loaded]):
 *  null where the door has seen no start of it. */
public data class DesktopServers(public val names: Set<String>, public val loaded: Boolean?) {
    /** The servers as `splice doctor` says them. */
    public fun said(): String = "MCP servers: ${names.joinToString().ifEmpty { "none" }}"
}

public class DesktopAppMode(
    private val records: DesktopRecords,
    private val library: DesktopAppLibrary,
    private val helper: DesktopPrograms,
    /** splice.toml's `[desktop]`, whose big window is the bar a model's 1M variant is published against. */
    private val desktop: DesktopConfig = DesktopConfig(),
    private val now: WallClockIso = WallClockIso { Instant.now().toString() },
) {
    /** Why splice's configuration can't be put in now, with nothing changed, or null when it can. */
    public fun refusal(replaceDefault: Boolean = true): String? =
        (if (replaceDefault) library else library.isolated).refusal()

    public val nativeCode: Boolean get() = library.launch?.native() == true

    /** The model list Desktop's configuration is given for [lineup], [first] listed first: the one projection every
     *  configuration splice writes reads, so `on` and each republish publish the same 1M variants. */
    public fun models(lineup: DesktopLineup, first: String?): JsonArray =
        DoorCatalog(lineup, desktop).inferenceModels(first)

    /** Keep every applied gateway configuration on [door] aligned with the provider catalog and given splice's policy. */
    public fun publish(door: String, lineup: DesktopLineup, first: String?): Boolean =
        publishModels(door, models(lineup, first))

    /** [models] written into every applied gateway configuration on [door], with splice's policy; whether any was. */
    public fun publishModels(door: String, models: JsonArray): Boolean =
        (listOf(library) + library.beside())
            .count { it.publish(door, models, revision = records.get().configRevision) } > 0

    /** desktop-remote-door: where Claude (Splice) reaches another machine's door, this machine's relay beside [door]
     *  (RemoteDoorRelay); Desktop takes an http gateway address on loopback alone. */
    public fun relay(door: String): String = door.trimEnd('/').removeSuffix(DOOR_PATH) + REMOTE_DOOR_PATH

    /** The address Claude (Splice)'s profile names: the relay while [record] puts it on another machine's door, else
     *  [door]. */
    public fun besideDoor(door: String, record: DesktopRecord = records.get()): String =
        if (record.remoteDoor != null) relay(door) else door

    /** Sets up the isolated `Claude (Splice)` gateway profile (`claude-splice/Claude-3p/configLibrary`) pointing at
     *  [door] with valid UUID [SIDE_BY_SIDE_CONFIG_ID] and ensures the OS `Claude (Splice)` launcher, without creating
     *  or touching primary `Claude-3p` (and restoring primary `Claude-3p` if an older takeover was recorded). Answers
     *  how the person opens it: from Applications where its launcher is there, else by the command, saying why. */
    public fun putInIsolated(door: String): String {
        val record = records.get()
        val prevId = record.appId
        val prevHeld = record.appLibrary
        if (prevId != null && prevHeld != null) {
            library.takeOut(prevId, prevHeld)
            records.update { it.copy(appLibrary = null, configWrittenAt = now()) }
        }
        val laid = helper.lay(door)
        val revision = nextRevision()
        val isolated = library.isolated
        Files.createDirectories(isolated.config.profiles.base)
        val files = DesktopLibraryFiles()
        val repair = LegacyBesideRepair(files)
        val applied = files.read(isolated.config.meta)?.let(isolated.config::applied)
        val alreadyOnDoor = applied != null &&
            DesktopConfigId.valid(applied) &&
            isolated.doorOf(applied)?.trimEnd('/') == door.trimEnd('/')
        if (alreadyOnDoor) {
            repair.clearHybridPointer(isolated.config)
            isolated.rewrite(applied, door, laid, revision)
        } else {
            isolated.putIn(SIDE_BY_SIDE_CONFIG_ID, door, laid, held = null, revision = revision)
        }
        repair.retire(isolated.config)
        repair.repairAll(library.beside(), door, helper, laidHelper = laid, revision = revision)
        records.update { it.copy(configWrittenAt = now(), configRevision = revision) }
        val missing = launcherMissing() ?: return OPEN_IN_APPLICATIONS
        return "$OPEN_BY_COMMAND ($missing)"
    }

    /** The OS launcher of Claude (Splice) kept current, or installed where there is none: why there is still none, or
     *  null when there is one. */
    private fun launcherMissing(): String? = Cancellables.runCatchingBestEffort {
        val launchers = SideBySideLaunchers(library.config.env, library.config.osName)
        val skipped = when (val kept = launchers.refreshManaged()) {
            is AppLauncherRefresh.Refreshed, is AppLauncherRefresh.Current, is AppLauncherRefresh.Fallback -> null
            is AppLauncherRefresh.Skipped -> kept.reason
            AppLauncherRefresh.Absent -> (launchers.installDesktopApp() as? AppLauncherInstall.Skipped)?.reason
        }
        skipped.takeUnless { launchers.isInstalled() }
    }.getOrElse { failure ->
        HandledFailures.record("desktop.isolated.install_launcher", failure)
        SafeFailureText.render(failure)
    }

    /** The name of a configuration about to be written, which no Desktop has loaded yet. */
    private fun nextRevision(): String = UUID.randomUUID().toString()

    /** splice's configuration put in for [door] and applied, and the helper laid. Answers the words for what it now
     *  stands in for: empty, or " It replaces <name> while splice is on; …." with a space before it. */
    public fun putIn(door: String): String {
        val record = records.get()
        val repair = LegacyBesideRepair()
        val id = record.appId?.takeIf(DesktopConfigId::valid) ?: UUID.randomUUID().toString()
        val plan = repair.preparePutIn(library.config, id, record.appLibrary)
        val laid = helper.lay(door)
        val revision = nextRevision()
        // Persist the recovery record durably BEFORE modifying live Desktop files so a failed save leaves `_meta.json`
        // untouched and any later interruption still has a complete recovery record for `splice desktop off`.
        records.update {
            it.copy(appId = id, appLibrary = plan.record, configWrittenAt = now(), configRevision = revision)
        }
        val (_, replaced) = library.putIn(id, door, laid, record.appLibrary, prepared = plan, revision = revision)
        repair.retire(library.config)
        repair.repairAll(library.beside(), door, helper, laidHelper = laid, revision = revision)
        return replaced?.let { " It replaces $it while splice is on; `splice desktop off` puts it back." }.orEmpty()
    }

    /** splice's configuration taken out (primary takeover and optionally isolated `Claude (Splice)`), and its helpers
     *  removed. Returns true when a primary takeover configuration was removed. */
    public fun takeOut(includeIsolated: Boolean = false): Boolean {
        val record = records.get()
        val id = record.appId
        val held = record.appLibrary
        val tookOutPrimary = id != null && held != null
        if (tookOutPrimary) {
            library.takeOut(id, held)
            records.update { it.copy(appLibrary = null, configWrittenAt = now(), configRevision = null) }
        }
        if (includeIsolated) {
            val target = library.isolated
            if (target.applies(SIDE_BY_SIDE_CONFIG_ID)) {
                target.takeOut(
                    SIDE_BY_SIDE_CONFIG_ID,
                    DesktopAppRecord(replacedApplied = null, metaBefore = null, madeLibrary = false),
                )
                records.update { it.copy(configRevision = null) }
            }
        }
        if (tookOutPrimary || includeIsolated) helper.remove()
        return tookOutPrimary
    }

    /** At a daemon start with splice's configuration active on disk: lays the helper again so it follows an upgrade,
     *  heals invalid non-UUID ids or stale `hybridPointer` entries, and rewrites the door address when changed. Never
     *  creates `Claude-3p/configLibrary` or touches primary Desktop unless `_meta.json` already exists on disk and
     *  currently applies Splice's [DesktopRecord.appId]. When Desktop is off, only removes unread `splice-side-by-side`
     *  debris without laying helpers. */
    public fun refreshed(door: String): Boolean {
        val record = records.get()
        val repair = LegacyBesideRepair()
        val beside = library.beside()
        val id = record.appId
        val primaryActive = record.appLibrary != null &&
            id != null &&
            Files.isRegularFile(library.config.meta, LinkOption.NOFOLLOW_LINKS) &&
            library.applies(id)
        val laid = if (primaryActive) helper.lay(door) else null
        val primaryRefreshed = if (primaryActive) {
            refreshPrimary(record, requireNotNull(id), door, requireNotNull(laid), repair)
        } else {
            false
        }
        val besideRefreshed = if (record.on) {
            refreshBeside(beside, besideDoor(door, record), laid = laid, repair = repair)
        } else {
            beside.forEach { sibling ->
                Cancellables.runCatchingCancellable { repair.retire(sibling.config) }
                    .onFailure { HandledFailures.record("desktop.repair.sibling_off", it) }
            }
            false
        }
        return primaryRefreshed || besideRefreshed
    }

    private fun refreshBeside(
        beside: List<DesktopAppLibrary>,
        door: String,
        laid: Path?,
        repair: LegacyBesideRepair,
    ): Boolean {
        val needsHelper = laid != null || beside.any { it.onDoor(door) != null || it.applies(SIDE_BY_SIDE_CONFIG_ID) }
        val program = laid ?: if (needsHelper) helper.lay(door) else null
        val revision = nextRevision()
        val repaired = repair.repairAll(beside, door, helper, laidHelper = program, revision = revision)
        val cleared = beside.count { sibling ->
            Cancellables.runCatchingCancellable {
                sibling.onDoor(door) != null && repair.clearHybridPointer(sibling.config)
            }.onFailure { HandledFailures.record("desktop.repair.sibling_hybrid", it) }.getOrDefault(false)
        } > 0
        if (repaired || cleared) rewritten(revision.takeIf { repaired })
        return repaired || cleared
    }

    /** Splice's configuration given to Desktop anew at a daemon start: written as [revision], or with null as it was and
     *  only chosen again over what a stale `hybridPointer` named. */
    private fun rewritten(revision: String?) {
        records.update { it.copy(configWrittenAt = now(), configRevision = revision ?: it.configRevision) }
    }

    private fun refreshPrimary(
        record: DesktopRecord,
        id: String,
        door: String,
        laid: Path,
        repair: LegacyBesideRepair,
    ): Boolean {
        if (!Files.isRegularFile(library.config.meta, LinkOption.NOFOLLOW_LINKS) || !library.applies(id)) {
            return false
        }
        val revision = nextRevision()
        return if (!DesktopConfigId.valid(id)) {
            val migrated = UUID.randomUUID().toString()
            val plan = repair.preparePutIn(library.config, migrated, record.appLibrary)
            records.update {
                it.copy(appId = migrated, appLibrary = plan.record, configWrittenAt = now(), configRevision = revision)
            }
            library.putIn(migrated, door, laid, record.appLibrary, prepared = plan, revision = revision)
            repair.retire(library.config)
            true
        } else {
            val clearedHybrid = repair.clearHybridPointer(library.config) { hybrid ->
                records.update { current ->
                    val captured = current.appLibrary?.copy(replacedHybrid = hybrid, replacedHybridCaptured = true)
                    current.copy(appLibrary = captured)
                }
            }
            val doorChanged = library.doorOf(id) != door
            if (doorChanged) library.rewrite(id, door, laid, revision)
            if (doorChanged || clearedHybrid) rewritten(revision.takeIf { doorChanged })
            doorChanged || clearedHybrid
        }
    }

    /** Whether a Desktop beside the regular one applies splice's configuration: Claude (Splice). A second Desktop on a
     *  configuration of the person's own is not one. */
    public fun hasBeside(): Boolean = library.beside().any { it.appliesSplice() }

    /** Which mode Desktop is in: a managed configuration decides over every profile; then side-by-side Claude
     *  (Splice), whatever the regular app applies beside it; then another configuration the regular app applies; then
     *  splice's configuration applied there; then an older splice's environment-store door; else off.
     *  Claude (Splice) reads its own profile's library and never the regular app's, so a configuration of the
     *  person's own applied there does not take it off splice. Until Dec 9, 2026 that configuration was asked first:
     *  with one applied, a default `splice desktop on` set Claude (Splice) up and this still answered [OTHER], "it
     *  does not use splice", to `splice desktop`, `splice doctor` and the console. */
    public fun mode(): DesktopMode {
        val record = records.get()
        return when {
            library.managed() -> DesktopMode.OTHER
            record.onBeside() && hasBeside() -> DesktopMode.SIDE_BY_SIDE
            other(record) != null -> DesktopMode.OTHER
            !record.on -> DesktopMode.OFF
            appliesApp(record) -> DesktopMode.APP
            record.appLibrary != null -> DesktopMode.OFF
            else -> DesktopMode.STANDARD
        }
    }

    private fun appliesApp(record: DesktopRecord): Boolean =
        record.appLibrary != null && record.appId?.let { DesktopConfigId.valid(it) && library.applies(it) } == true

    /** Which mode Desktop is in, in words; Claude (Splice) on another machine's door (desktop-remote-door) names it. */
    public fun said(record: DesktopRecord = records.get()): String {
        val mode = mode()
        val remote = record.remoteDoor?.takeIf { mode == DesktopMode.SIDE_BY_SIDE } ?: return mode.said(other(record))
        return "on: Claude (Splice) gateway mode on ${remote.machine}'s door at ${remote.url} (your regular Claude " +
            "Desktop stays untouched)"
    }

    /** The name of the configuration Desktop applies that is not splice's, "a managed configuration" for the managed
     *  file; null when Desktop applies splice's or none. */
    public fun other(record: DesktopRecord = records.get()): String? =
        if (library.managed()) MANAGED_NAME else library.appliedOther(record.appId)

    /** The MCP servers of the Desktop on the gateway; null outside gateway modes. It reads them only at launch, when
     *  it also asks the door for its models (DesktopCaller.discovered), unless another machine's door answers it. */
    public fun servers(record: DesktopRecord = records.get()): DesktopServers? {
        val names = when (mode()) {
            DesktopMode.APP -> library.servers()
            DesktopMode.SIDE_BY_SIDE -> library.isolated.servers()
            DesktopMode.OFF, DesktopMode.STANDARD, DesktopMode.OTHER -> return null
        }
        return DesktopServers(names, record.mcpRead?.let { it == names }.takeIf { record.remoteDoor == null })
    }

    /** Whether Desktop has been reopened since splice last changed its configuration, as a request on that change says:
     *  null outside gateway modes, since only 3P gateway requests say they are Desktop's. */
    public fun relaunched(record: DesktopRecord = records.get()): Boolean? {
        val current = mode()
        if (current != DesktopMode.APP && current != DesktopMode.SIDE_BY_SIDE) return null
        return record.seenSinceWritten()
    }
}

// How a door an older splice opened through Desktop's environment variables is said.
private const val STANDARD_SAID = "on through the environment variables an older splice had you set in Desktop (the " +
    "Code tab only); `splice desktop on` sets all of Desktop up with nothing to paste"

// How Claude (Splice) is opened once its profile is set up: with its launcher in place, and without one, before why.
private const val OPEN_IN_APPLICATIONS = "Open Claude (Splice) in Applications (or `splice launch claude-desktop`)"
private const val OPEN_BY_COMMAND =
    "Open Claude (Splice) with `splice launch claude-desktop`; it is not in Applications"

// What a managed configuration is called where its name is said.
private const val MANAGED_NAME = "a managed configuration"
