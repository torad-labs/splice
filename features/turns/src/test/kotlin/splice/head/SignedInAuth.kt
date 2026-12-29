package splice.head

import splice.core.auth.AuthDescription
import splice.core.auth.Credentials
import splice.core.auth.RefreshableAuthProvider

/** One login that is always signed in with the same bearer, which a refresh leaves as it was. */
internal class SignedInAuth(private val token: String = "tok-test") : RefreshableAuthProvider {
    override suspend fun credentials(): Credentials = Credentials.Bearer(token, "acct-test")
    override suspend fun refresh(): Credentials = credentials()
    override suspend fun describe(): AuthDescription = AuthDescription(true, "fake")
}
