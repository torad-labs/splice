package splice.head

import splice.core.auth.AuthDescription
import splice.core.auth.Credentials
import splice.core.auth.RefreshableAuthProvider

/** A login that always holds the same API key. */
internal class HeldKeyAuth(private val key: String = "held-secret") : RefreshableAuthProvider {
    override suspend fun credentials(): Credentials = Credentials.ApiKey(key, "x-api-key", "")
    override suspend fun refresh(): Credentials = credentials()
    override suspend fun describe(): AuthDescription = AuthDescription(true, "fake")
}
