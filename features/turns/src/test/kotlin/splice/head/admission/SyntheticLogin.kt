package splice.head.admission

import splice.core.auth.AuthDescription
import splice.core.auth.CredentialKey
import splice.core.auth.Credentials
import splice.core.auth.RefreshableAuthProvider

/** A synthetic subscription login: its own bearer, answered in Anthropic's unified plan family, which the head's own
 *  reader reads (AnthropicReplies, since failure-handling slice 3). */
internal class SyntheticLogin(private val token: String) : RefreshableAuthProvider {
    override suspend fun credentials(): Credentials = Credentials.Bearer(token)
    override suspend fun refresh(): Credentials = credentials()
    override suspend fun describe(): AuthDescription = AuthDescription(true, "synthetic")

    // As a native login does: the key of the credential its file holds, read without a refresh.
    override fun observedCredentialKey(): String? = CredentialKey.fromCredentials(Credentials.Bearer(token))
}
