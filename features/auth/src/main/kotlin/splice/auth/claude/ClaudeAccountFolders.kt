// The Claude half of failover within one provider (each provider gets a head, each head can have multiple
// subscriptions; heads are templates and the console probes each account's usage). A Claude head's
// first login is the caller's own Claude Code sign-in, which splice forwards and never holds. Every account added
// beyond it lives HERE: one splice-owned folder per label under its head, in
// Claude Code's own file format, written by Claude Code's own `auth login` with CLAUDE_CONFIG_DIR pointed at it.
//
// WHY A FOLDER AND NOT `claude setup-token`: a setup-token is scoped user:inference, and the usage endpoint the
// console reads needs user:profile — Anthropic answers a setup-token there with 403 "OAuth token does not meet scope
// requirement user:profile" (anthropics/claude-code#81015). A full login carries both scopes.
//
// WHY SPLICE MAY REFRESH THESE AND NOT THE CALLER'S: Claude Code's refresh tokens are single-use and rotate, so two
// users of one credential revoke each other — that is what took a login down on 2026-09-25 (V4-237, V4-250). Splice
// is the ONLY user of these folders, so it is the only refresher. The caller's own sign-in keeps its own client, and
// splice never writes or refreshes it.
//
// A sign-in runs in a PENDING folder and lands only once its account is read and proven new to this head's pool, so
// one sign-in can never write another account's folder, and adding an account never replaces a login.
package splice.auth.claude

import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import splice.accounts.OWN_SIGN_IN_LABEL
import splice.accounts.claude.ClaudeAccountIdentity
import splice.core.auth.AccountDisplayName
import splice.core.mcp.CLAUDE_JSON_FILE
import splice.core.util.Cancellables
import splice.core.util.HandledFailures
import splice.core.util.LogSafe
import splice.core.util.LogSink
import splice.core.util.WallClock
import splice.storage.io.SecureFile
import splice.upstream.credentials.AccountLabelPolicy
import splice.upstream.credentials.CredentialLock
import splice.upstream.credentials.CredentialRefresh
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap

// why: splice's own record beside the two Claude Code files — when this account was added, which is the pool's
// default order. Claude Code neither writes nor reads it, and a re-sign-in keeps the original time.
private const val RECORD_FILE = ".splice-account.json"

// why: a head key names a path segment, so it must carry no separator and no
// leading dot. This is NOT the account-label rule: a label is the pool's, [AccountLabelPolicy.isSafe], so a folder
// that lands is always a member the pool can build (a capital letter here once landed a folder the pool threw on).
private val HEAD_NAME = Regex("[A-Za-z0-9][A-Za-z0-9_-]{0,63}")

// why: splice's own root for these folders, one subdirectory per head, so a head reads only its own accounts.
private const val ACCOUNTS_DIR = "claude-accounts"

// why: a landing folder sits under a sibling root, so a half-finished sign-in is never read as an account and the
// real folder is written only after the account is proven.
private const val PENDING_DIR = "claude-accounts-pending"

// why: what joins a sign-in's label and its attempt in the name of its pending folder. No label holds one.
private const val ATTEMPT_JOIN = "%"

// why: a sign-in lasts minutes, so a pending folder a day old was left by a splice that stopped during one. A younger
// one can belong to a sign-in still running, here or in a terminal.
private const val ABANDONED_AFTER_SECONDS = 24L * 60L * 60L

// why: the lock one head's sign-ins take, in turn, to look for their account and file it.
private const val MEMBERSHIP_FILE = ".membership"

// why: what a sign-in says when its label's folder, or its command's, is a link to somewhere splice does not own.
private const val FOLDER_IS_A_LINK =
    "that login's folder is a link, and splice writes a login only in a folder of its own. Sign in under another label"

// why: the pool's name for one of Claude Code's own logins starts with it; an added account's label never does.
private const val NATIVE_PREFIX = "native:"

// why: what a sign-in says when Claude Code finished it and Anthropic did not say whose account it is.
private const val SIGN_IN_ACCOUNT_UNCONFIRMED =
    "Anthropic did not answer when splice asked whose account this is, so it was not added. Sign in again in a minute"

/** Where an added account's files live, and what a head or a label may be called. One place, because
 *  every read and every write below goes through it: a name that does not pass [names] or [label] never reaches the
 *  filesystem. */
internal class ClaudeAccountPaths(private val stateDir: Path) {
    /** True when [name] can be a head: letters, digits, `-` or `_`, no separator, no leading dot. */
    public fun names(name: String): Boolean = HEAD_NAME.matches(name)

    /** True when [label] can name an account folder: the pool's own rule, nothing of its own. */
    public fun label(label: String): Boolean = AccountLabelPolicy.isSafe(label)

    /** [head]'s own accounts root. Every label it holds is a directory directly under this. */
    public fun accounts(head: String): Path = root.resolve(head)

    public val root: Path = stateDir.resolve(ACCOUNTS_DIR)

    /** [label]'s own folder on [head]. */
    public fun account(head: String, label: String): Path = accounts(head).resolve(label)

    /** Where [head]'s sign-ins run before they are proven: a sibling root, never read as an account. */
    public fun pending(head: String): Path = stateDir.resolve(PENDING_DIR).resolve(head)

    /** True when [label]'s folder on [head], or [head]'s own, is a link: what it leads to is not splice's. */
    public fun linked(head: String, label: String): Boolean =
        Files.isSymbolicLink(accounts(head)) || Files.isSymbolicLink(account(head, label))
}

/** One added account: its [label], the identity Claude Code recorded, when it was added, and the folder splice owns
 *  for it. Never its token — [ClaudeAccountFolders.token] is the one reader, at send and probe time.
 *
 *  A folder splice cannot read is STILL one of these: somebody added that account and its label is on the pool, so
 *  it keeps its row with no [identity] and a [refusal] in words (V4-410). Dropping it, or hanging its sentence on
 *  another account's row, is how a login disappears from Accounts or blames the wrong card. */
public data class ClaudeAccount(
    public val label: String,
    public val identity: ClaudeAccountIdentity?,
    public val addedAtEpochMillis: Long,
    public val directory: Path,
    public val refusal: String? = null,
    public val displayName: String = label,
) {
    public val credentials: Path get() = directory.resolve(CREDENTIALS_JSON)
}

/** A sign-in in flight: Claude Code writes [directory], then [ClaudeAccountFolders.land] decides. */
public data class ClaudePendingAccount(public val head: String, public val label: String, public val directory: Path)

/** What [ClaudeAccountFolders.remove] found when asked to take an account off a head. The facts only: the sentence
 *  a person reads belongs to the surface that asked, because the console and the CLI word it differently. */
internal sealed class ClaudeAccountRemoval {
    /** The folder is gone, so that credential cannot be read again even before the head restarts. */
    data object Removed : ClaudeAccountRemoval()

    /** This head has no added account under that label, including a label no folder could ever carry. */
    data object NotFound : ClaudeAccountRemoval()

    /** The label names the caller's own Claude Code sign-in, which splice forwards and has never held, so there is
     *  nothing here to delete. Removing it would mean deleting the person's real Claude Code login. */
    data object OwnSignIn : ClaudeAccountRemoval()

    /** The folder is still on disk. Its credential may already be gone, which [ClaudeAccountFolders.accounts]
     *  reports as a label that needs signing in again. */
    data object Failed : ClaudeAccountRemoval()
}

/** Which of a head's own Claude Code logins holds an account now, beside the accounts added here: the label its card
 *  answers to, or null. Only a login that can still send for that account, or that its command renews on its next run,
 *  holds it; one that is signed out holds nothing a turn can use, so signing that account in adds it. */
public fun interface ClaudeHeldLogins {
    public suspend fun label(head: String, account: String): String?
}

/** What [ClaudeAccountFolders.land] did with a finished sign-in. */
public sealed class ClaudeAccountLanding {
    /** The account is this head's now, under [label]. */
    public data class Added(
        public val label: String,
        public val membershipPublished: Boolean = false,
    ) : ClaudeAccountLanding()

    /** This head already holds that account, under [label]: an added account, or one of its own logins
     *  ([ClaudeHeldLogins]). Nothing was written. */
    public data class AlreadyAdded(public val label: String) : ClaudeAccountLanding()

    /** [label] already holds another readable account on this head; nothing was written over it. */
    public data class LabelTaken(public val label: String) : ClaudeAccountLanding()

    /** The sign-in left no readable account, so there is no identity to file it under. */
    public data class Unreadable(public val why: String) : ClaudeAccountLanding()
}

public class ClaudeAccountFolders(
    stateDir: Path,
    private val now: WallClock = WallClock(System::currentTimeMillis),
    private val profileRefresh: ClaudeIdentityRefresh? = null,
    private val changes: ClaudePoolChanges? = null,
    private val log: LogSink = LogSink { },
    private val held: ClaudeHeldLogins = ClaudeHeldLogins { _, _ -> null },
) {
    private val facts = ClaudeLoginFactsReader(
        ClaudeCredentialProfiles(stateDir, LogSink { }),
        profileRefresh,
    )
    private val paths = ClaudeAccountPaths(stateDir)

    // why: [read] runs on every membership refresh, so a folder the pool cannot take is named once, not every time.
    private val skippedLabels = ConcurrentHashMap.newKeySet<String>()

    /** Every account of [head], oldest first: the order they were added, which is the pool's default. A label whose
     *  folder splice cannot read is here too, carrying its own refusal and no identity, and sorts last. */
    public fun accounts(head: String): List<ClaudeAccount> = read(head)
        .map { (label, account) -> account ?: refused(label, head) }
        .sortedWith(compareBy(ClaudeAccount::addedAtEpochMillis, ClaudeAccount::label))

    /** The row a label keeps when its folder is not a readable login. It sorts last because its own `added_at` is
     *  unreadable with everything else in the folder, and a working login is the one a turn should reach first. */
    private fun refused(label: String, head: String): ClaudeAccount = ClaudeAccount(
        label = label,
        identity = null,
        addedAtEpochMillis = Long.MAX_VALUE,
        directory = paths.account(head, label),
        refusal = "this sign-in is unreadable; sign in again",
    )

    /** [label]'s current access token, read at send or probe time, or null when nothing is filed under it. */
    public fun token(head: String, label: String): String? = folder(head, label)?.let(facts::token)

    /** Where [label]'s own folder on [head] is or would be; null for a name no folder can carry, and for a link. */
    private fun folder(head: String, label: String): Path? {
        if (!paths.label(label) || !paths.names(head)) return null
        return if (paths.linked(head, label)) null else paths.account(head, label)
    }

    /** True when something already sits where [label]'s folder on [head] goes, readable as a login or not. */
    internal fun occupied(head: String, label: String): Boolean =
        Files.exists(paths.account(head, label), NOFOLLOW_LINKS)

    /** Where Claude Code should write a sign-in for [label] on [head]: a new, empty, owner-only folder no other
     *  sign-in has had, so a sign-in never files a credential it did not write. This reads nothing of any added
     *  account's folder, so a sign-in in flight cannot damage an account already added. What a daemon stopped
     *  mid-sign-in left for this label goes too. */
    public fun pending(head: String, label: String): ClaudePendingAccount {
        require(paths.label(label)) {
            "'$label' is not a valid account label (lowercase letters, digits, '.', '-' or '_', up to 48, " +
                "starting with a letter or digit)"
        }
        require(label != OWN_SIGN_IN_LABEL) { "'$label' names your own Claude Code sign-in; choose another label" }
        require(paths.names(head)) { "'$head' is not a valid command name" }
        val under = Files.createDirectories(paths.pending(head))
        val fresh = Files.createTempDirectory(under, "$label$ATTEMPT_JOIN")
        HandledFailures.recordResult(
            Cancellables.runCatchingBestEffort { abandoned(label, fresh).forEach(::discard) },
            "auth.claude_account_folders.abandoned",
            log,
        )
        return ClaudePendingAccount(head, label, fresh)
    }

    /** The pending folders of [label] beside [fresh] that no sign-in still uses. Until Dec 29, 2026 every sign-in of a
     *  label shared one folder with the label's own name. */
    private fun abandoned(label: String, fresh: Path): List<Path> {
        val before = Files.getLastModifiedTime(fresh).toInstant().minusSeconds(ABANDONED_AFTER_SECONDS)
        return Files.list(fresh.parent).use { entries ->
            entries.filter { it.fileName.toString().substringBefore(ATTEMPT_JOIN) == label }
                .filter { Files.getLastModifiedTime(it, NOFOLLOW_LINKS).toInstant().isBefore(before) }
                .toList()
        }
    }

    /** Proves a completed native sign-in with that pending folder's own captured credential. */
    public suspend fun verify(pending: ClaudePendingAccount): Unit = facts.prove(pending.directory)

    /** Files a finished sign-in as [ClaudePendingAccount.label], or refuses it. The pending folder is gone either
     *  way; only this label's own folder is ever written, and only once the account is proven new to this head. */
    public suspend fun land(pending: ClaudePendingAccount): ClaudeAccountLanding = try {
        val identity = facts.identity(pending.directory)
        when {
            identity == null && facts.unanswered(pending.directory) ->
                ClaudeAccountLanding.Unreadable(SIGN_IN_ACCOUNT_UNCONFIRMED)
            identity == null -> ClaudeAccountLanding.Unreadable("the sign-in recorded no account")
            facts.token(pending.directory) == null ->
                ClaudeAccountLanding.Unreadable("the sign-in recorded no credential")
            else -> file(pending, identity)
        }
    } finally {
        discard(pending.directory)
    }

    /** Takes [label] off [head]: only that label's own folder is deleted, and only when it is one this store owns.
     *  The caller's own sign-in is refused BY NAME rather than treated as a missing account, because that one is the
     *  person's real Claude Code login and splice has never held it. */
    internal suspend fun remove(head: String, label: String): ClaudeAccountRemoval {
        if (label == OWN_SIGN_IN_LABEL) return ClaudeAccountRemoval.OwnSignIn
        val directory = folder(head, label)?.takeIf { Files.isDirectory(it) } ?: return ClaudeAccountRemoval.NotFound
        changes?.withdraw(head, label)
        try {
            settled(directory) { discard(directory) }
        } catch (failure: IOException) {
            HandledFailures.record("auth.claude_account_folders.remove", failure, log)
        }
        changes?.completeWithdrawal(head, label)
        val gone = !Files.exists(directory)
        // The journal says when a login left: on Nov 12, 2026 one was gone 18 seconds later, and
        // no line told what had taken it.
        log("[claude-accounts] $label on $head: ${if (gone) "removed" else "could not be removed, still on disk"}\n")
        return if (gone) ClaudeAccountRemoval.Removed else ClaudeAccountRemoval.Failed
    }

    /** Renames display metadata only. The stable id, credential, quota, pin and account order stay unchanged. */
    public fun relabel(head: String, id: String, name: String): splice.accounts.signin.AccountMutation {
        val added = accounts(head)
        val account = added.singleOrNull { it.label == id }
        val display = AccountDisplayName().stored(name)
        return when {
            !paths.names(head) || !paths.label(id) || display == null ->
                splice.accounts.signin.AccountMutation.Refused("that is not a valid stored login name")
            account == null ->
                splice.accounts.signin.AccountMutation.Refused("this command has no stored login with that id")
            added.any { it.label != id && it.displayName == display } ->
                splice.accounts.signin.AccountMutation.Refused("another stored login already uses that name")
            else -> {
                val record = ClaudeAccountRecord(account.addedAtEpochMillis, display)
                SecureFile.writeAtomic0600(account.directory.resolve(RECORD_FILE), record.wire())
                splice.accounts.signin.AccountMutation.Ok
            }
        }
    }

    /** The proven half of [land]: this head either already holds [identity], as an account added under another label
     *  or as one of its own logins ([ClaudeHeldLogins]), or the label already holds another readable account, which a
     *  sign-in never writes over (sessions' README read, Oct 13: "never replacing another login"), or the sign-in
     *  becomes [ClaudePendingAccount.label]'s own folder. A label signed in again keeps its original time, and one
     *  whose folder is unreadable is signed in again over it.
     *
     *  An account the head already holds files nothing, and the login that holds it is asked again on the next turn
     *  ([ClaudePoolChanges.signedIn]): the person just finished a sign-in for that account, which is the one act a
     *  blocked card's menu offers, so it never ends with the card still held (Nov 11, 2026: a person signed in again
     *  because the card said it was blocked). */
    private suspend fun file(pending: ClaudePendingAccount, identity: ClaudeAccountIdentity): ClaudeAccountLanding {
        // The native proof can wait for Anthropic, so it comes before the turn below.
        val native = held.label(pending.head, identity.uuid)
        if (paths.linked(pending.head, pending.label)) return ClaudeAccountLanding.Unreadable(FOLDER_IS_A_LINK)
        val landed = membership(pending.head) { place(pending, identity, native) }
        return when (landed) {
            is ClaudeAccountLanding.Added ->
                landed.copy(membershipPublished = changes?.signedIn(pending.head, landed.label) == true)
            is ClaudeAccountLanding.AlreadyAdded -> {
                changes?.signedIn(pending.head, landed.label)
                landed.copy(label = landed.label.removePrefix(NATIVE_PREFIX))
            }
            is ClaudeAccountLanding.LabelTaken, is ClaudeAccountLanding.Unreadable -> landed
        }
    }

    /** Decides where [identity] goes among [ClaudePendingAccount.head]'s accounts, and moves it there when it is new.
     *  The accounts are read here, in the head's turn, so no other sign-in files one between the look and the move. */
    private suspend fun place(
        pending: ClaudePendingAccount,
        identity: ClaudeAccountIdentity,
        native: String?,
    ): ClaudeAccountLanding {
        val added = accounts(pending.head)
        val same = added.firstOrNull { it.identity?.uuid == identity.uuid }
        val other = added.firstOrNull { it.label == pending.label }?.identity
        // where the head already holds this account, by the label its pool knows that login under
        val there = if (same != null) {
            same.label.takeIf { it != pending.label }
        } else {
            native?.let { "$NATIVE_PREFIX$it" }
        }
        return when {
            there != null -> ClaudeAccountLanding.AlreadyAdded(there)
            other != null && other.uuid != identity.uuid -> ClaudeAccountLanding.LabelTaken(pending.label)
            else -> {
                move(pending, addedAt = same?.addedAtEpochMillis?.takeIf { it != Long.MAX_VALUE } ?: filedAt(added))
                ClaudeAccountLanding.Added(pending.label)
            }
        }
    }

    /** Runs [decide] as the only sign-in filing an account on [head]. Two that finished together each found their
     *  account missing and filed it twice, under two labels: the lock on a label's own folder never saw the other. */
    private suspend fun membership(
        head: String,
        decide: CredentialRefresh<ClaudeAccountLanding>,
    ): ClaudeAccountLanding {
        val root = Files.createDirectories(paths.accounts(head))
        return CredentialLock.withLock(root.resolve(MEMBERSHIP_FILE), log = log, block = decide)
    }

    /** When splice files a new account: the clock, carried past the newest account this command already holds so two
     *  sign-ins in one millisecond keep the order they were made in. Without that, the add order of a fast pair fell
     *  back to the labels' own order, which is not the order anybody added them in. */
    private fun filedAt(added: List<ClaudeAccount>): Long {
        val newest = added.map(ClaudeAccount::addedAtEpochMillis).filter { it != Long.MAX_VALUE }.maxOrNull() ?: 0L
        return maxOf(now(), newest + 1L)
    }

    /** Puts the pending sign-in's two files in [label]'s own folder, owner-only. The account record lands first and
     *  the credential last, so an interrupted move leaves a folder [read] reports unreadable rather than an account
     *  with another account's token. [addedAt] is the original time when this label is being signed in again. */
    private suspend fun move(pending: ClaudePendingAccount, addedAt: Long) {
        val directory = paths.account(pending.head, pending.label)
        settled(Files.createDirectories(directory)) {
            val displayName = facts.displayName(directory.resolve(RECORD_FILE))
            SecureFile.writeAtomic0600(directory.resolve(RECORD_FILE), ClaudeAccountRecord(addedAt, displayName).wire())
            SecureFile.writeAtomic0600(
                directory.resolve(CLAUDE_JSON_FILE),
                Files.readString(pending.directory.resolve(CLAUDE_JSON_FILE)),
            )
            SecureFile.writeAtomic0600(
                directory.resolve(CREDENTIALS_JSON),
                Files.readString(pending.directory.resolve(CREDENTIALS_JSON)),
            )
        }
    }

    /** Runs [change] on an account's [directory] under the lock its renewals hold (ClaudeFolderAuth): a renewal already
     *  in flight writes first, so it neither recreates a removed login nor writes over a new sign-in. Once begun it
     *  finishes, so a cancelled request leaves no account half removed or half filed. */
    private suspend fun settled(directory: Path, change: CredentialRefresh<Unit>) {
        withContext(NonCancellable) {
            CredentialLock.withLock(directory.resolve(CREDENTIALS_JSON), log = log, block = change)
        }
    }

    /** Every label of [head] that has a folder, each with its account or null when the folder is not readable as
     *  one: a missing record, a missing credential, or either file splice cannot parse. */
    private fun read(head: String): List<Pair<String, ClaudeAccount?>> {
        if (!paths.names(head)) return emptyList()
        val directory = paths.accounts(head)
        if (!Files.isDirectory(directory, NOFOLLOW_LINKS)) return emptyList()
        val labels = Files.list(directory).use { entries ->
            entries.filter { Files.isDirectory(it, NOFOLLOW_LINKS) }.map { it.fileName.toString() }.toList()
        }
        val (taken, skipped) = labels.partition(paths::label)
        skipped.filter(skippedLabels::add).forEach { name ->
            log("[claude-accounts] ignoring folder ${LogSafe.str(name)} on $head: not a label the pool accepts\n")
        }
        return taken.sorted().map { label -> label to account(label, directory) }
    }

    private fun account(label: String, under: Path): ClaudeAccount? {
        val folder = under.resolve(label)
        if (facts.token(folder) == null) return null
        val identity = facts.identity(folder)
        return ClaudeAccount(
            label,
            identity,
            facts.addedAt(folder.resolve(RECORD_FILE)) ?: 0L,
            folder,
            displayName = facts.displayName(folder.resolve(RECORD_FILE)) ?: label,
        )
    }

    /** Deletes [directory] and everything in it: a sign-in's pending folder once the attempt ends, or a removed
     *  account's folder. Best effort; what cannot be deleted is left for a later sign-in of that label to clear, and
     *  no sign-in reads it. */
    public fun discard(directory: Path) {
        HandledFailures.recordResult(
            Cancellables.runCatchingBestEffort {
                if (!Files.exists(directory, NOFOLLOW_LINKS)) return@runCatchingBestEffort
                Files.walk(directory).use { entries ->
                    entries.sorted(Comparator.reverseOrder()).forEach(Files::delete)
                }
            },
            "auth.claude_account_folders.discard",
            log,
        )
    }
}
