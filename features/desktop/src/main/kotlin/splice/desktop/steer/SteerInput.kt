package splice.desktop.steer

import java.security.MessageDigest

/** What a steering message must hold before splice hands it on, and the digest it is known by afterwards. */
internal class SteerInput(private val verifier: SignedSteerVerifier) {
    /** Why this message can't be taken from any sender, or null when it can. */
    public fun refused(target: String, id: String, text: String): SteerSubmission? = when {
        target.isBlank() -> SteerSubmission.InvalidInput("target is required")
        !verifier.isValidId(id) -> SteerSubmission.InvalidInput("id must match $STEER_ID_PATTERN")
        text.trim().isEmpty() -> SteerSubmission.InvalidInput("text is required")
        else -> null
    }

    /** The same for a message in the person's own name, which must also be signed. */
    public fun refusedSigned(target: String, id: String, text: String, signature: String): SteerSubmission? =
        refused(target, id, text) ?: when {
            signature.isBlank() -> SteerSubmission.InvalidInput("signature is required")
            !verifier.verify(target, id, text, signature) -> SteerSubmission.InvalidSignature
            else -> null
        }

    /** The existing mod echoes the attempt ID verbatim. Only the bridge uses the original public ID. */
    fun original(id: String, accepted: Map<String, AcceptedSteer>): String? {
        if (!id.startsWith(NATIVE_STEER_RECEIPT_PREFIX)) return id
        return accepted.values.singleOrNull { it.ticket == id }?.id
    }

    /** Splice keeps this in place of the text. */
    public fun digest(target: String, normalizedText: String): String {
        val bytes = "$target\u0000$normalizedText".toByteArray(Charsets.UTF_8)
        return MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
    }
}
