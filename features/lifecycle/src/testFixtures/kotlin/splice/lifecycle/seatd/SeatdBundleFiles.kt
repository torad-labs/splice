package splice.lifecycle.seatd

/** What a seatd release archive holds beside its program and its two license files. */
public object SeatdBundleFiles {
    public val links: List<String> = listOf(
        "seat",
        "seatd-pipe",
        "seatd-daemon",
        "seatd-holder",
        "seatd-attach",
        "seatd-send",
        "seatd-web",
        "seatd-workflows",
    )

    private val linuxFiles = listOf(
        "libseatd_screen.so",
        "seatd.service",
        "seatd-holder.service",
        "seatd-web.service",
        "seatd-agy-mirror.service",
        "seatd-workflows.service",
    )

    private val macFiles = listOf(
        "libseatd_screen.dylib",
        "ai.torad.seatd.plist",
        "ai.torad.seatd-holder.plist",
        "ai.torad.seatd-web.plist",
        "ai.torad.seatd-workflows.plist",
    )

    /** The screen library and the service files for Linux, or for a Mac. */
    public fun beside(linux: Boolean): List<String> = if (linux) linuxFiles else macFiles
}
