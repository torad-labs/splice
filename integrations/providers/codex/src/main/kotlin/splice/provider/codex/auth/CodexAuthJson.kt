// NEW: merge freshly refreshed tokens onto the existing auth.json. Split from
// CodexAuthProvider.kt so the refresh ladder is not billed for a JSON fold
// (concentration HIGH, 2026-08-19). persistRotation and writeSecure stay put.
package splice.provider.codex.auth

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import splice.core.auth.CredentialExpiry
import splice.core.auth.Credentials
import splice.core.auth.RefreshOutcome
import splice.core.util.Cancellables
import splice.core.util.JsonScalars
import splice.core.util.LogSink
import splice.core.util.SafeFailureText
import splice.core.util.WallClock
import splice.core.util.WallClockIso
import splice.provider.codex.RefreshedTokens
import splice.upstream.credentials.CredentialText
import splice.upstream.credentials.RenewalPair
import java.nio.file.Files
import java.nio.file.Path

private const val FIELD_TOKENS = "tokens"
private const val FIELD_ACCESS_TOKEN = "access_token"
private const val FIELD_REFRESH_TOKEN = "refresh_token"
internal const val FIELD_ID_TOKEN = "id_token"
private const val FIELD_LAST_REFRESH = "last_refresh"
private const val FIELD_ACCOUNT_ID = "account_id"
private const val FIELD_EXP = "exp"

internal fun interface SynthesizeExpiry {
    operator fun invoke(mtimeMs: Long): Long
}

internal fun interface PersistRotation {
    operator fun invoke(
        raw: JsonObject,
        tokens: JsonObject,
        fresh: RefreshedTokens,
        access: String,
    ): RefreshOutcome
}

internal class CodexAuthJson(
    private val nowIso: WallClockIso,
    private val authPath: Path,
    private val clock: WallClock,
    private val synthesizeExpiry: SynthesizeExpiry,
    private val log: LogSink,
    // Audit, Nov 9, 2026: every read goes through the login's renewal (TokenRenewal.text), which serves a renewed
    // document whose write failed in the file's place until it is written.
    private val text: CredentialText,
) {
    private val json = Json { ignoreUnknownKeys = true }
    private val oauth = CodexOAuth()

    @Volatile
    private var cache: Cache? = null

    internal data class Cache(val snapshot: Snapshot, val mtimeMs: Long, val loadedAt: Long, val sizeBytes: Long)

    internal data class Snapshot(val access: String, val accountId: String?, val expiresAtMs: Long?) {
        /** `access` is a live token; the account and the expiry are not secrets and stay readable. */
        override fun toString(): String =
            "Snapshot(access=<redacted>, accountId=$accountId, expiresAtMs=$expiresAtMs)"
    }

    /** Merge the freshly refreshed tokens onto the existing auth.json, preserving every field the
     *  refresh response didn't replace (id_token/refresh_token only overwritten when present). */
    fun mergedAuthJson(
        raw: JsonObject,
        tokens: JsonObject,
        fresh: RefreshedTokens,
        access: String,
    ): JsonObject {
        val nextTokens = buildJsonObject {
            tokens.forEach { (k, v) -> put(k, v) }
            put(FIELD_ACCESS_TOKEN, JsonPrimitive(access))
            fresh.refreshToken?.let { put(FIELD_REFRESH_TOKEN, JsonPrimitive(it)) }
            fresh.idToken?.let { put(FIELD_ID_TOKEN, JsonPrimitive(it)) }
        }
        return buildJsonObject {
            raw.forEach { (k, v) -> if (k != FIELD_TOKENS && k != FIELD_LAST_REFRESH) put(k, v) }
            put(FIELD_TOKENS, nextTokens)
            put(FIELD_LAST_REFRESH, JsonPrimitive(nowIso()))
        }
    }

    internal fun readSnapshot(authCacheMs: Long): Snapshot? = Cancellables.runCatchingCancellable {
        val mtime = Files.getLastModifiedTime(authPath).toMillis()
        val size = Files.size(authPath)
        val now = clock()
        cache?.let { c ->
            val sameFile = c.mtimeMs == mtime && c.sizeBytes == size
            if (sameFile && (now - c.loadedAt) < authCacheMs) {
                return@runCatchingCancellable c.snapshot
            }
        }
        val tokens = json.parseToJsonElement(text.read()).jsonObject[FIELD_TOKENS] as? JsonObject
        JsonScalars.str(tokens, FIELD_ACCESS_TOKEN)?.let { access ->
            val accountId = JsonScalars.str(tokens, FIELD_ACCOUNT_ID)
            // SH-01 (G18's codex twin): a token with no decodable exp was cached FOREVER — no
            // proactive refresh, first signal a mid-turn 401. Shared policy: synthesize mtime+TTL.
            // DR-177: this was exp * 1000, which wrapped for an absurd claim. An unrepresentable
            // exp is not a usable expiry, so it now takes the same synthesized path a MISSING
            // one takes. The file-local seconds constant went with it.
            val expiresAtMs = JsonScalars.long(oauth.decodeJwtClaims(access), FIELD_EXP)
                ?.let(CredentialExpiry::epochSecondsToMs)
                ?: synthesizeExpiry(mtime)
            val snapshot = Snapshot(access, accountId, expiresAtMs)
            cache = Cache(snapshot, mtime, now, size)
            snapshot
        }
    }.getOrElse { failure ->
        logUnlessGenuinelyAbsent(failure)
        null
    }

    /** DR-59 (class law): only NoSuch with no NOFOLLOW entry is the quiet not-logged-in null;
     *  an untraversable parent or dangling link is a PRESENT credential problem and logs. */
    private fun logUnlessGenuinelyAbsent(failure: Throwable) {
        val genuinelyAbsent = failure is java.nio.file.NoSuchFileException &&
            !Files.exists(authPath, java.nio.file.LinkOption.NOFOLLOW_LINKS)
        if (!genuinelyAbsent) {
            log(
                "[codex-auth] failed to read $authPath: ${SafeFailureText.render(failure)}; " +
                    "no credentials served (NOT a logged-out state)",
            )
        }
    }

    internal fun cachedAccess(): String? = cache?.snapshot?.access

    internal fun clearCache() {
        cache = null
    }

    internal fun parseObject(): JsonObject = json.parseToJsonElement(text.read()).jsonObject

    internal fun renewalPair(persist: PersistRotation): RenewalPair<RefreshedTokens>? {
        val raw = parseObject()
        val tokens = raw[FIELD_TOKENS] as? JsonObject ?: return null
        return RenewalPair(
            access = JsonScalars.str(tokens, FIELD_ACCESS_TOKEN),
            refresh = JsonScalars.str(tokens, FIELD_REFRESH_TOKEN),
            adopt = { access -> adopt(access, tokens) },
            persist = { _, fresh, access -> persist(raw, tokens, fresh, access) },
        )
    }

    private fun adopt(freshAccess: String, tokens: JsonObject): RefreshOutcome.Refreshed? {
        val accountId = JsonScalars.str(tokens, FIELD_ACCOUNT_ID)
        // Two unguarded stats in the contended window: a peer (another splice, the official codex
        // CLI) can replace the file between the read that produced [tokens] and these calls. Both
        // now degrade to "no peer rotation, do the real refresh" rather than escaping as a crash.
        //
        // DR-145: the stats happen BEFORE the Snapshot because the mtime is an INPUT to it. This
        // used to take the JWT `exp` alone, so an adopted OPAQUE token — the exact shape SH-01
        // exists for — cached a NULL expiry and was then served as never-expiring: no proactive
        // refresh, no stale floor, and the injected synthesis (which is also what logs "carries no
        // decodable exp") never ran. readSnapshot has always applied that fallback; this second
        // writer of the same cache skipped it. The kimi twin never had the bug because it
        // synthesizes inside parseSnapshot.
        return Cancellables.runCatchingCancellable {
            val mtime = Files.getLastModifiedTime(authPath).toMillis()
            val size = Files.size(authPath)
            // DR-177: the adopted token gets the same total conversion as the read path.
            val expiresAtMs = JsonScalars.long(oauth.decodeJwtClaims(freshAccess), FIELD_EXP)
                ?.let(CredentialExpiry::epochSecondsToMs)
                ?: synthesizeExpiry(mtime)
            Cache(Snapshot(freshAccess, accountId, expiresAtMs), mtime, clock(), size)
        }
            .onFailure {
                log(
                    "[codex-auth] stat of $authPath failed: ${SafeFailureText.render(it)}; " +
                        "skipping peer rotation, refreshing instead",
                )
            }
            .getOrNull()
            ?.let { fresh ->
                cache = fresh
                RefreshOutcome.Refreshed(Credentials.Bearer(freshAccess, accountId))
            }
    }
}
