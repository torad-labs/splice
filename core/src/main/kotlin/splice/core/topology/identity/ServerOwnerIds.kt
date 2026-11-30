package splice.core.topology.identity

import splice.core.topology.PersonEmails

/** The IDs that own server keys, settings and usage. They are not necessarily email addresses. */
public object ServerOwnerIds {
    private val plain = Regex("[A-Za-z0-9](?:[A-Za-z0-9_-]{0,62}[A-Za-z0-9])?")

    /** Preserve email normalization. Plain IDs are 1–64 ASCII characters, lowercase, and never trimmed. */
    public fun read(text: String): String? =
        PersonEmails.read(text) ?: text.takeIf(plain::matches)?.lowercase()
}
