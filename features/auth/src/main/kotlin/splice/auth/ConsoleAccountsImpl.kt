package splice.auth

import splice.accounts.signin.AccountMutation
import splice.accounts.signin.ConsoleAccounts
import splice.accounts.signin.HeadRestart
import splice.accounts.signin.LoginStart
import splice.accounts.signin.LoginStatus
import splice.core.topology.AccountLogin
import splice.core.topology.AuthKind
import splice.core.topology.AuthKindRegistry
import splice.core.topology.Topology
import splice.core.topology.gateway.BooksKeys
import splice.core.util.Cancellables
import splice.core.util.HandledFailures
import splice.oauth.OAuthAccountFiles
import splice.oauth.OAuthAccountRefused
import splice.oauth.OAuthPrimaryAccount
import java.nio.file.Path

// why: the console and CLI use OAuthAccountFiles' reserved label for the primary credential file.
public const val PRIMARY_LABEL: String = "primary"

/** The configured topology used to resolve a head's OAuth account files. */
public fun interface ConsoleAccountsTopology {
    public fun read(): Topology
}

/** Console account operations delegate long-running sign-in to [LoginSessions]. */
public class ConsoleAccountsImpl(
    private val sessions: LoginSessions = LoginSessions(),
    private val files: OAuthAccountFiles = OAuthAccountFiles(),
    private val first: OAuthPrimaryAccount = OAuthPrimaryAccount(files),
    private val topologies: ConsoleAccountsTopology,
) : ConsoleAccounts {
    override suspend fun startLogin(headKey: String, label: String?, restart: HeadRestart): LoginStart {
        val attempt = loginTarget(headKey, label) ?: return LoginStart.UnknownHead
        return start(attempt, restart)
    }

    override suspend fun addLogin(headKey: String, restart: HeadRestart): LoginStart {
        val attempt = loginTarget(headKey) ?: return LoginStart.UnknownHead
        val auth = attempt.provider.auth
        return when (auth.accountLogin) {
            AccountLogin.PRIMARY_AND_POOL -> {
                val label = first.labelForAdd(LoginFiles.oauthAuthPath(attempt.provider))
                start(attempt.copy(label = label), restart)
            }
            AccountLogin.OWNER_ALLOCATED, AccountLogin.SINGLE, null -> LoginStart.UnsupportedAuthKind(auth.kind)
        }
    }

    private fun start(attempt: LoginAttempt, restart: HeadRestart): LoginStart {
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

    override fun restartRead(id: String): Unit = sessions.restartRead(id)

    override suspend fun removeAccount(headKey: String, label: String, restart: HeadRestart): AccountMutation {
        return onOAuthHead(headKey) { target ->
            // A refused edit of a vendor-owned file must not cancel a sign-in to it.
            val removed = if (label == PRIMARY_LABEL) {
                if (!first.shared(target.kind, target.primaryFile)) sessions.withdraw(headKey, label)
                first.remove(target.kind, target.primaryFile)
            } else {
                sessions.withdraw(headKey, label)
                files.remove(target.kind, target.primaryFile, label)
            }
            if (!removed) throw OAuthAccountRefused("no OAuth account labeled '$label'")
        }.also { rediscover(label, it, restart) }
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

    override suspend fun nameAccount(
        headKey: String,
        label: String,
        name: String,
        restart: HeadRestart,
    ): AccountMutation = onOAuthHead(headKey) { target ->
        first.rename(target.kind, target.primaryFile, name, label)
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
        return try {
            block(OAuthTarget(kind, LoginFiles.oauthAuthPath(provider)))
            AccountMutation.Ok
        } catch (e: OAuthAccountRefused) {
            AccountMutation.Refused(e.reason)
        }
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
