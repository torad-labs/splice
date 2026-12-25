// The oldest seatd splice works with, and what moving to it asks of a person. splice never starts, stops or restarts a
// seatd daemon, so it can only say what the person has to do: 0.3.0's daemon rewrites its database when it first
// starts, and an older one cannot open it afterwards.
package splice.lifecycle.seatd

import splice.lifecycle.release.ReleaseDirectories
import splice.lifecycle.upgrade.ReleaseOrder
import splice.storage.install.seatdPipeRepository

/** The first whose `seatd-pipe` takes `--agy`, which the Gemini launcher passes. */
public const val SEATD_OLDEST: String = "0.3.0"

/** Judges a seatd version against [SEATD_OLDEST]. */
public class SeatdOldest {
    /** seatd's own steps for backing its database up and restarting its daemon. */
    public val guide: String get() =
        "$seatdPipeRepository/blob/v$SEATD_OLDEST/docs/deployment.md" +
            "#upgrading-or-restarting-the-daemon-without-losing-seats"

    /** Whether [version] is a release before [SEATD_OLDEST]. */
    internal fun isBefore(version: String): Boolean =
        ReleaseDirectories.isVersion(version) && ReleaseOrder(version) < ReleaseOrder(SEATD_OLDEST)

    /** What to do after splice's copy went from [previous] to [version], or null when the database stays
     *  as it was. */
    internal fun moved(previous: String, version: String): String? {
        if (!isBefore(previous) || isBefore(version)) return null
        return "seatd $version changes its database so that $previous can no longer open it. If you run a seatd " +
            "daemon from splice's copy, back up its database, restart it on $version, then quit and reopen Claude " +
            "Desktop: $guide"
    }
}
