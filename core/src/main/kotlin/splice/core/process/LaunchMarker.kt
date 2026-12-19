package splice.core.process

// NEW: the mark a splice launch leaves in its arguments on macOS. On Linux a session splice did
// not launch is told from a launch nothing recorded by its environment: SPLICE=1 is a splice launch. macOS hides the
// environment of a hardened binary that lacks the get-task-allow entitlement, but its arguments stay readable, so on
// macOS every launch hands Claude Code one more settings key in the --settings JSON; off macOS nothing is added.
/** The settings key that marks a splice launch, and the arguments that carry it. The arguments carry the --settings
 *  JSON, which names a secret header file: they are matched here and never logged. */
public object LaunchMarker {
    /** The settings key every splice launch on macOS carries, true. */
    public const val SPLICE_LAUNCH_KEY: String = "spliceLaunch"

    /** Whether this host's launches carry the mark: macOS only. */
    public val here: Boolean = System.getProperty("os.name").orEmpty().startsWith("Mac")

    /** Claude Code's flag that names a settings overlay: the one declaration, read back by a relaunch
     *  (LaunchRecipeArgs) to tell splice's own words from the person's. */
    public const val SETTINGS_FLAG: String = "--settings"

    /** The --settings arguments of a launch: [overlay], the JSON a wrapped launch passes (marked by its writer on
     *  macOS), or, for a launch with none, the mark alone on macOS and nothing elsewhere. */
    public fun settingsArgs(overlay: String?): List<String> = when {
        overlay != null -> listOf(SETTINGS_FLAG, overlay)
        here -> listOf(SETTINGS_FLAG, "{\"$SPLICE_LAUNCH_KEY\":true}")
        else -> emptyList()
    }
}
