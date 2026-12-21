package splice.core.model

/** Re-queries Desktop-only providers during an on-demand catalog refresh. */
public fun interface DesktopRosterRefresh {
    public suspend fun refresh()
}
