package splice.server.keys

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonIgnoreUnknownKeys

/** The key's issuance ordinal, expiry, uses and retirement, with any scope fixed at its issuance. */
@OptIn(ExperimentalSerializationApi::class)
@JsonIgnoreUnknownKeys
@Serializable
public data class KeyLifecycle(
    @SerialName("created_at") val createdAt: Long,
    @SerialName("expires_at") val expiresAt: Long? = null,
    @SerialName("last_used_at") val lastUsedAt: Long? = null,
    @SerialName("revoked_at") val revokedAt: Long? = null,
    @SerialName("superseded_by") val supersededBy: String? = null,
    val generation: Long? = null,
    val service: ServiceGrant? = null,
)
