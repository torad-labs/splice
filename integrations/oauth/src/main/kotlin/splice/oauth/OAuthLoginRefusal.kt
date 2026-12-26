package splice.oauth

/** What stopped a sign-in, for the surface that words it. */
public enum class OAuthLoginRefusal {
    /** The account or its label, by a rule of splice's: it fails the same way until what it names changes. */
    ACCOUNT,

    /** The credential did not reach disk, which fails again until the disk is fixed. */
    DISK,

    /** The sign-in came back as an account the command already holds, so nothing was added. */
    ALREADY_THERE,

    /** A callback, authorization or exchange did not complete; the person can try again. */
    NOT_COMPLETED,

    /** The connection to the provider failed. */
    NETWORK,
}
