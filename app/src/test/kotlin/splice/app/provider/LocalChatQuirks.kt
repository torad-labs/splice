// The quirks a Chat provider is assembled with, for the tests that ask what being local changes.
package splice.app.provider

import splice.core.topology.AuthConfig
import splice.core.topology.Dialect
import splice.core.topology.ProviderConfig
import splice.core.topology.QuirksConfig
import splice.dialect.chat.ChatQuirks

internal fun chatQuirksOf(baseUrl: String, authKind: String, local: Boolean?, quirks: QuirksConfig): ChatQuirks =
    QuirksOverlay().chatQuirks(
        ProviderConfig(
            dialect = Dialect.OPENAI_CHAT,
            baseUrl = baseUrl,
            auth = AuthConfig(authKind),
            quirks = quirks,
            local = local,
        ),
        key = "head",
        label = "head",
    )
