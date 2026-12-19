// NEW: credential-file identity/presence observation, split from AccountCredentialEligibility
// so that file stays out of HIGH (V4-21 neighbourhood denom).
package splice.upstream.credentials

import splice.core.util.Cancellables
import splice.core.util.HandledFailures
import splice.storage.auth.CredentialFileDigest
import splice.storage.auth.CredentialFileIdentity
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.attribute.FileTime

/** Reads persisted credential evidence without exposing credential material to account policy. */
public fun interface AccountCredentialIdentitySource {
    /** Null means the revision could not be observed; [credentialPresence] classifies why. */
    public fun credentialIdentity(): CredentialFileIdentity?

    /** Conservative evidence when no revision was observable. Existing implementations remain unknown. */
    public fun credentialPresence(): CredentialPresence = CredentialPresence.UNKNOWN

    /** The provider account the credential names now, steady across token refreshes, read without refresh, writes
     *  or provider requests; null where none is proved. A new sign-in in the same place changes it. */
    public fun credentialAccount(): String? = null

    /** One typed observation for account reconciliation. File-backed providers override this directly. */
    public fun credentialEvidence(): CredentialEvidence {
        val identity = credentialIdentity()
        val presence = if (identity == null) credentialPresence() else CredentialPresence.PRESENT
        return CredentialEvidence(identity, presence)
    }

    public enum class CredentialPresence {
        PRESENT,
        MISSING,
        UNKNOWN,
    }

    /** [renewable]: a MISSING credential its own command renews when it next runs, such as an expired native token
     *  beside its refresh token. It still cannot send, but nobody needs to sign in again, and a switch says so. */
    public data class CredentialEvidence(
        public val identity: CredentialFileIdentity?,
        public val presence: CredentialPresence,
        public val renewable: Boolean = false,
    ) {
        init {
            require(identity == null || presence == CredentialPresence.PRESENT) {
                "credential identity requires present evidence"
            }
            require(!renewable || presence == CredentialPresence.MISSING) { "only a missing credential renews" }
        }
    }

    /** Quietly reads one conservative credential-file observation for account reconciliation. */
    public object CredentialFileEvidenceReader {
        public fun read(path: Path): CredentialEvidence =
            Cancellables.runCatchingCancellable {
                val attributes = Files.readAttributes(path, "basic:isRegularFile,lastModifiedTime,size")
                if (attributes["isRegularFile"] != true) return@runCatchingCancellable unknown()
                val modifiedAt = (attributes.getValue("lastModifiedTime") as FileTime).toMillis()
                val size = attributes.getValue("size") as Long
                // V4-70: the content digest rides the SAME best-effort block as the stat, so a read
                // failure collapses to the null identity below exactly as a stat failure does —
                // unknown, never "unchanged". Metadata alone could not tell a same-length rewrite
                // from the file the latch was armed against. See CredentialFileIdentity's header.
                CredentialEvidence(
                    CredentialFileIdentity(modifiedAt, size, CredentialFileDigest.of(path)),
                    CredentialPresence.PRESENT,
                )
            }.getOrElse { failure -> CredentialEvidence(null, presence(path, failure)) }

        private fun presence(path: Path, failure: Throwable): CredentialPresence =
            if (failure is NoSuchFileException && entryMissing(path)) {
                CredentialPresence.MISSING
            } else {
                CredentialPresence.UNKNOWN
            }

        private fun entryMissing(path: Path): Boolean =
            Cancellables.runCatchingCancellable { Files.notExists(path, LinkOption.NOFOLLOW_LINKS) }
                .fold(
                    onSuccess = { it },
                    onFailure = { failure ->
                        HandledFailures.record("upstream.credentials.entry_missing", failure)
                        false
                    },
                )

        private fun unknown(): CredentialEvidence = CredentialEvidence(null, CredentialPresence.UNKNOWN)
    }
}
