// NEW: detect-then-preselect facts for splice setup (cli-wizard CW-6).
package splice.app.cli.setup

import splice.app.auth.claude.ClaudeLoginFactsReader
import splice.app.capability.Capabilities
import splice.app.capability.CapabilityLook
import splice.app.cli.AdminSupport
import splice.configuration.add.DaemonUpProbe
import splice.core.config.UserHome
import splice.core.topology.AuthKind
import splice.core.topology.AuthKindRegistry
import splice.core.util.Cancellables
import splice.core.util.EnvReader
import splice.core.util.HandledFailures
import java.nio.file.Path

/** Presence of a credential file: exists and non-empty. Never reads a byte of the file. */
internal fun interface CredentialPresenceProbe {
    operator fun invoke(path: String): Boolean
}

/** Effective control port. Production wires [AdminSupport.controlPort] so topology, state and env layer. */
internal fun interface ControlPortResolver {
    operator fun invoke(env: EnvReader): Int
}

/** The optional programs splice works beside, read once (CapabilityLook): Claude Desktop and its mode, agy, codex,
 *  and Claude Code's managed settings for the Code tab. */
internal fun interface CapabilityProbe {
    operator fun invoke(env: EnvReader): Capabilities?
}

/** Whether Claude Code holds a readable, unexpired Claude login in [configDir] (`~/.claude`). Never logs or copies it. */
internal fun interface ClaudeCodeLoginProbe {
    operator fun invoke(configDir: Path): Boolean
}

/** [capabilities] is null where nothing read them (a test's facts). [claudeCodeLogin] is true when Claude Code's own
 *  credential file holds a live login splice can read without renewing or copying it. */
internal data class SetupFacts(
    val spliceOwned: Set<String>,
    val vendorCli: Set<String>,
    val openRouterKey: Boolean,
    val daemonUp: Boolean,
    val capabilities: Capabilities? = null,
    val claudeCodeLogin: Boolean = false,
)

internal class SetupDetection(
    private val env: EnvReader,
    private val credentials: CredentialPresenceProbe,
    private val daemon: DaemonUpProbe,
    private val controlPort: ControlPortResolver = ControlPortResolver { AdminSupport.controlPort(it) },
    private val look: CapabilityProbe = CapabilityProbe {
        Cancellables.runCatchingBestEffort { CapabilityLook(it).read() }
            .onFailure { failure -> HandledFailures.record("setup.detection.capability_look", failure) }
            .getOrNull()
    },
    private val claudeCode: ClaudeCodeLoginProbe = ClaudeCodeLoginProbe { configDir ->
        ClaudeLoginFactsReader().lease(configDir)?.alive(System.currentTimeMillis()) == true
    },
) {
    fun detect(): SetupFacts {
        val owned = presentOwned()
        val vendor = presentVendor()
        val openRouter = !env(OPENROUTER_KEY).isNullOrBlank()
        val daemonUp = daemon(controlPort(env))
        val claudeCodeLogin = claudeCode(UserHome.dir(env).resolve(UserHome.CLAUDE_DIR))
        return SetupFacts(owned, vendor, openRouter, daemonUp, look(env), claudeCodeLogin)
    }

    private fun presentOwned(): Set<String> =
        AuthKindRegistry.knownKinds().mapNotNull { kind ->
            kind.defaultAuthFile?.let { path -> kind.wire.takeIf { credentials(path) } }
        }.toSet()

    private fun presentVendor(): Set<String> =
        AuthKindRegistry.knownKinds().mapNotNull { kind ->
            val oauth = kind as? AuthKind.OAuth ?: return@mapNotNull null
            oauth.wire.takeIf { credentials(oauth.nativeAppFile) }
        }.toSet()
}

private const val OPENROUTER_KEY = "OPENROUTER_API_KEY"
