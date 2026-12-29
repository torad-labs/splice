// NEW: v0.4.0 FEATURES.md §11 — durable OAuth account discovery and safe labels.
package splice.oauth

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import splice.core.auth.AccountRef
import splice.core.json.SpliceJson
import splice.core.topology.AuthKind
import splice.core.util.Cancellables
import splice.core.util.HandledFailures
import splice.core.util.LogSink
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicReference

internal const val FIELD_KIND = "splice_auth_kind"
internal const val FIELD_LABEL = "splice_account_label"
internal const val PRIMARY = "primary"
internal const val AUTO = "auto"
internal const val JSON_SUFFIX = ".json"
internal const val MAX_LABEL_CHARS = 48
private const val QUOTA_SUFFIX = "-quota.json"

// The sign-in page signs in whichever account its browser holds, so this is what an add most often comes back as.
private const val SIGN_IN_AS_ANOTHER = "To add another account, finish the sign-in page as that other account"
private const val ALREADY_FIRST =
    "that account is already this command's first login, so nothing was added. $SIGN_IN_AS_ANOTHER"

/** One credential's non-secret durable identity. [refusal] is set only for an entry splice will not load,
 *  in words for the operator. */
public data class OAuthAccountFile(
    public val label: String,
    public val credentialFile: Path,
    public val quotaFile: Path,
    public val primary: Boolean,
    public val credentialPresent: Boolean,
    public val refusal: String? = null,
)

/** Provider-specific resolver for a safe default label. Ordinal providers can resolve before
 *  OAuth; token-derived providers return null until the shaped response is supplied. */
public fun interface OAuthAccountLabel {
    public operator fun invoke(authJson: JsonObject?): String?
}

/** Who a credential signs in, used only to recognize a login the command already holds, never printed. It names the
 *  person as well as any workspace they signed in to: the members of one workspace each keep their own login. */
public fun interface OAuthAccountIdentity {
    public operator fun invoke(authJson: JsonObject): String?
}

/**
 * One login's already-validated credential destination, and the OWNER of that login's mutable
 * handoff state: the ordinal reservation lease it holds until the credential is persisted, and the
 * label that was actually written.
 *
 * NOT a `data class`, and V4-114 (kt-no-atomic-in-data-class) is why. A `data class` is a value you
 * compare and copy; this is a LEASE HOLDER — `holdReservation`'s `check(compareAndSet(null, lease))`
 * is an invariant about ONE instance, and exactly one instance is threaded from [OAuthAccountFiles.
 * loginAccount] through the login spec to [releaseReservation]. The generated members lied about
 * both halves: `equals`/`hashCode` compared the two atomics by reference, so two accounts with
 * identical fields were unequal; and `copy()` does not carry a body property at all, so a copied
 * account had silently dropped the lease its own uniqueness check relies on. Identity equality is
 * the truth here, and [copy] below is now an explicit, reviewed operation that says so.
 */
public class OAuthLoginAccount(
    public val kind: AuthKind.OAuth,
    public val primary: Boolean,
    public val label: String?,
    public val defaultLabel: OAuthAccountLabel? = null,
    /** Only token-derived labels may move after exchange; ordinal labels bind device identity. */
    public val tokenDerivedLabel: Boolean = false,
    public val identity: OAuthAccountIdentity? = null,
) {
    private val reservation = AtomicReference<OAuthLoginReservation.Lease?>(null)
    private val writtenLabel = AtomicReference<String?>(null)
    private val setAsideQuota = AtomicReference<Path?>(null)
    private val refusal = AtomicReference<String?>(null)
    private val refusalKind = AtomicReference<OAuthLoginRefusal?>(null)

    /** A RE-PLANNED destination for a login that has not started, now bound to a reserved [label]: the label is
     *  final, so the default and the token-derived move are dropped. The reservation and the persisted label are
     *  deliberately NOT carried, because a lease belongs to exactly one account and the caller holds it at this
     *  point (LoginKimi/LoginMuse reserve, re-plan, THEN [holdReservation]). Hand-written rather than generated so
     *  that "carries no lease" is a documented decision instead of a `data class` side effect (V4-114). */
    public fun withReservedLabel(label: String?): OAuthLoginAccount {
        check(reservation.get() == null) { "re-plan an OAuth login account BEFORE it holds a reservation" }
        return OAuthLoginAccount(kind, primary, label, tokenDerivedLabel = false, identity = identity)
    }

    public fun resolvedLabel(authJson: JsonObject? = null): String? = label ?: defaultLabel?.invoke(authJson)

    internal fun holdReservation(lease: OAuthLoginReservation.Lease) {
        check(reservation.compareAndSet(null, lease)) { "OAuth login account already owns a reservation" }
    }

    internal fun recordPersistedLabel(label: String) {
        writtenLabel.set(label)
    }

    public fun persistedLabel(): String? = writtenLabel.get()

    public fun setAsideQuota(): Path? = setAsideQuota.get()

    /** Authored refusal, never a provider body. The console uses the same words as the CLI. */
    public fun refusal(): String? = refusal.get()

    /** What [refusal] is, so its surface can word it: the credential failing to reach disk, the account being one the
     *  command already holds, or a refusal of the account itself. Null with no refusal. */
    public fun refusalKind(): OAuthLoginRefusal? = refusalKind.get()

    internal fun recordSetAsideQuota(path: Path?) {
        setAsideQuota.set(path)
    }

    internal fun recordRefusal(reason: String, kind: OAuthLoginRefusal) {
        refusal.set(reason)
        refusalKind.set(kind)
    }

    internal fun releaseReservation() {
        val lease = reservation.getAndSet(null) ?: return
        HandledFailures.recordResult(
            Cancellables.runCatchingCleanup(lease::close),
            "oauth.account_files.release_lease",
        )
    }
}

/** The persisted destination and any retained quota that required a different token-derived label. */
public data class OAuthAccountWrite(
    public val file: Path,
    public val retainedQuota: Path? = null,
    public val setAsideQuota: Path? = null,
)

/** Authored operator-facing refusal; [reason] contains no credential material. [kind] is the account's own unless
 *  the one refusing knows it is something else. */
public class OAuthAccountRefused(
    public val reason: String,
    public val kind: OAuthLoginRefusal = OAuthLoginRefusal.ACCOUNT,
) : IllegalArgumentException(reason)

/** Finds the in-place legacy primary and validated labeled accounts for one OAuth kind. */
public class OAuthAccountFiles(private val json: Json = SpliceJson.ignoreUnknown) {
    internal val validation = OAuthAccountValidation(json)
    private val writes = OAuthAccountWrites(json, validation)
    private val unloaded = OAuthPoolListing(validation)
    internal val edits = OAuthSlotEdits(validation, writes)

    /** Every account of [primaryFile]'s pool, the primary first. [log] receives each pool file skipped
     *  as not a credential: the daemon hands in the head's log, so the line reaches /mgmt/logs. It
     *  was a constructor default of `System.err::print`, which reached stderr only (LAYOUT-01).
     *
     *  A label is named by any `.json` entry, credential or quota, so an account whose credential is
     *  gone still lists (V4-405, [OAuthPoolListing.orphanedQuota]) and a linked credential lists as refused
     *  ([OAuthPoolListing.refusedLink]) instead of vanishing after a restart. So does a credential signed in
     *  for another provider, carrying another label, or unreadable: one bad file refuses its own login and
     *  never the head's pool ([OAuthAccountValidation.poolFile]). Entries sort by their
     *  credential file name, as they always did. */
    public fun discover(kind: AuthKind.OAuth, primaryFile: Path, log: LogSink): List<OAuthAccountFile> {
        val poolDir = poolDir(kind, primaryFile)
        // A primary signed in for another provider is refused like a pool file, never served (v0.4.0 §11 acceptance).
        val primary = account(PRIMARY, primaryFile, poolDir, primary = true).let { file ->
            val why = validation.primaryRefusal(kind, primaryFile)
            if (why == null) file else file.copy(credentialPresent = false, refusal = why)
        }
        val found = mutableListOf(primary)
        occupiedLabels(kind, primaryFile).sortedBy { "$it$JSON_SUFFIX" }.forEach { label ->
            listing(kind, label, poolDir, log)?.let(found::add)
        }
        require(found.map(OAuthAccountFile::label).distinct().size == found.size) {
            "duplicate OAuth account label for ${kind.wire}"
        }
        return found
    }

    /** Labeled entries use the writer's NOFOLLOW policy; legacy primary resolution is unchanged. */
    private fun listing(kind: AuthKind.OAuth, label: String, poolDir: Path, log: LogSink): OAuthAccountFile? {
        val credential = poolDir.resolve("$label$JSON_SUFFIX")
        return when {
            Files.isRegularFile(credential, LinkOption.NOFOLLOW_LINKS) ->
                when (val file = validation.poolFile(kind, credential, log)) {
                    is PoolFile.Account -> account(file.label, credential, poolDir, false)
                    is PoolFile.Refused -> unloaded.refused(label, poolDir, file.reason)
                    is PoolFile.Skipped -> null
                }
            Files.isSymbolicLink(credential) -> unloaded.refusedLink(label, poolDir)
            !Files.exists(credential, LinkOption.NOFOLLOW_LINKS) -> unloaded.orphanedQuota(label, poolDir)
            else -> null
        }
    }

    /** Resolves the destination before OAuth starts, so an invalid label never burns a login. */
    public fun loginAccount(
        kind: AuthKind.OAuth,
        primaryFile: Path,
        requestedLabel: String?,
        defaultLabel: OAuthAccountLabel? = null,
        identity: OAuthAccountIdentity? = null,
    ): OAuthLoginAccount {
        // Signing the primary account in again is allowed under its own label; a NEW account never takes it.
        val primaryAgain = requestedLabel == PRIMARY && Files.isRegularFile(primaryFile)
        if (requestedLabel == null || primaryAgain) return OAuthLoginAccount(kind, primary = true, label = null)
        // Both refusals reach a card in the console as well as a terminal, so neither names a flag: until Nov 11,
        // 2026 they said "sign in without --label", and the second named the login by its config word.
        if (requestedLabel == PRIMARY) {
            refuse("that label belongs to this command's first login: sign in with no label to create it")
        }
        if (requestedLabel != AUTO) validation.requireLabel(requestedLabel)
        val primaryExists = Files.isRegularFile(primaryFile)
        if (!primaryExists) {
            refuse("this command has no first login yet: sign in once with no label, then add another account")
        }
        if (requestedLabel == AUTO) {
            val resolver = defaultLabel ?: ordinalLabel(kind, primaryFile)
            return OAuthLoginAccount(
                kind,
                primary = false,
                label = null,
                defaultLabel = resolver,
                tokenDerivedLabel = resolver(null) == null,
                identity = identity,
            )
        }
        return OAuthLoginAccount(kind, primary = false, label = requestedLabel, identity = identity)
    }

    /** The pool of [primaryFile]: `<dir>/<kind>/<primary file name>/`. Keyed by the PRIMARY FILE, not
     *  the kind alone, so two same-kind heads whose credentials sit in one directory (codex.json and
     *  codex-work.json) never discover each other's labeled accounts or share a quota file; two heads
     *  sharing one credential file share its pool, which is the same account. The whole file name,
     *  extension included, so `codex` and `codex.json` cannot collide (review 2026-09-14). */
    public fun poolDir(kind: AuthKind.OAuth, primaryFile: Path): Path {
        val parent = requireNotNull(primaryFile.parent) { "OAuth credential path has no parent: $primaryFile" }
        return parent.resolve(kind.wire).resolve(primaryFile.fileName.toString())
    }

    /** Adds splice metadata without changing any provider-native credential field. */
    public fun decorated(kind: AuthKind.OAuth, label: String, providerJson: JsonObject): JsonObject =
        writes.decorated(kind, label, providerJson)

    public fun writeLabeled(kind: AuthKind.OAuth, primaryFile: Path, label: String, providerJson: JsonObject): Path =
        writes.writeLabeled(kind, poolDir(kind, primaryFile), label, providerJson)

    public fun writeLabeledRenewal(
        kind: AuthKind.OAuth,
        primaryFile: Path,
        label: String,
        providerJson: JsonObject,
    ): OAuthAccountWrite =
        writes.writeLabeledRenewal(kind, poolDir(kind, primaryFile), label, providerJson)

    /** Files a new login under a label that could not be resolved before OAuth, never over one already there. */
    public fun writeTokenDerived(
        kind: AuthKind.OAuth,
        primaryFile: Path,
        label: String,
        providerJson: JsonObject,
    ): OAuthAccountWrite = writes.writeTokenDerived(kind, poolDir(kind, primaryFile), label, providerJson)

    /** The label of the added login a finished sign-in under [label] renews, or null when it files a new one. One
     *  account gets one login: an automatic add that came back as an account the pool holds renews that login, under
     *  the label it has, and one that would file a second login under a label the person chose, or beside the
     *  command's first login, is refused. Signing in again to a login that is already there renews it, whichever
     *  account it comes back as. */
    internal fun renewedLabel(
        account: OAuthLoginAccount,
        primaryFile: Path,
        label: String,
        providerJson: JsonObject,
    ): String? {
        val dir = poolDir(account.kind, primaryFile)
        val again = !account.tokenDerivedLabel &&
            Files.isRegularFile(dir.resolve("$label$JSON_SUFFIX"), LinkOption.NOFOLLOW_LINKS)
        if (again) return label
        val holder = writes.holder(account.kind, primaryFile, dir, providerJson, account.identity) ?: return null
        if (account.tokenDerivedLabel && holder != PRIMARY) return holder
        val reason = if (holder == PRIMARY) {
            ALREADY_FIRST
        } else {
            "that account is already added as '$holder', so nothing was added. $SIGN_IN_AS_ANOTHER"
        }
        throw OAuthAccountRefused(reason, OAuthLoginRefusal.ALREADY_THERE)
    }

    /** DELETE /api/auth/{head}/accounts/{label} (FEATURES.md §6): the credential and any retained
     *  quota and name. A retained quota alone is a listed, signed-out slot too. The primary is refused — not a
     *  labeled file under [poolDir], there is nothing here to delete for it. */
    public suspend fun remove(kind: AuthKind.OAuth, primaryFile: Path, label: String): Boolean =
        edits.remove(poolDir(kind, primaryFile), label)

    /** PATCH /api/auth/{head}/accounts/{label} (FEATURES.md §6): renames a labeled account in place, its credential,
     *  retained quota and name together ([OAuthSlotEdits.relabel]). */
    public suspend fun relabel(kind: AuthKind.OAuth, primaryFile: Path, label: String, newLabel: String): Path =
        edits.relabel(kind, poolDir(kind, primaryFile), label, newLabel)

    private fun account(label: String, path: Path, poolDir: Path, primary: Boolean): OAuthAccountFile =
        OAuthAccountFile(
            label,
            path,
            poolDir.resolve("$label-quota.json"),
            primary,
            Files.isRegularFile(path),
        )

    private fun ordinalLabel(kind: AuthKind.OAuth, primaryFile: Path): OAuthAccountLabel {
        // Silent on purpose: occupiedLabels below reserves every .json name, skipped or not, so a
        // skipped stray file cannot move this ordinal; the daemon's discovery reports it at boot.
        val used = discover(kind, primaryFile, LogSink {}).mapTo(mutableSetOf(), OAuthAccountFile::label)
        used += occupiedLabels(kind, primaryFile)
        val resolved = OAuthAccountLabels.ordinal(kind, used)
        return OAuthAccountLabel { resolved }
    }

    internal fun occupiedLabels(kind: AuthKind.OAuth, primaryFile: Path): Set<String> {
        val dir = poolDir(kind, primaryFile)
        if (!Files.isDirectory(dir)) return emptySet()
        val labels = mutableSetOf<String>()
        Files.list(dir).use { paths ->
            // Occupied credentials and quota keep their ordinal even when discovery excludes a link.
            paths.map { it.fileName.toString() }
                .filter { it.endsWith(JSON_SUFFIX) }
                .forEach { name ->
                    // One suffix only: a label may itself end in .json.
                    labels += name.removeSuffix(if (name.endsWith(QUOTA_SUFFIX)) QUOTA_SUFFIX else JSON_SUFFIX)
                }
        }
        return labels
    }

    private fun refuse(reason: String): Nothing = throw OAuthAccountRefused(reason)
}

/** Non-PII defaults used when login was not given --label. */
public object OAuthAccountLabels {
    public fun chatGpt(plan: String?, accountId: String): String {
        val safePlan = plan.orEmpty().lowercase().replace(Regex("[^a-z0-9]+"), "-").trim('-').ifBlank { "chatgpt" }
        // The account's own ref, so the default label and every surface that names this account by its ref agree.
        return "$safePlan-${AccountRef.of(accountId)}".take(MAX_LABEL_CHARS)
    }

    public fun ordinal(kind: AuthKind.OAuth, used: Set<String>): String {
        val base = kind.wire.removeSuffix("-oauth")
        val ordinal = generateSequence(2, Int::inc).first { "$base-$it" !in used }
        return "$base-$ordinal"
    }
}
