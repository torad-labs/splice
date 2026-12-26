package splice.auth.claude

import splice.core.auth.CLIENT_AUTH_KIND
import splice.core.topology.CLAUDE_COMMAND
import splice.core.topology.Dialect
import splice.core.topology.ProviderConfig
import splice.core.topology.Topology
import splice.core.util.LogSink
import splice.storage.io.SecureFile
import splice.topology.TopologyLoader
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path

private const val ACCOUNT_PROVIDER_FILE = ".splice-provider"

/**
 * Retiring a command leaves its head live and restorable. Remember its provider while declared. Move the
 * directory only on the first boot without that head, before probes and pools open any of its files.
 * All readers, refreshes and account mutations then use one directory, without copying credentials.
 */
public class ClaudeAccountMigration(state: Path, private val log: LogSink) {
    private val paths = ClaudeAccountPaths(state)

    public fun beforeDiscovery(topology: Topology) {
        if (Files.isSymbolicLink(paths.root)) return
        val providers = topology.providers.filterValues {
            it.auth.kind == CLIENT_AUTH_KIND && it.dialect == Dialect.ANTHROPIC_PASSTHROUGH && it.upstreams.isEmpty()
        }
        topology.heads.forEach { (head, config) ->
            providers[config.provider]?.let { remember(head, binding(config.provider, it)) }
        }
        // A head that is off is not removed, so its logins stay where they are.
        if (topology.off.isEmpty()) adoptRemoved(topology, providers)
    }

    /** Moves the logins of a head that is gone to the provider it ran on. */
    private fun adoptRemoved(topology: Topology, providers: Map<String, ProviderConfig>) {
        if (!Files.isDirectory(paths.root, NOFOLLOW_LINKS)) return
        val former = formerHeads(topology)
        val serving = topology.heads.values.map { it.provider }.toSet() + topology.heads.keys
        providers.filterKeys { paths.names(it) && it !in serving }.forEach { (name, provider) ->
            adopt(name, provider, former)
        }
    }

    private fun formerHeads(topology: Topology): List<String> {
        val active = topology.heads.keys + topology.providers.keys
        return Files.list(paths.root).use { dirs ->
            dirs.filter { Files.isDirectory(it, NOFOLLOW_LINKS) }.map { it.fileName.toString() }.toList()
        }.filter { paths.names(it) && it !in active }.filter(::hasAccounts)
    }

    // An unused head has a binding too. It must neither block nor stand in for a populated folder.
    private fun hasAccounts(head: String): Boolean = Files.list(paths.accounts(head)).use { entries ->
        entries.anyMatch { Files.isDirectory(it, NOFOLLOW_LINKS) && paths.label(it.fileName.toString()) }
    }

    // Bind the folder to both destinations that can receive a token. Store no URL or credential.
    private fun binding(name: String, provider: ProviderConfig): String {
        val route = listOf(name, provider.baseUrl, provider.rosterUrl).joinToString("\u0000")
        return TopologyLoader.sha256Hex(route.toByteArray())
    }

    private fun remember(head: String, owner: String) {
        if (!paths.names(head) || Files.isSymbolicLink(paths.accounts(head))) return
        val file = paths.accounts(head).resolve(ACCOUNT_PROVIDER_FILE)
        if (!Files.isRegularFile(file, NOFOLLOW_LINKS) || Files.readString(file) != owner) {
            SecureFile.writeAtomic0600(file, owner)
        }
    }

    private fun adopt(name: String, provider: ProviderConfig, former: List<String>) {
        val destination = paths.accounts(name)
        if (Files.exists(destination, NOFOLLOW_LINKS)) return
        val owner = binding(name, provider)
        val candidates = former.filter { head ->
            val file = paths.accounts(head).resolve(ACCOUNT_PROVIDER_FILE)
            when {
                Files.isRegularFile(file, NOFOLLOW_LINKS) -> Files.readString(file) == owner
                Files.exists(file, NOFOLLOW_LINKS) -> false
                else -> head == CLAUDE_COMMAND && legacy(name, provider)
            }
        }
        val source = candidates.singleOrNull() ?: return
        Files.move(paths.accounts(source), destination)
        log("[claude-accounts] moved managed accounts from removed head $source to provider $name\n")
    }

    // Before bindings were recorded only the original first-party route can be identified safely.
    private fun legacy(name: String, provider: ProviderConfig): Boolean {
        if (name != "anthropic" || provider.modelsUrl != null) return false
        return provider.baseUrl.trimEnd('/') == "https://api.anthropic.com"
    }
}
