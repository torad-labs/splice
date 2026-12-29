// NEW: v0.4.0 FEATURES.md §5 — where `splice upgrade` keeps releases and what it repoints. The
// layout is the one install.sh already writes (jar + shim under the share dir, wrappers in bin,
// config and credentials elsewhere — never touched here) plus one directory per release under
// <share>/releases/<version>/ holding the PRISTINE jar and launch shim, with `current` and
// `previous` links. The live jar becomes a symlink into the current release; the live shim stays a
// real file, which every activation overwrites with the release's own shim. A local edit to it
// survives only as the saved copy (`splice-launch.edited`) UpgradeWrapper writes first; a host that
// patches the shim after install is the case this is for.
package splice.lifecycle.upgrade

import splice.core.GATEWAY_VERSION
import splice.core.terminal.RESET
import splice.core.terminal.TerminalOutput
import splice.core.terminal.YELLOW
import splice.core.util.Cancellables
import splice.core.util.EnvReader
import splice.core.util.SafeFailureText
import splice.launch.install.InstallLayout
import splice.lifecycle.hub.HubUnits
import splice.lifecycle.release.ReleaseDirectories
import splice.lifecycle.units.SpliceUnits
import splice.topology.TopologyStatePaths
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption

internal const val JAR_ASSET = "splice.jar"

/** The jar's class archive, which the launcher reads beside it; never published, recorded on each machine. */
internal const val ARCHIVE_ASSET = "splice.jsa"
internal const val SHIM_ASSET = "splice-launch"

/** Where an upgrade saves a live shim that differed from its release's copy (UpgradeWrapper). */
internal const val EDITED_SHIM = "splice-launch.edited"
private const val STAGING_PREFIX = ".staging-"
private const val DISPLACED_RELEASE_PREFIX = ".displaced-"
internal const val UPGRADE_PAD = 11
private const val CURRENT_LINK = "current"
private const val PREVIOUS_LINK = "previous"

/** install.sh writes the same name (MANAGED_MARKER there). */
private const val MANAGED_MARKER = "managed-install"

/** The file in splice's state folder that lists the releases this machine put back or rolled back from. */
private const val REJECTED_FILE = "upgrade-rejected"

/** [units] are the MCP hub's systemd units on this machine, or null where the hub's front is not installed.
 *  [daemonUnits] is splice's systemd user units folder on Linux, or null off Linux (#525). */
internal class UpgradeLayout(
    private val env: EnvReader,
    installLayout: InstallLayout = InstallLayout(),
    val units: HubUnits? = null,
    val daemonUnits: SpliceUnits? = null,
) {
    val share: Path = installLayout.shareDir(env)
    val liveJar: Path = share.resolve(JAR_ASSET)
    val liveShim: Path = installLayout.launchShimPath(env)
    val releases: Path = share.resolve("releases")
    val current: Path = releases.resolve(CURRENT_LINK)
    val previous: Path = releases.resolve(PREVIOUS_LINK)

    /** The managed-install marker: install.sh or `splice upgrade` laid this install down, so splice may replace it.
     *  The daemon's updater acts only where it exists, never on a jar a person or a build script copied into place. */
    val managedMarker: Path = share.resolve(MANAGED_MARKER)

    fun isManaged(): Boolean = Files.isRegularFile(managedMarker)

    /** The releases this machine put back or rolled back from, kept in splice's state folder so a restart, which every
     *  put-back is, does not forget them. Resolved on first use: most layouts never read it. */
    val rejected: RejectedReleases by lazy {
        RejectedReleases(TopologyStatePaths(env).current().stateDir.resolve(REJECTED_FILE))
    }

    /** Written after an activation, so an install `splice upgrade` has once replaced is managed from then on. */
    fun markManaged() {
        if (!isManaged()) Files.writeString(managedMarker, "splice upgrade\n")
    }

    /** Releases live exactly one normalized SemVer 2.0.0 segment below releases/: a link name ("current"),
     *  "..", an absolute path, a leading zero or an empty identifier is refused BEFORE a path is built,
     *  whoever supplies it — a candidate jar's version line, --to, or a previous link's target. */
    fun versionDir(version: String): Upgraded<Path> =
        if (ReleaseDirectories.isVersion(version)) {
            Upgraded.Ok(releases.resolve(version))
        } else {
            Upgraded.Refused("release version '$version' is not a normalized SemVer version")
        }

    /** A stage no earlier upgrade can have left files in: a pid comes round again, the instant does not. */
    fun stagingDir(): Path = releases.resolve("$STAGING_PREFIX${ProcessHandle.current().pid()}-${System.nanoTime()}")

    /** The version the live jar points at: the current link when one exists, else this CLI's own. */
    fun installedVersion(): String = pointedVersion(current) ?: GATEWAY_VERSION

    /** What [link] names, or null when there is no link there; a folder that cannot be read throws, since the link
     *  may well be in it. */
    fun pointedVersion(link: Path): String? {
        if (Files.notExists(link, LinkOption.NOFOLLOW_LINKS)) return null
        val isLink = Files.getAttribute(link, "isSymbolicLink", LinkOption.NOFOLLOW_LINKS) == true
        return if (isLink) Files.readSymbolicLink(link).fileName.toString() else null
    }

    /** A flat install (install.sh before 0.4.0) has no release copy of what it runs; record the live
     *  jar AND shim under its version so rollback has somewhere to go. The live shim is the one that
     *  pairs with that jar (a shim and a jar are version-locked by the launch handshake), local edit
     *  included: the pristine bytes are gone, and a rollback that copied nothing failed on the
     *  missing file (review 2026-09-14). With no pristine copy, preserve those unknown bytes
     *  separately too, edited or not; return that saved path for the upgrade's explanation. */
    fun ensureCurrentRecorded(): Upgraded<Path?> {
        if (Files.isSymbolicLink(current)) return Upgraded.Ok(null)
        return versionDir(installedVersion()).then { dir -> Upgraded.Ok(record(dir)) }
    }

    private fun record(dir: Path): Path? {
        Files.createDirectories(dir)
        if (!Files.exists(dir.resolve(JAR_ASSET))) {
            Files.copy(liveJar, dir.resolve(JAR_ASSET), StandardCopyOption.COPY_ATTRIBUTES)
        }
        val preserved = if (!Files.exists(dir.resolve(SHIM_ASSET)) && Files.exists(liveShim)) {
            val saved = dir.resolve(EDITED_SHIM)
            // A retry must not overwrite a copy a previous recording attempt already kept.
            if (!Files.exists(saved)) Files.copy(liveShim, saved, StandardCopyOption.COPY_ATTRIBUTES)
            Files.copy(liveShim, dir.resolve(SHIM_ASSET), StandardCopyOption.COPY_ATTRIBUTES)
            saved
        } else {
            null
        }
        point(current, dir.fileName)
        return preserved
    }

    /** Symlink swap: a sibling temp link, then ONE rename — the name never dangles, and a regular
     *  file at [link] (the flat install's jar) is replaced the same way. */
    fun point(link: Path, target: Path) {
        // Named per process and instant: two upgrades racing on one install never share a temp link.
        val stamp = "${ProcessHandle.current().pid()}-${System.nanoTime()}"
        val tmp = link.resolveSibling("${link.fileName}.upgrade-$stamp.tmp")
        try {
            Files.createSymbolicLink(tmp, target)
            Files.move(tmp, link, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally {
            Files.deleteIfExists(tmp)
        }
    }

    /** Every release that is neither current nor previous, oldest debris included — but never the staging
     *  directory of an upgrade that is still running (its pid is alive), nor a folder no upgrade made. A folder
     *  that [setAside] moved out of the way is debris too, once its upgrade has settled. */
    fun prunable(): List<Path> {
        val keep = setOfNotNull(pointedVersion(current), pointedVersion(previous))
        return ReleaseDirectories.children(releases).filter { dir ->
            val name = dir.fileName.toString()
            val staging = name.startsWith(STAGING_PREFIX)
            val pid = name.removePrefix(STAGING_PREFIX).substringBefore('-').takeIf { staging }?.toLongOrNull()
            val liveStaging = pid != null && ProcessHandle.of(pid).map { it.isAlive }.orElse(false)
            val ours = staging || name.startsWith(DISPLACED_RELEASE_PREFIX) || ReleaseDirectories.isVersion(name)
            ours && name !in keep && !liveStaging
        }
    }

    /** Makes room for a replacement of release folder [dir] without ever leaving its name empty for long: a folder is
     *  renamed out of the way and returned, so [settleAside] can put it back; anything else in the way is discarded. */
    fun setAside(dir: Path): Path? {
        if (!Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) {
            discard(dir)
            return null
        }
        val aside = releases.resolve("$DISPLACED_RELEASE_PREFIX${ProcessHandle.current().pid()}-${System.nanoTime()}")
        Files.move(dir, aside, StandardCopyOption.ATOMIC_MOVE)
        return aside
    }

    /** Ends [setAside] once the replacement in [dir] is known to have been [activated] or not. An activated
     *  replacement keeps its name and the old folder goes. One that was not activated, under a name `current` or
     *  `previous` still selects, gives the name back to the old folder: a pointer must keep naming the build it named. */
    fun settleAside(dir: Path, aside: Path?, activated: Boolean) {
        if (aside == null) return
        val keep = setOfNotNull(pointedVersion(current), pointedVersion(previous))
        if (activated || dir.fileName.toString() !in keep) {
            discard(aside)
            return
        }
        val replacement = setAside(dir)
        try {
            Files.move(aside, dir, StandardCopyOption.ATOMIC_MOVE)
        } catch (failure: IOException) {
            if (replacement != null) Files.move(replacement, dir, StandardCopyOption.ATOMIC_MOVE)
            throw failure
        }
        replacement?.let(::discard)
    }

    fun discard(path: Path) = ReleaseDirectories.discard(path)

    /** The jar's own version line must be a plain semver segment (versionDir refuses anything else)
     *  and must confirm --to when one was given. */
    fun confirmVersion(version: String, requested: String?): Upgraded<String> = versionDir(version).then {
        val wanted = requested?.removePrefix("v")
        if (wanted != null && wanted != version) {
            Upgraded.Refused("release $requested delivered a jar reporting $version; refusing to activate it")
        } else {
            Upgraded.Ok(version)
        }
    }
}

/** The releases this machine refused after trying them: one an upgrade put back because it did not come up serving and
 *  ready, or the person chose to go back. The updater skips them (UpgradeAuto); a newer release is not
 *  on the list, so it is tried, and `--to` never reads the list, so a person can always install one by hand. One
 *  version per line; each write replaces the file whole, so a reader never sees half a list. */
internal class RejectedReleases(private val file: Path) {
    fun has(version: String): Boolean = version in read()

    fun reject(version: String) {
        if (!has(version)) write(read() + version)
    }

    /** Records [version] as refused; a state folder that cannot be written is said, never a reason to stop. */
    fun recordRefusal(version: String, output: TerminalOutput) {
        val label = "refused".padEnd(UPGRADE_PAD)
        Cancellables.runCatchingBestEffort { reject(version) }.fold(
            onSuccess = { output.line("  $label $version; auto-update will not install it again") },
            onFailure = {
                val why = SafeFailureText.render(it)
                output.line("  $YELLOW!$RESET ${"unrecorded".padEnd(UPGRADE_PAD)} $version ($why)")
            },
        )
    }

    /** A release installed and confirmed after all, by `--to`, is no longer refused. */
    fun forgive(version: String) {
        if (has(version)) write(read() - version)
    }

    private fun read(): Set<String> = if (Files.isRegularFile(file)) {
        Files.readAllLines(file).map(String::trim).filter(String::isNotEmpty).toSet()
    } else {
        emptySet()
    }

    private fun write(versions: Set<String>) {
        Files.createDirectories(file.parent)
        val tmp = file.resolveSibling("${file.fileName}.${ProcessHandle.current().pid()}.tmp")
        Files.writeString(tmp, versions.joinToString("") { "$it\n" })
        Files.move(tmp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    }
}
