// One native login owner for Claude Code, its model probes and the account store.
package splice.auth.claude

import splice.accounts.claude.CLAUDE_LOGIN_HEAD
import splice.accounts.claude.ClaudeLoginPlaceId
import splice.client.ClaudeHead
import splice.client.ClaudeLoginTarget
import splice.core.topology.AuthConfig
import splice.core.topology.AuthKind
import splice.core.topology.Dialect
import splice.core.topology.Topology
import splice.core.topology.gateway.BooksKeys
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
    private val paths: StatePaths,
    private val anthropicApi: String = "https://api.anthropic.com",
) {
    public fun read(topology: Topology): List<ClaudeLoginLocation> {
        val owner = owner(topology) ?: return emptyList()
        val own = ClaudeHead(owner, paths.claudeDir)
        return listOf(
            ClaudeLoginLocation(
                ClaudeLoginPlaceId.NATIVE,
                ClaudeLoginTarget(own, paths.homeDir.resolve(".claude.json")),
                paths.stateDir.resolve("claude-logins").resolve("native"),
            ),
        )
    }

    /** A declared owner reserves its name even when it is off or points elsewhere. Without one, only an
     *  unambiguous client provider can claim the place. Never attach it to another head's account directory. */
    private fun owner(topology: Topology): String? {
        val head = topology.heads[CLAUDE_LOGIN_HEAD]
        if (head != null) return CLAUDE_LOGIN_HEAD.takeIf { accepts(topology, head.provider) }
        if (topology.switchedOff("heads.$CLAUDE_LOGIN_HEAD") != null) return null
        val provider = when {
            topology.declaresProvider(CLAUDE_LOGIN_HEAD) -> CLAUDE_LOGIN_HEAD
            topology.resolveHeadKeys(CLAUDE_LOGIN_HEAD).isNotEmpty() -> null
            else -> topology.providers.filterValues { it.auth.kind == AuthKind.Client.wire }.keys.singleOrNull()
        } ?: return null
        return provider.takeIf { BooksKeys(topology).forProvider(it) == it && accepts(topology, it) }
    }

    /** Forwarding a caller's headers does not authorize sending Claude Code's stored login to a proxy. Both
     *  destinations must be Anthropic's own, with no pool of alternative upstreams. */
    private fun accepts(topology: Topology, key: String): Boolean {
        val provider = topology.providers[key] ?: return false
        val direct = provider.upstreams.isEmpty() && key !in topology.server.upstreams
        val client = provider.auth == AuthConfig(AuthKind.Client.wire) &&
            provider.dialect == Dialect.ANTHROPIC_PASSTHROUGH
        val firstParty = provider.baseUrl.trimEnd('/') == anthropicApi &&
            provider.rosterUrl == "$anthropicApi/v1/models"
        return direct && client && firstParty
    }
}
