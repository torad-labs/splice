// NEW: a gateway joined by another of the owner's machines. What splice.toml carries for one: the name it goes by here
// and where it answers. `splice join` writes the table once the gateway accepts the key, and the key itself is kept in
// the owner-only file a server sign-in keeps its own in (ServerLogins), never here.
package splice.core.topology

import kotlinx.serialization.Serializable

/** `[join.<name>]`: a gateway this machine joined, by [url], its server alone (`http://devbox.lan:3443`). */
@Serializable
public data class JoinConfig(val url: String)
