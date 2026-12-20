// NEW: kimi-oauth auth.json — flat access_token / refresh_token, expires_at in seconds.
package splice.provider.kimi

import kotlinx.serialization.json.JsonObject
import splice.core.auth.CredentialExpiry
import splice.core.topology.AuthKind
import splice.core.util.JsonScalars
import splice.upstream.credentials.CredentialShape
import splice.upstream.credentials.CredentialShapeProvider
import splice.upstream.credentials.CredentialTokens

internal class KimiCredentialShape : CredentialShape, CredentialShapeProvider {
    override val kind: String = AuthKind.KimiOAuth.wire

    override fun shape(): CredentialShape = this

    override fun material(root: JsonObject): CredentialTokens = CredentialTokens(
        access = JsonScalars.str(root, "access_token"),
        refresh = JsonScalars.str(root, "refresh_token"),
        expiresAtMs = JsonScalars.long(root, "expires_at")?.let(CredentialExpiry::epochSecondsToMs),
    )
}
