package splice.desktop

/** Re-queries Desktop-only providers during an on-demand catalog refresh. */
public fun interface DesktopRosterRefresh {
    public suspend fun refresh()
}

/** The control port serves the current door and its original Desktop address. */
public const val DOOR_PATH: String = "/door"
public const val DESKTOP_PATH: String = "/desktop"
