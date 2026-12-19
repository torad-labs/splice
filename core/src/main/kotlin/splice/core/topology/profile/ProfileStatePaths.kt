package splice.core.topology.profile

/** The file that marks a folder as one splice rebuilds for a profile. */
public const val PROFILE_MARK: String = ".splice-profile"

/** What an explicit source must name at both config validation and launch. */
public const val PROFILE_STATE_PATH_RULE: String =
    "must name an absolute file or start with ~/ and resolve outside profile, head and ~/.gemini folders"

/** Google's tools' own folder under the home. */
public const val GEMINI_FOLDER: String = ".gemini"
