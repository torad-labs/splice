// NEW: a head over a runtime on this machine, as the probe tests declare one in a topology.
package splice.app.probe

import splice.core.topology.AuthConfig
import splice.core.topology.ClaudeWrapperConfig
import splice.core.topology.Dialect
import splice.core.topology.HeadConfig
import splice.core.topology.ProviderConfig

/** A provider served by a chat runtime on loopback [port]. */
internal fun localRuntime(port: Int): ProviderConfig = ProviderConfig(
    dialect = Dialect.OPENAI_CHAT,
    baseUrl = "http://127.0.0.1:$port/v1",
    auth = AuthConfig(kind = "api-key", env = "TEST_LOCAL_KEY"),
)

/** The head that serves [provider] on [port]. */
internal fun localRuntimeHead(provider: String, port: Int): HeadConfig = HeadConfig(
    provider = provider,
    port = port,
    discoveryPrefix = "$provider--",
    pinnedModel = "m",
    claude = ClaudeWrapperConfig(command = "claude-$provider"),
)
