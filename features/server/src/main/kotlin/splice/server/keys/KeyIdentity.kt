package splice.server.keys

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonIgnoreUnknownKeys
import splice.server.profile.OPERATOR_SOURCE
/** Immutable identity and issuance labels; the hash is kept on disk and never exposed in the key API. */
@OptIn(ExperimentalSerializationApi::class)
@JsonIgnoreUnknownKeys
@Serializable
public data class KeyIdentity(
    val prefix: String,
    val hash: String,
    val person: String,
    val name: String? = null,
    val source: String = OPERATOR_SOURCE,
    val device: String? = null,
)
