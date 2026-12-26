package splice.daemonclient

/** Restarts the daemon onto the splice.toml on disk, the plain way (`splice restart`); false when it did not come back. */
public fun interface DaemonRestart {
    public operator fun invoke(): Boolean
}
