package splice.core.auth

// The longest name that fits the Accounts card, shared by ref and slot names.
private const val MAX_NAME_CHARS = 48

/** A person's display text is not a pool selector and must never become a path segment. */
public class AccountDisplayName {
    /** The ref store allows clearing a choice with empty text. Stored aliases must be nonblank. */
    public fun refusal(trimmed: String): String? = when {
        trimmed.length > MAX_NAME_CHARS -> "Too long"
        trimmed.any(Char::isISOControl) -> "Not a name"
        else -> null
    }

    /** Fixed-location metadata retains the existing refusal of path-like names. */
    public fun stored(value: String): String? = value.trim().takeIf {
        it.isNotEmpty() && refusal(it) == null && '/' !in it && '\\' !in it
    }
}
