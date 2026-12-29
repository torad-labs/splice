// NEW: V4-220 item 3 (2026-09-25) — `splice add` as the console runs it. The operator asked why the
// console was read only, and adding a backend is the first thing the CLI does that it could not.
//
// NOTHING HERE DECIDES DIFFERENTLY FROM THE CLI. The candidate is AddPrepare's, the checks are
// AddChecks.all and the write is AddWrite (the file re-read, then one rename): the console only spreads the one
// terminal session over several requests, so the operator can sign in between them. An open add holds its
// candidate in memory and writes nothing until
// its save; the save runs the checks again first, because a credential or an endpoint can change in the
// minutes a sign-in takes.
//
// THE SIGN-IN IS THE CONSOLE'S EXISTING SEAM (V4-132's LoginSessions, through AddSignIn), started with
// the candidate's provider and topology because the provider is in no file yet. An api-key profile signs
// in through the key store (PUT /api/keys/{ENV}, V4-220 item 1), and a client profile runs on the Claude
// accounts added on Accounts, so neither starts a flow here.
package splice.onboarding

import splice.accounts.signin.LoginState
import splice.accounts.signin.LoginStatus
import splice.core.terminal.TerminalOutput
import splice.core.topology.AuthKind
import splice.core.topology.AuthKindRegistry
import splice.core.util.Cancellables
import splice.core.util.EnvReader
import splice.core.util.HandledFailures
import splice.core.util.LruSizing
import splice.core.util.SafeFailureText
import splice.storage.config.KeyStore
import splice.storage.config.KeyStorePath
import splice.topology.TopologyLoader
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference

// why: an open add is one operator's form, held until its save or discard; 64 is far above any
// console in use at once, and the map is access-ordered, so the cap only evicts forms nobody touched.
private const val MAX_OPEN_ADDS = 64

/** One console add's immutable snapshot: the candidate is fixed, and what happened to the add since is
 *  replaced as one value so a view never reads a torn mix of a sign-in, its checks and its save. */
internal data class AddSessionState(
    val signInId: String? = null,
    val checks: List<AddCheck>? = null,
    val saved: AddSaved? = null,
    val closed: Boolean = false,
)

/** One console add in progress: the candidate, and what has happened to it since. */
// MUST be a plain class: it is the monitor its sign-in, checks, save and close synchronize on, and the LRU holds it by
// id. A data class would give structural equality over the candidate and state, so two forms for the
// same profile could compare equal.
internal class AddSession(val id: String, val profile: String, initialCandidate: AddCandidate) {
    @Volatile
    var candidate: AddCandidate = initialCandidate
        internal set

    private val state = AtomicReference(AddSessionState())

    /** The latest state, read as one immutable value. */
    val snapshot: AddSessionState get() = state.get()

    /** Records the sign-in flow [id], preserving any concurrent checks or save. */
    fun signIn(id: String): AddSessionState = state.updateAndGet { it.copy(signInId = id) }

    /** Records the latest check rows. */
    fun checked(rows: List<AddCheck>): AddSessionState = state.updateAndGet { it.copy(checks = rows) }

    /** Records the save that happened. */
    fun markSaved(value: AddSaved): AddSessionState = state.updateAndGet { it.copy(saved = value) }

    /** Records that the add was discarded: nothing starts or saves from it any more. */
    fun close(): AddSessionState = state.updateAndGet { it.copy(closed = true) }
}

/** A save that happened: the restart the daemon took on. */
internal data class AddSaved(val restart: AddRestartTaken)

internal sealed class AddOpened {
    data class Opened(val session: AddSession) : AddOpened()

    data class Refused(val refusal: AddRefusal, val conflict: Boolean) : AddOpened()

    data object UnknownProfile : AddOpened()
}

/** How the candidate's provider signs in. */
internal sealed class AddSignInOutcome {
    data class Started(val status: LoginStatus) : AddSignInOutcome()

    /** An api-key provider: its key goes into the key store under [env]. */
    data class ByKey(val env: String) : AddSignInOutcome()

    /** A client provider: it runs on the Claude accounts added on Accounts. */
    data object NoSignIn : AddSignInOutcome()

    /** A local runtime has no operator credential or sign-in flow. */
    data object NoKeyRequired : AddSignInOutcome()

    data object AlreadySaved : AddSignInOutcome()

    /** The add was discarded while this request waited its turn. */
    data object Closed : AddSignInOutcome()
}

internal sealed class AddSaveOutcome {
    data class Saved(val saved: AddSaved) : AddSaveOutcome()

    data class ChecksFailed(val checks: List<AddCheck>) : AddSaveOutcome()

    /** Nothing written: splice.toml changed or vanished since the add opened. */
    data class Stale(val refused: AddWritten.Refused) : AddSaveOutcome()

    data object AlreadySaved : AddSaveOutcome()

    /** The add was discarded while this request waited its turn: nothing written. */
    data object Closed : AddSaveOutcome()
}

/** [output] takes the lines the add's pieces print (an unreadable credential file, CredentialPresence). */
public class AddConsole(
    private val signIn: AddSignIn,
    private val env: EnvReader,
    private val output: TerminalOutput,
    localRows: LocalRuntimeRows = LocalRuntimeRows { _, _, _ -> LocalRowsAnswer() },
) {
    private val checks = AddChecks(output, localRows = localRows)

    // No terminal: every question takes its default, so a profile that ships no models refuses
    // ("no models: ...") instead of waiting on a prompt nobody sees.
    private val prepare = AddPrepare(output, checks, AddPrompter { _, default -> default })
    private val lock = Any()

    // Two forms open at once share one splice.toml and one temp name (AddWrite's is per process), so one
    // save's re-read and rename never interleave with another's: the second then sees the first's
    // tables and refuses as stale, never renaming over them.
    private val writes = Any()
    private val saver = Saver()

    // Access-ordered: its first entry is the add nobody has touched for longest.
    private val sessions = LinkedHashMap<String, AddSession>(LruSizing.INITIAL_CAPACITY, LruSizing.LOAD_FACTOR, true)

    internal fun profiles(): List<AddProfile> = AddProfiles().catalog()

    internal suspend fun open(args: AddArgs): AddOpened = when (val prepared = prepare.prepare(args, env)) {
        AddPrepared.UnknownProfile -> AddOpened.UnknownProfile
        is AddPrepared.Refused -> AddOpened.Refused(prepared.refusal, prepared.conflict)
        is AddPrepared.Ready -> {
            val session = AddSession(UUID.randomUUID().toString(), args.profile.orEmpty(), prepared.candidate)
            val evicted = synchronized(lock) {
                sessions[session.id] = session
                if (sessions.size > MAX_OPEN_ADDS) sessions.remove(sessions.keys.first()) else null
            }
            evicted?.let { close(it) }
            AddOpened.Opened(session)
        }
    }

    internal fun session(id: String): AddSession? = synchronized(lock) { sessions[id] }

    /** Closes the add [id]. A sign-in it still had open ends with it, so the provider's label and callback port are
     *  free for the next add. Until Nov 11, 2026 the flow ran on with nobody to read it. */
    internal suspend fun discard(id: String): Boolean {
        val closed = synchronized(lock) { sessions.remove(id) } ?: return false
        close(closed)
        return true
    }

    /** Waits for a sign-in that is just starting, so its flow is ended too. */
    private suspend fun close(s: AddSession) {
        synchronized(s) { s.close() }.signInId?.let { signIn.cancel(it) }
    }

    /** Ends the sign-in [s] still has open and leaves the add as it stands: its form stays, and Sign in starts a new
     *  one. Nothing happens when it has none. */
    internal suspend fun cancelSignIn(s: AddSession) {
        s.snapshot.signInId?.let { signIn.cancel(it) }
    }

    internal fun signInStatus(s: AddSession): LoginStatus? = s.snapshot.signInId?.let(signIn::poll)

    /** A second request while a flow runs answers that flow rather than starting another. */
    internal fun signIn(s: AddSession): AddSignInOutcome = synchronized(s) {
        val kind = s.candidate.provider.auth.kind
        when {
            s.snapshot.closed -> AddSignInOutcome.Closed
            s.snapshot.saved != null -> AddSignInOutcome.AlreadySaved
            kind == AuthKind.Client.wire -> AddSignInOutcome.NoSignIn
            kind == API_KEY && !s.candidate.resolved.provider.requiresKey -> AddSignInOutcome.NoKeyRequired
            !AuthKindRegistry.isOAuth(kind) -> AddSignInOutcome.ByKey(keyEnv(s))
            else -> AddSignInOutcome.Started(running(s) ?: started(s))
        }
    }

    /** The env var an api-key candidate reads its key from, as the gateway will. */
    internal fun keyEnv(s: AddSession): String = s.candidate.provider.auth.effectiveApiKeyEnv(s.candidate.key)

    /** One at a time with a save, which writes the candidate its own checks passed. */
    internal fun verify(s: AddSession, live: Boolean): List<AddCheck> = synchronized(s) {
        val fitted = checks.adoptUndeclaredWindows(s.candidate, AddProfiles(), env)
        s.candidate = fitted
        checks.all(fitted, live, env).also { rows -> s.checked(rows) }
    }

    /** The checks again, then the write and the restart, in the CLI's order. */
    internal fun save(s: AddSession, restart: AddDaemonRestart): AddSaveOutcome = synchronized(s) {
        if (s.snapshot.closed) return AddSaveOutcome.Closed
        if (s.snapshot.saved != null) return AddSaveOutcome.AlreadySaved
        val results = verify(s, live = false)
        if (results.any { !it.ok }) return AddSaveOutcome.ChecksFailed(results)
        val local = s.candidate.resolved.provider.authKind == API_KEY && !s.candidate.resolved.provider.requiresKey
        if (local) saver.withLocalPlaceholder(s, results, restart) else saver.finishSave(s, restart)
    }

    /** The write and its optional local-placeholder claim are one operation under AddConsole's
     *  existing session monitor; the nested collaborator keeps KeyStore ownership in one place. */
    private inner class Saver {
        fun finishSave(s: AddSession, restart: AddDaemonRestart): AddSaveOutcome =
            when (val written = synchronized(writes) { AddWrite().write(s.candidate.file) }) {
                is AddWritten.Refused -> AddSaveOutcome.Stale(written)
                AddWritten.Written -> {
                    val saved = AddSaved(restart.take())
                    s.markSaved(saved)
                    AddSaveOutcome.Saved(saved)
                }
            }

        /** Claim before the file can name it; a refused save removes only our own value. */
        fun withLocalPlaceholder(s: AddSession, checks: List<AddCheck>, restart: AddDaemonRestart): AddSaveOutcome {
            val store = KeyStore(KeyStorePath.defaultPath(env))
            val envVar = keyEnv(s)
            val planted = Cancellables.runCatchingCancellable {
                store.placeholders.writeIfAbsent(envVar, RUNTIME_KEY_PLACEHOLDER)
            }.getOrElse { failure ->
                val reason = SafeFailureText.render(failure)
                val failed = checks.map { row ->
                    if (row.name == "credential") {
                        row.copy(ok = false, detail = "could not store local placeholder: $reason")
                    } else {
                        row
                    }
                }
                s.checked(failed)
                return AddSaveOutcome.ChecksFailed(failed)
            }
            return try {
                finishSave(s, restart)
            } finally {
                if (planted && !landed(s)) {
                    Cancellables.runCatchingCancellable {
                        store.placeholders.unsetIfValue(envVar, RUNTIME_KEY_PLACEHOLDER)
                    }.onFailure {
                        output.line(
                            "  $envVar placeholder could not be taken back: ${SafeFailureText.render(it)}",
                        )
                    }
                }
            }
        }

        /** An unreadable file may already hold the new provider, so keep its placeholder. */
        private fun landed(s: AddSession): Boolean = Cancellables.runCatchingCancellable {
            s.candidate.key in TopologyLoader.read(s.candidate.file.path).providers
        }.fold(
            onSuccess = { it },
            onFailure = { failure ->
                HandledFailures.record("add_console.landed_check", failure)
                true
            },
        )
    }

    private fun running(s: AddSession): LoginStatus? =
        signInStatus(s)?.takeIf { it.state == LoginState.STARTING || it.state == LoginState.WAITING }

    private fun started(s: AddSession): LoginStatus {
        val c = s.candidate
        return signIn.start(c.key, c.provider, c.topology).also { started -> s.signIn(started.id) }
    }
}
