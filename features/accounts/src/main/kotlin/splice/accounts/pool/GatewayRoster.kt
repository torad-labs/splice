// The shared gateway's view of one provider, independent of which legacy heads (if any) use its credentials.
package splice.accounts.pool

import splice.core.auth.AuthDescription

public data class GatewayRoster(
    val provider: String,
    val pool: HeadAccountPoolView,
    val descriptions: Map<String, AuthDescription>,
    val singleLogin: Boolean,
)
