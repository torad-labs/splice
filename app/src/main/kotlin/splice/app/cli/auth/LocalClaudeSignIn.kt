package splice.app.cli.auth

import kotlinx.coroutines.coroutineScope
import splice.app.auth.claude.ClaudeAccount
import splice.app.auth.claude.ClaudeAccountFolders
import splice.app.auth.claude.ClaudeAccountLanding
import splice.app.auth.claude.ClaudeCredentialProfiles
import splice.app.auth.claude.ClaudeHeldLogins
import splice.app.auth.claude.ClaudeIdentityRefresh
import splice.app.auth.claude.ClaudeLoginLocations
import splice.app.auth.claude.ClaudeNativeAuth
import splice.app.auth.claude.ClaudePendingAccount
import splice.app.auth.claude.ClaudeProfileCall
import splice.app.auth.claude.ClaudeProfileProbe
import splice.app.auth.claude.ClaudeRemovedOwnLogins
import splice.app.auth.claude.NativeAuthStart
import splice.app.auth.claude.NativeClaudeAuth
import splice.app.auth.claude.NativeClaudeAuthRun
import splice.app.auth.claude.NativeSignIn
import splice.client.wrap.WrapStateRead
import splice.client.wrap.WrappedHead
import splice.core.config.UserHome
import splice.core.topology.Topology
import splice.core.util.Cancellables
import splice.core.util.LogSink
import splice.core.util.SafeFailureText
import splice.storage.config.StatePaths
import splice.storage.io.SecureFile
import splice.upstream.codemode.ProcessDispatchers
import splice.upstream.credentials.AccountCredentialIdentitySource.CredentialPresence
import splice.usage.quota.ClientUserAgent
import java.io.IOException
import java.nio.file.Path

private const val LOCAL_MINTED_PREFIX = "account-"

// why: added accounts start at account-2 because the user's own Claude Code sign-in is the first login.
private const val LOCAL_FIRST_ACCOUNT_INDEX = 2

internal sealed class LocalSignInResult {
    data class SignedIn(val label: String) : LocalSignInResult()

    data class Failed(val reason: String) : LocalSignInResult()
}

internal fun interface LocalSignInDriver {
    suspend fun drive(run: NativeClaudeAuthRun): Boolean
}

internal fun interface LocalClaudeSignIn {
    /** Adds an account under [label], or a name minted for it when [label] is null. */
    suspend fun run(headKey: String, topology: Topology, driver: LocalSignInDriver, label: String?): LocalSignInResult
}

/** Runs native Claude sign-in locally when the daemon is unavailable and persists credentials into the real store. */
internal class DefaultLocalClaudeSignIn(
    private val homeOverride: Path? = null,
    private val stateOverride: Path? = null,
    private val wrapOverride: WrapStateRead? = null,
    private val start: NativeAuthStart = NativeAuthStart(ProcessBuilder::start),
    private val profileCall: ClaudeProfileCall? = null,
) : LocalClaudeSignIn {
    override suspend fun run(
        headKey: String,
        topology: Topology,
        driver: LocalSignInDriver,
        label: String?,
    ): LocalSignInResult =
        coroutineScope {
            val home = homeOverride ?: UserHome.dir()
            val paths = StatePaths(baseOverride = stateOverride, homeDir = home)
            val dispatcher = ProcessDispatchers().io()
            val log = LogSink { }
            val profiles = ClaudeCredentialProfiles(paths.stateDir, log)
            val probe = profileCall ?: ClaudeProfileProbe(ClientUserAgent { null }, log)
            val identities = ClaudeIdentityRefresh(this, dispatcher, profiles, probe, log)
            val held = heldLogins(home, paths, topology, profiles, log)
            val folders = ClaudeAccountFolders(paths.stateDir, profileRefresh = identities, held = held, log = log)
            val auth = NativeClaudeAuth(
                wrapOverride ?: WrappedHead(home),
                mapOf("HOME" to home.toString()),
                dispatcher,
                start,
            )
            execute(headKey, folders, auth, driver, label)
        }

    private suspend fun execute(
        headKey: String,
        folders: ClaudeAccountFolders,
        auth: NativeClaudeAuth,
        driver: LocalSignInDriver,
        asked: String?,
    ): LocalSignInResult {
        val label = asked ?: mintLabel(folders, headKey)
        val pending = Cancellables.runCatchingCancellable { folders.pending(headKey, label) }.getOrElse { why ->
            return LocalSignInResult.Failed(why.message ?: "that account label cannot be used")
        }
        return try {
            SecureFile.ownerOnlyDirectory(pending.directory)?.let { why ->
                return LocalSignInResult.Failed("could not secure pending sign-in directory ($why)")
            }
            val started = beginAuth(auth, pending)
            when (started) {
                is NativeSignIn.Refused -> LocalSignInResult.Failed(started.reason)
                is NativeSignIn.Running -> complete(folders, pending, started.run, driver)
            }
        } finally {
            folders.discard(pending.directory)
        }
    }

    private fun beginAuth(auth: NativeClaudeAuth, pending: ClaudePendingAccount): NativeSignIn = try {
        auth.begin(pending.directory)
    } catch (failure: IOException) {
        NativeSignIn.Refused("could not start Claude Code sign-in (${SafeFailureText.render(failure)})")
    }

    private suspend fun complete(
        folders: ClaudeAccountFolders,
        pending: ClaudePendingAccount,
        run: NativeClaudeAuthRun,
        driver: LocalSignInDriver,
    ): LocalSignInResult {
        val completed = driver.drive(run)
        if (!completed) {
            return LocalSignInResult.Failed("Claude Code's sign-in ended without signing in an account")
        }
        val landed = Cancellables.runCatchingCancellable {
            folders.verify(pending)
            folders.land(pending)
        }.getOrElse { failure ->
            return LocalSignInResult.Failed("could not save sign-in credentials (${SafeFailureText.render(failure)})")
        }
        return classifyLanding(landed)
    }

    private fun classifyLanding(landed: ClaudeAccountLanding): LocalSignInResult = when (landed) {
        is ClaudeAccountLanding.Added -> LocalSignInResult.SignedIn(landed.label)
        is ClaudeAccountLanding.AlreadyAdded -> LocalSignInResult.Failed(
            "that account is already on this command as '${landed.label}', so nothing was added",
        )
        is ClaudeAccountLanding.LabelTaken -> LocalSignInResult.Failed(
            "that sign-in was for another account than '${landed.label}' holds, " +
                "and a sign-in never replaces a login's account",
        )
        is ClaudeAccountLanding.Unreadable -> LocalSignInResult.Failed(landed.why)
    }

    private fun mintLabel(folders: ClaudeAccountFolders, headKey: String): String {
        val taken = folders.accounts(headKey).map(ClaudeAccount::label).toSet()
        var next = LOCAL_FIRST_ACCOUNT_INDEX
        while ("$LOCAL_MINTED_PREFIX$next" in taken) next++
        return "$LOCAL_MINTED_PREFIX$next"
    }

    private fun heldLogins(
        home: Path,
        paths: StatePaths,
        topology: Topology,
        profiles: ClaudeCredentialProfiles,
        log: LogSink,
    ): ClaudeHeldLogins {
        val places = ClaudeLoginLocations(home, paths).read(topology)
        return ClaudeHeldLogins { head, account ->
            places.firstOrNull { place ->
                place.target.head.key == head &&
                    !ClaudeRemovedOwnLogins(place.storeDir, log).removedAccount(account) &&
                    ClaudeNativeAuth(place.target.head.configDir, place.id, profiles, log).let { auth ->
                        val evidence = auth.credentialEvidence()
                        val sends = evidence.presence == CredentialPresence.PRESENT || evidence.renewable
                        sends && auth.credentialAccount() == account
                    }
            }?.id?.wire
        }
    }
}
