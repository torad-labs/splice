// Added accounts' hold files were named `<head>-<label>`, which two logins, or a login and another head, could share.
// They are named `<head>%<label>` now (ProviderHoldFiles); this moves the files of an earlier splice over.
package splice.auth

import splice.auth.claude.ClaudeAccountPaths
import splice.core.auth.CLIENT_AUTH_KIND
import splice.core.topology.AuthKind
import splice.core.topology.AuthKindRegistry
import splice.core.topology.ProviderConfig
import splice.core.topology.Topology
import splice.core.util.Cancellables
import splice.core.util.HandledFailures
import splice.core.util.LogSink
import splice.oauth.OAuthAccountFiles
import splice.storage.config.StatePaths
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path

/** Moves each added account's hold to its own name, once, before any pool reads one. A name that two logins shared
 *  says nothing about which of them it holds, so it is dropped and their provider says so again; one that is also a
 *  head's own file stays that head's. */
public class ProviderHoldMigration(private val statePaths: StatePaths, private val log: LogSink) {
    private val claudePaths = ClaudeAccountPaths(statePaths.stateDir)

    private data class Login(val key: String, val label: String)

    public fun beforePools(topology: Topology) {
        // A head that is off is not removed, and its logins are not known here, so every file waits for it.
        if (topology.off.isNotEmpty()) return
        val keys = topology.heads.keys + topology.providers.keys
        logins(topology).groupBy { "${it.key}-${it.label}" }.filterKeys { it !in keys }.forEach { (stem, owners) ->
            listOf(HOLD_SUFFIX, LOGIN_HOLD_SUFFIX).forEach { suffix ->
                val old = statePaths.stateDir.resolve("$stem$suffix")
                HandledFailures.recordResult(
                    Cancellables.runCatchingCleanup { move(old, owners, suffix) },
                    "provider_hold.migrate",
                    log,
                )
            }
        }
    }

    private fun move(old: Path, owners: List<Login>, suffix: String) {
        if (!Files.exists(old, NOFOLLOW_LINKS)) return
        val target = owners.singleOrNull()
            ?.let { old.resolveSibling("${it.key}$HOLD_ACCOUNT_JOIN${it.label}$suffix") }
        if (target == null || Files.exists(target, NOFOLLOW_LINKS)) {
            Files.delete(old)
        } else {
            Files.move(old, target)
        }
    }

    private fun logins(topology: Topology): Set<Login> {
        val providers = topology.heads.map { (key, head) -> key to topology.providers[head.provider] } +
            topology.providers.toList()
        return providers.flatMapTo(LinkedHashSet()) { (key, provider) ->
            provider?.let(::labels).orEmpty().map { Login(key, it) }
        }
    }

    /** The labels of the logins splice holds for [provider]. A Claude login can serve under another head's key too, so
     *  every Claude key is asked about every Claude login. */
    private fun labels(provider: ProviderConfig): List<String> {
        val kind = AuthKindRegistry.from(provider.auth.kind)
        return when {
            provider.auth.kind == CLIENT_AUTH_KIND -> folders(claudePaths.root).flatMap(::folders)
                .map { it.fileName.toString() }.filter(claudePaths::label)
            kind is AuthKind.OAuth && provider.auth.loginFile != null ->
                OAuthAccountFiles().discover(kind, LoginFiles.oauthAuthPath(provider), LogSink { }).map { it.label }
            else -> emptyList()
        }
    }

    private fun folders(under: Path): List<Path> {
        if (!Files.isDirectory(under, NOFOLLOW_LINKS)) return emptyList()
        return Files.list(under).use { entries -> entries.filter { Files.isDirectory(it, NOFOLLOW_LINKS) }.toList() }
    }
}
