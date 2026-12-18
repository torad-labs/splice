package splice.app.auth

import splice.accounts.signin.AccountMutation
import splice.accounts.signin.ConsoleAccounts
import splice.accounts.signin.HeadRestart
import splice.accounts.signin.LoginStart
import splice.accounts.signin.LoginStatus
import splice.core.topology.AuthKind
import splice.core.topology.AuthKindRegistry
import splice.core.topology.Topology
import splice.core.topology.gateway.BooksKeys
import splice.core.util.Cancellables
import splice.core.util.HandledFailures
import splice.oauth.OAuthAccountFiles
import splice.oauth.OAuthAccountRefused
import splice.oauth.OAuthPrimaryAccount
import splice.topology.TopologyLoader
import java.nio.file.Path

// why: the console and CLI use OAuthAccountFiles' reserved label for the primary credential file.
internal const val PRIMARY_LABEL = "primary"

/** The configured topology used to resolve a head's OAuth account files. */
internal fun interface ConsoleAccountsTopology {
    fun read(): Topology
}

/** Console account operations delegate long-running sign-in to [LoginSessions]. */
internal class ConsoleAccountsImpl(
    private val sessions: LoginSessions = LoginSessions(),
    private val files: OAuthAccountFiles = OAuthAccountFiles(),
    private val first: OAuthPrimaryAccount = OAuthPrimaryAccount(files),
    private val topologies: ConsoleAccountsTopology = ConsoleAccountsTopology {
        TopologyLoader.loadOrMaterialize(TopologyLoader.configPath())
    },
) : ConsoleAccounts {
    override suspend fun startLogin(headKey: String, label: String?, restart: HeadRestart): LoginStart {
        val attempt = loginTarget(headKey, label) ?: return LoginStart.UnknownHead
        val auth = attempt.provider.auth
        if (!AuthKindRegistry.isOAuth(auth.kind) && !auth.isCommand) {
            return LoginStart.UnsupportedAuthKind(auth.kind)
        }
        // A command sign-in leaves its key in the daemon's memory, so no head restarts for it.
        return LoginStart.Started(sessions.start(attempt, restart.takeUnless { auth.isCommand }))
    }

    override fun pollLogin(id: String): LoginStatus? = sessions.poll(id)

    override suspend fun cancelLogin(id: String): LoginStatus? = sessions.cancel(id)

    override fun openLogins(): List<LoginStatus> = sessions.open()

    override fun restartRead(id: String) = sessions.restartRead(id)

    override suspend fun removeAccount(headKey: String, label: String, restart: HeadRestart): AccountMutation {
        // The first account signs in with no label, so no label is the place a sign-in still open for it holds. Under
        // its reserved name the removal looked for a sign-in nobody starts, and the open one could file it again.
        sessions.withdraw(headKey, label.takeUnless { it == PRIMARY_LABEL })
        return removeFiled(headKey, label).also { rediscover(label, it, restart) }
    }

    /** A removed or renamed login must leave the running provider at once, not on the next daemon start: the running
     *  route re-reads its logins as they are on disk, the way a head starts again and finds its pool, or a provider
     *  follows its files (`ProviderAccountMembership`). A first login is read where it is, so it needs none, and a
     *  Claude head never answers Ok here: it follows its folders by itself. A route that does not come back is its
     *  own start's to report: the file is gone either way. */
    private suspend fun rediscover(label: String, answered: AccountMutation, restart: HeadRestart) {
        if (answered != AccountMutation.Ok || label == PRIMARY_LABEL) return
        HandledFailures.recordResult(
            Cancellables.runCatchingBestEffort { restart.restart() },
            "auth.console_accounts.rediscover_restart",
        )
    }

    private fun removeFiled(headKey: String, label: String): AccountMutation =
        onOAuthHead(headKey) { target ->
            val removed = if (label == PRIMARY_LABEL) {
                first.remove(target.kind, target.primaryFile)
            } else {
                files.remove(target.kind, target.primaryFile, label)
            }
            if (!removed) throw OAuthAccountRefused("no OAuth account labeled '$label'")
        }

    override suspend fun relabelAccount(
        headKey: String,
        label: String,
        newLabel: String,
        restart: HeadRestart,
    ): AccountMutation = onOAuthHead(headKey) { target ->
        if (label == PRIMARY_LABEL) {
            first.rename(target.kind, target.primaryFile, newLabel)
        } else {
            files.relabel(target.kind, target.primaryFile, label, newLabel)
        }
    }.also { rediscover(label, it, restart) }

    /** A configured head with another auth kind keeps its own refusal; it is not an unknown head. */
    private inline fun onOAuthHead(headKey: String, block: (OAuthTarget) -> Unit): AccountMutation {
        val provider = loginTarget(headKey)?.provider ?: return AccountMutation.UnknownHead
        val kind = AuthKindRegistry.from(provider.auth.kind) as? AuthKind.OAuth
            ?: return AccountMutation.UnsupportedAuthKind(provider.auth.kind)
        return mutate { block(OAuthTarget(kind, LoginFiles.oauthAuthPath(provider))) }
    }

    // inline: the two mutation sites share a refusal boundary without allocating a callback port.
    private inline fun mutate(block: () -> Unit): AccountMutation = try {
        block()
        AccountMutation.Ok
    } catch (e: OAuthAccountRefused) {
        AccountMutation.Refused(e.reason)
    }

    /** The provider [headKey] signs in to: a head's, or the one the gateway serves under that key with no head
     *  (control-acts-by-provider), whose logins are filed by its provider exactly as a head's are. */
    private fun loginTarget(headKey: String, label: String? = null): LoginAttempt? {
        val topology = topologies.read()
        val providerKey = topology.heads[headKey]?.provider ?: BooksKeys(topology).providerOf(headKey) ?: return null
        val provider = topology.providers[providerKey] ?: return null
        return LoginAttempt(providerKey, provider, label, headKey)
    }
}

/** Account mutations target the same file as sign-in. */
private data class OAuthTarget(val kind: AuthKind.OAuth, val primaryFile: Path)
