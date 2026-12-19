// NEW: parsed result of the kimi token-endpoint refresh POST. Split from
// KimiAuthProvider.kt so the refresh ladder is not billed for a field group
// (concentration HIGH, 2026-08-19). Rotation is mandatory — every refresh
// response carries a new refresh_token.
package splice.provider.kimi

import splice.core.auth.AuthDescription
import splice.core.auth.Credentials
import splice.core.auth.INVALID_GRANT_REASON
import splice.core.auth.RefreshOutcome
import splice.core.util.Cancellables
import splice.core.util.LogSink
import splice.core.util.SafeFailureText
import splice.core.util.WallClock
import splice.storage.auth.CredentialFileIdentity
import splice.storage.auth.InvalidGrantLatch
import splice.upstream.credentials.CredentialText
import splice.upstream.credentials.RenewalPair
import java.nio.file.Files
import java.nio.file.Path

/** Parsed result of the kimi token-endpoint refresh POST; refresh_token rotation is mandatory. */
public data class KimiRefreshedTokens(
    val accessToken: String,
    val refreshToken: String,
    val expiresIn: Long,
    val scope: String = "",
    val tokenType: String = "Bearer",
) {
    /** Both tokens are secrets. The expiry, the granted scope and the token TYPE are wire shape, not
     *  credential material, and they are what makes a refusal readable in a log. */
    override fun toString(): String =
        "KimiRefreshedTokens(accessToken=<redacted>, refreshToken=<redacted>, " +
            "expiresIn=$expiresIn, scope=$scope, tokenType=$tokenType)"
}

internal class KimiAuthStore(
    private val authPath: Path,
    private val clock: WallClock,
    private val synthesizeExpiry: SynthesizeExpiry,
    private val log: LogSink,
    // Audit, Nov 9, 2026: every read goes through the login's renewal (TokenRenewal.text).
    private val text: CredentialText,
) {
    private val oauth = KimiOAuth()

    internal fun interface SynthesizeExpiry {
        operator fun invoke(mtimeMs: Long): Long
    }

    @Volatile
    private var cache: Cache? = null

    // DR-148: [sizeBytes] joins the identity, mirroring the codex twin. mtime alone cannot see a
    // peer rotation that lands inside the same filesystem timestamp tick, and this file is written
    // concurrently by peers by design — a torn read then serves the stale token for up to
    // authCacheMs. ext4/xfs nanosecond timestamps make that rare, but two of the four readers in
    // this tree already carried the defence and nothing explained why these two did not.
    internal data class Cache(
        val snapshot: Snapshot,
        val mtimeMs: Long,
        val loadedAt: Long,
        val sizeBytes: Long,
    )

    internal data class Snapshot(val access: String, val refresh: String?, val expiresAtS: Long, val expiresInS: Long) {
        /** Both tokens are secrets; the expiries are not. Whether a refresh token is held at all is
         *  diagnostic rather than secret, so absence survives the redaction. */
        override fun toString(): String =
            "Snapshot(access=<redacted>, refresh=${if (refresh == null) "null" else "<redacted>"}, " +
                "expiresAtS=$expiresAtS, expiresInS=$expiresInS)"
    }

    internal fun cachedAccess(): String? = cache?.snapshot?.access

    internal fun clearCache() {
        cache = null
    }

    internal fun readSnapshot(authCacheMs: Long): Snapshot? = Cancellables.runCatchingCancellable {
        val mtime = Files.getLastModifiedTime(authPath).toMillis()
        val size = Files.size(authPath)
        val now = clock()
        cache?.let { c ->
            val sameFile = c.mtimeMs == mtime && c.sizeBytes == size
            if (sameFile && (now - c.loadedAt) < authCacheMs) return@runCatchingCancellable c.snapshot
        }
        oauth.parseSnapshot(authPath, synthesizeExpiry, text)?.also { cache = Cache(it, mtime, now, size) }
    }.getOrElse { failure ->
        // DR-59 (class law): only NoSuch with no NOFOLLOW entry is the quiet not-logged-in null;
        // an untraversable parent or dangling link is a PRESENT credential problem and logs.
        val genuinelyAbsent = failure is java.nio.file.NoSuchFileException &&
            !Files.exists(authPath, java.nio.file.LinkOption.NOFOLLOW_LINKS)
        if (!genuinelyAbsent) {
            log(
                "[kimi-auth] failed to read $authPath: ${SafeFailureText.render(failure)}; " +
                    "no credentials served (NOT a logged-out state)",
            )
        }
        null
    }

    internal fun renewalPair(
        persist: RenewalPair.PersistGrant<KimiRefreshedTokens>,
    ): RenewalPair<KimiRefreshedTokens>? {
        val snap = oauth.parseSnapshot(authPath, synthesizeExpiry, text) ?: return null
        return RenewalPair(snap.access, snap.refresh, adopt = { adopt(snap) }, persist = persist)
    }

    private fun adopt(snap: Snapshot): RefreshOutcome.Refreshed? {
        // A peer can replace the file between the read and either stat. Cache only a complete snapshot.
        return Cancellables.runCatchingCancellable {
            val mtime = Files.getLastModifiedTime(authPath).toMillis()
            Cache(snap, mtime, clock(), Files.size(authPath))
        }
            .onFailure {
                log(
                    "[kimi-auth] stat of $authPath failed: ${SafeFailureText.render(it)}; " +
                        "skipping peer rotation, refreshing instead",
                )
            }
            .getOrNull()
            ?.let { fresh ->
                cache = fresh
                RefreshOutcome.Refreshed(
                    Credentials.ApiKey(key = fresh.snapshot.access, header = "x-api-key", prefix = ""),
                )
            }
    }

    internal fun describe(identity: CredentialFileIdentity?, latch: InvalidGrantLatch): AuthDescription {
        val presentOutcome = Cancellables.runCatchingCancellable {
            oauth.parseSnapshot(authPath, synthesizeExpiry, text) != null
        }
        val readFailure = presentOutcome.exceptionOrNull()
        val present = readFailure == null && presentOutcome.getOrThrow()
        return AuthDescription(
            present = present,
            kind = "kimi-oauth",
            fields = buildMap {
                put("auth_path", authPath.toString())
                put("login", "device")
                if (latch.isLatched(identity)) put("refresh_latched", INVALID_GRANT_REASON)
                // DR-59: parseSnapshot already classified — genuine absence returned null quietly,
                // so ANY failure reaching here is indeterminate access, named for the dashboard.
                readFailure?.let { put("read_error", SafeFailureText.render(it)) }
            },
        )
    }
}
