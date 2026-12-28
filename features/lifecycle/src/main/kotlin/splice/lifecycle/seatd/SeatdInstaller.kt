package splice.lifecycle.seatd

import splice.core.util.EnvReader
import splice.core.util.HandledFailures
import splice.lifecycle.release.ReleaseDirectories
import splice.lifecycle.upgrade.JdkUpgradeFetch
import splice.lifecycle.upgrade.ReleaseLock
import splice.lifecycle.upgrade.ReleaseMutation
import splice.lifecycle.upgrade.ReleaseOrder
import splice.lifecycle.upgrade.UpgradeFetch
import splice.storage.config.InstallPaths
import splice.storage.install.SeatdOnMachine
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path

private const val SEATD_INSTALL_LOCK = ".install.lock"

/** Local availability and verified installation of the optional seatd bundle. */
public interface SeatdCompanion {
    /** The seatd this machine runs, wherever it came from: the person's own install, or a copy of splice's
     *  (SeatdOnMachine). [installed] is only about this release's own copy. */
    public fun onMachine(): SeatdOnMachine.Found? = installed()?.let {
        SeatdOnMachine.Found(it.path, it.path.resolveSibling(SEATD_PIPE_BINARY), ours = true, version = it.version)
    }

    /** The Code tab can run through seatd now: this release's copy is here, or the person runs their own. An older
     *  copy of splice's is neither, because the launchers name this release's. */
    public fun ready(): Boolean = installed() != null || onMachine()?.ours == false

    /** A launchable bundle at the pinned version path, even if a same-version refresh failed. */
    public fun installed(): SeatdInstaller.Location?

    /** Whether the usable bundle was verified against the running release's exact platform archive. */
    public fun current(): Boolean

    /** Whether any version is present to refresh, even if the running release pins another. */
    public fun hasInstallation(): Boolean

    /** Installs the running Splice release's pin. Blocking; the caller owns consent and output. */
    public fun install(): SeatdInstaller.Result
}

/** The one installer, backed by the pin shipped with the running release. */
public class SeatdInstaller(private val env: EnvReader = EnvReader(System::getenv)) : SeatdCompanion {
    private val downloader: UpgradeFetch by lazy { JdkUpgradeFetch() }

    /** The pinned version's stable launch path. */
    public data class Location(public val path: Path, public val version: String)

    /** The outcome of a consented install, including anything the caller needs to tell the user. */
    public sealed class Result {
        public data class Installed(
            public val location: Location,
            public val cleanupNotice: String?,
            /** What the person has to do for a daemon that runs this copy (SeatdDatabaseMove). */
            public val daemonNotice: String? = null,
        ) : Result()
        public data class AlreadyInstalled(public val location: Location) : Result()
        public data class Failed(public val kind: Failure, public val message: String) : Result()
    }

    public enum class Failure {
        CHECKSUM_MISMATCH,
        DOWNLOAD_FAILED,
        INVALID_ARCHIVE,
        ATOMIC_ACTIVATION_FAILED,
        NOT_WRITABLE,
        UNSUPPORTED_PLATFORM,
        NO_REVIEWED_RELEASE,
        INSTALL_IN_PROGRESS,
    }

    /** An independent install may already support today's protocol and still predate continuity fixes. */
    public fun newerPinThan(installed: String?): String? {
        val release = installed?.removePrefix("v")?.takeIf(ReleaseDirectories::isVersion) ?: return null
        return SeatdPins.current()?.takeIf { it.reviewed() }?.version?.takeIf {
            ReleaseOrder(it) > ReleaseOrder(release)
        }
    }

    override fun onMachine(): SeatdOnMachine.Found? = SeatdOnMachine(env).find()

    override fun ready(): Boolean = SeatdPins.current()?.let { ready(it, SeatdPlatform()) }
        ?: (onMachine()?.ours == false)

    internal fun ready(pin: SeatdPin, platform: SeatdPlatform): Boolean =
        installed(pin, platform) != null || satisfiesOutsidePin(pin)

    private fun satisfiesOutsidePin(pin: SeatdPin): Boolean {
        val found = onMachine() ?: return false
        return !found.ours || hasNewerStoreVersion(found, pin.version)
    }

    /** A newer copy already in splice's store (for example after `splice upgrade --rollback`) must stay in place
     *  rather than being treated as missing or downgraded over a migrated `seatd.db`. */
    private fun hasNewerStoreVersion(found: SeatdOnMachine.Found, pinVersion: String): Boolean =
        found.version?.takeIf(ReleaseDirectories::isVersion)?.let {
            ReleaseDirectories.isVersion(pinVersion) && ReleaseOrder(it) > ReleaseOrder(pinVersion)
        } == true

    /** Read-only lookup by file presence, with no download, hash or subprocess. */
    override fun installed(): Location? = SeatdPins.current()?.let { installed(it, SeatdPlatform()) }

    override fun current(): Boolean = SeatdPins.current()?.let { current(it, SeatdPlatform()) } == true

    /** Is there an installed version to refresh? The new jar's pin need not match the previous one. */
    override fun hasInstallation(): Boolean = versions(SeatdPlatform()).hasInstallation()

    /** Installs only the bundled pin. Call off the request thread, and only after affirmative consent. */
    override fun install(): Result = install(SeatdPins.current(), SeatdPlatform())

    internal fun installed(pin: SeatdPin, platform: SeatdPlatform): Location? =
        pin.takeIf { it.reviewed() && platform.key() in it.platforms }?.let {
            val versions = versions(platform)
            versions.location(it.version).takeIf { location -> versions.installed(location.path) }
        }

    internal fun current(pin: SeatdPin, platform: SeatdPlatform): Boolean {
        val asset = pin.takeIf(SeatdPin::reviewed)?.download(platform) ?: return false
        val versions = versions(platform)
        val found = onMachine()
        return versions.matches(versions.location(pin.version), asset) ||
            (found != null && found.ours && hasNewerStoreVersion(found, pin.version))
    }

    internal fun install(
        pin: SeatdPin?,
        platform: SeatdPlatform,
        fetch: UpgradeFetch? = null,
    ): Result {
        val messages = SeatdInstallFailures()
        val reviewed = pin?.takeIf(SeatdPin::reviewed) ?: return messages.unpinned()
        val asset = reviewed.download(platform, env("SPLICE_RELEASE_BASE_URL"))
            ?: return messages.unsupported(platform)
        val paths = InstallPaths(envReader = env)
        val versions = SeatdVersions(paths.seatdRoot, platform)
        val location = versions.location(reviewed.version)
        fun existing(): Result? {
            if (!versions.matches(location, asset)) return null
            SeatdBinLinks(versions.root, paths.binDir).link(location.path.parent)
            return Result.AlreadyInstalled(location)
        }
        // Creating bin links is a write too. If another install finishes first, verify its asset and
        // reuse it under the same lock rather than running the download or activation again.
        return underLock(versions.root, messages) {
            existing() ?: SeatdStage(versions, paths.binDir, location, fetch ?: downloader, messages).install(asset)
        }
    }

    private fun versions(platform: SeatdPlatform): SeatdVersions =
        SeatdVersions(InstallPaths(envReader = env).seatdRoot, platform)

    private fun underLock(
        root: Path,
        messages: SeatdInstallFailures,
        run: ReleaseMutation<Result>,
    ): Result = try {
        if (Files.isSymbolicLink(root)) {
            messages.notWritable(root)
        } else {
            val lock = ReleaseLock(root.resolve(SEATD_INSTALL_LOCK))
            lock.held(run) ?: messages.inProgress()
        }
    } catch (failure: IOException) {
        HandledFailures.record("seatd_installer.lock", failure)
        messages.notWritable(root)
    }
}
