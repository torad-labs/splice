package splice.lifecycle.seatd

import splice.core.GATEWAY_VERSION
import splice.lifecycle.seatd.SeatdInstaller.Failure
import splice.lifecycle.seatd.SeatdInstaller.Result.Failed
import splice.lifecycle.upgrade.RELEASE_SITE
import splice.storage.install.seatdPipeRepository
import java.nio.file.Path

internal class SeatdInstallFailures(private val retryCommand: String) {
    fun unpinned(): Failed = Failed(
        Failure.NO_REVIEWED_RELEASE,
        "No reviewed seatd release is pinned yet. Check $seatdPipeRepository for release news.",
    )

    fun unsupported(platform: SeatdPlatform): Failed = Failed(
        Failure.UNSUPPORTED_PLATFORM,
        "seatd is not available for ${platform.os} (${platform.arch}). " +
            "See $seatdPipeRepository for supported platforms.",
    )

    fun mismatch(): Failed = Failed(
        Failure.CHECKSUM_MISMATCH,
        "The seatd download did not match its reviewed SHA-256 checksum. Nothing was installed. " +
            "Run `$retryCommand` to retry. If it happens again, report it at $seatdPipeRepository/issues.",
    )

    fun invalidArchive(): Failed = Failed(
        Failure.INVALID_ARCHIVE,
        "The seatd archive did not match the expected release bundle layout (seatd, LICENSE, " +
            "THIRD_PARTY_NOTICES.md, seatd-pipe symlink and platform files). Nothing was installed. " +
            "Report the archive at $seatdPipeRepository/issues.",
    )

    fun absent(): Failed = Failed(
        Failure.DOWNLOAD_FAILED,
        "No published Splice $GATEWAY_VERSION release with seatd was found. " +
            "Install a released Splice from $RELEASE_SITE, then run `$retryCommand`.",
    )

    fun download(): Failed = Failed(
        Failure.DOWNLOAD_FAILED,
        "Could not download seatd from Splice $GATEWAY_VERSION. Check your connection and run `$retryCommand`.",
    )

    fun atomicActivation(folder: Path, detail: String? = null): Failed = Failed(
        Failure.ATOMIC_ACTIVATION_FAILED,
        "Could not atomically activate seatd at $folder. The existing installation was not changed. " +
            listOfNotNull(detail, "Retry with `$retryCommand`.").joinToString(". "),
    )

    fun notWritable(folder: Path): Failed = Failed(
        Failure.NOT_WRITABLE,
        "Cannot install seatd in $folder. Make sure the folder is writable, allows executables, " +
            "and has free disk space, then run `$retryCommand`.",
    )

    fun inProgress(): Failed = Failed(
        Failure.INSTALL_IN_PROGRESS,
        "Another seatd install is running. Wait for it to finish, then run `$retryCommand`.",
    )
}
