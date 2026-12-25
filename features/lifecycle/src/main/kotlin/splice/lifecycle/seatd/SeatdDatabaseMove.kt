// What a person has to do when seatd moves past 0.2.0. splice never starts, stops or restarts a seatd daemon, so it can
// only say so: 0.3.0's daemon rewrites its database when it first starts, and an older one cannot open it afterwards.
package splice.lifecycle.seatd

import splice.lifecycle.upgrade.ReleaseOrder
import splice.storage.install.seatdPipeRepository

private const val MOVED_IN = "0.3.0"

public class SeatdDatabaseMove {
    /** seatd's own steps for backing its database up and restarting its daemon. */
    public val guide: String get() =
        "$seatdPipeRepository/blob/v$MOVED_IN/docs/deployment.md" +
            "#upgrading-or-restarting-the-daemon-without-losing-seats"

    /** What to do after splice's copy went from [previous] to [version], or null when the database stays as it was.
     *  Every copy in splice's store is a release, so its version says which. */
    internal fun notice(previous: String, version: String): String? {
        if (!isBefore(previous) || isBefore(version)) return null
        return "seatd $version changes its database so that $previous can no longer open it. If you run a seatd " +
            "daemon from splice's copy, back up its database, restart it on $version, then quit and reopen Claude " +
            "Desktop: $guide"
    }

    private fun isBefore(version: String): Boolean = ReleaseOrder(version) < ReleaseOrder(MOVED_IN)
}
