// NEW: where the Claude head's one own login lives: Claude Code's own home.
package splice.auth.claude

import splice.accounts.claude.CLAUDE_LOGIN_HEAD
import splice.accounts.claude.ClaudeLoginPlaceId
import splice.client.ClaudeHead
import splice.client.ClaudeLoginTarget
import splice.core.config.UserHome
import splice.core.topology.AuthKind
import splice.core.topology.AuthKindRegistry
import splice.core.topology.Topology
import splice.storage.config.StatePaths
import java.nio.file.Path

/** Native files and splice's safe-copy store for one command. Paths are explicit so tests never read a live login. */
public data class ClaudeLoginLocation(
    public val id: ClaudeLoginPlaceId,
    public val target: ClaudeLoginTarget,
    public val storeDir: Path,
) {
    public val credentials: Path get() = target.head.configDir.resolve(".credentials.json")
}

/** Claude Code keeps its login in ~/.claude and its account record in the home-level ~/.claude.json. */
public class ClaudeLoginLocations(
    private val home: Path,
    private val paths: StatePaths,
) {
    public fun read(topology: Topology): List<ClaudeLoginLocation> {
        // A declared Claude head has its own login place. A gateway provider with no head that forwards the person's
        // Claude login (`[providers.claude] auth.kind = "client"`) reads the same native place.
        val forwardsNative = CLAUDE_LOGIN_HEAD in topology.heads ||
            topology.providers[CLAUDE_LOGIN_HEAD]?.auth?.kind?.let(AuthKindRegistry::from) == AuthKind.Client
        if (!forwardsNative) return emptyList()
        val own = ClaudeHead(CLAUDE_LOGIN_HEAD, home.resolve(UserHome.CLAUDE_DIR))
        return listOf(
            ClaudeLoginLocation(
                ClaudeLoginPlaceId.NATIVE,
                ClaudeLoginTarget(own, home.resolve(".claude.json")),
                paths.stateDir.resolve("claude-logins").resolve("native"),
            ),
        )
    }
}
