// NEW: v0.4.0 SF01 — cross-process ordinal ownership for Kimi device login.
package splice.oauth

import splice.core.topology.AuthKind
import splice.core.util.Cancellables
import splice.core.util.HandledFailures
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.channels.OverlappingFileLockException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.util.concurrent.atomic.AtomicBoolean

/** Builds a device-login spec from the leased [OAuthLoginAccount] while the reservation guard is active. */
public fun interface ReservedSpecBuilder<T> {
    public operator fun invoke(account: OAuthLoginAccount): T
}

/** Leases automatic and explicit labels without reading or writing credential contents. */
public class OAuthLoginReservation(private val accountFiles: OAuthAccountFiles = OAuthAccountFiles()) {
    /** Plan a device-login account, lease its label when non-primary, hand the lease to the account,
     *  and release the lease if constructing the spec fails before handing off to [DeviceLoginFlow]. */
    public fun <T> withReservedAccount(
        kind: AuthKind.OAuth,
        authPath: Path,
        label: String?,
        releaseOp: String,
        buildSpec: ReservedSpecBuilder<T>,
    ): T {
        val planned = accountFiles.loginAccount(kind, authPath, label)
        val poolDir = accountFiles.poolDir(kind, authPath)
        val reservation = when {
            planned.primary -> null
            label == AUTO -> reserveOrdinal(kind, poolDir)
            else -> reserveLabel(poolDir, requireNotNull(planned.label))
        }
        val account = if (label == AUTO) {
            planned.withReservedLabel(requireNotNull(reservation).label)
        } else {
            planned
        }
        var handedOff = false
        try {
            reservation?.let(account::holdReservation)
            val spec = buildSpec(account)
            handedOff = true
            return spec
        } finally {
            if (!handedOff) {
                HandledFailures.recordResult(
                    Cancellables.runCatchingCleanup { reservation?.close() },
                    releaseOp,
                )
            }
        }
    }

    private fun reserveOrdinal(kind: AuthKind.OAuth, poolDir: Path): Lease {
        val locks = Files.createDirectories(poolDir.resolve(".login-locks"))
        val base = kind.wire.removeSuffix("-oauth")
        var ordinal = 2
        while (true) {
            val label = "$base-$ordinal"
            tryLease(locks.resolve("$label.lock"), poolDir, label, rejectOccupied = true)?.let { return it }
            ordinal += 1
        }
    }

    private fun reserveLabel(poolDir: Path, label: String): Lease {
        val locks = Files.createDirectories(poolDir.resolve(".login-locks"))
        return tryLease(locks.resolve("$label.lock"), poolDir, label, rejectOccupied = false)
            ?: throw OAuthAccountRefused("OAuth account label already has a login in progress")
    }

    private fun tryLease(lockFile: Path, poolDir: Path, label: String, rejectOccupied: Boolean): Lease? {
        val channel = FileChannel.open(
            lockFile,
            StandardOpenOption.CREATE,
            StandardOpenOption.WRITE,
            LinkOption.NOFOLLOW_LINKS,
        )
        var retained = false
        try {
            val lock = try {
                channel.tryLock()
            } catch (failure: OverlappingFileLockException) {
                HandledFailures.record("oauth.login_reservation.lock_held", failure)
                null
            } ?: return null
            if (rejectOccupied && occupied(poolDir, label)) return null
            retained = true
            return Lease(label, channel, lock)
        } finally {
            if (!retained) channel.close()
        }
    }

    private fun occupied(poolDir: Path, label: String): Boolean =
        Files.exists(poolDir.resolve("$label.json"), LinkOption.NOFOLLOW_LINKS) ||
            Files.exists(poolDir.resolve("$label-quota.json"), LinkOption.NOFOLLOW_LINKS)

    /** The lock file remains as a stable inode; close releases only the OS lock and channel. */
    internal class Lease(
        val label: String,
        private val channel: FileChannel,
        private val lock: FileLock,
    ) : AutoCloseable {
        private val closed = AtomicBoolean(false)

        override fun close() {
            if (!closed.compareAndSet(false, true)) return
            try {
                lock.release()
            } finally {
                channel.close()
            }
        }
    }
}
