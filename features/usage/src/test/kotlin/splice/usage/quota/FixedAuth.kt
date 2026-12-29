package splice.usage.quota

import splice.core.auth.AuthDescription
import splice.core.auth.AuthProvider
import splice.core.auth.Credentials

/** A head's credential, or none at all. */
internal class FixedAuth(private val creds: Credentials?) : AuthProvider {
    override suspend fun credentials(): Credentials? = creds
    override suspend fun describe(): AuthDescription = AuthDescription(creds != null, "test")
}
