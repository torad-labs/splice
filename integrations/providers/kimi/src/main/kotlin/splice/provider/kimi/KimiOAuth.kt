// NEW: Kimi (Moonshot) OAuth building blocks — RFC 8628 device flow against auth.kimi.com, the
// login the official kimi-cli / kimi-code CLIs drive (wire contract verified byte-for-byte across
// four reference implementations, 2026-07-18). The device code alone is asked of auth.kimi.ai, so the
// sign-in link is the international page (KimiOAuthEndpoints.signInHost, Dec 9, 2026); the token is
// still polled and refreshed at auth.kimi.com. Pinned here so a constant drift (client id, host,
// endpoints, grant-type encoding, auth-file field names) is a test failure, not a silent broken
// login. Invariants: the client id is public (no secret exists — reused so no separate kimi binary
// is needed); the device-code grant_type is percent-encoded (colons → %3A); the persisted auth
// file is FLAT snake_case (kimi-cli-compatible so splice interops with the official CLIs); `scope`
// is OPAQUE — persist verbatim, never branch on it. JsonNull-safe string extraction throughout
// (kotlinx JsonNull IS a JsonPrimitive with content "null").
package splice.provider.kimi

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import splice.core.auth.CredentialExpiry
import splice.core.util.Cancellables
import splice.core.util.EnvReader
import splice.core.util.FormEncoding
import splice.core.util.JsonScalars
import splice.core.util.LoopbackOverride
import splice.upstream.credentials.CredentialText
import java.nio.file.Files
import java.nio.file.Path

public object KimiOAuthEndpoints {
    // public, shared with Moonshot's own CLIs — reused verbatim (no secret exists).
    public const val CLIENT_ID: String = "17e5f671-d194-4dfb-9706-5516cb48c098"

    // device-code grant name — colons MUST be percent-encoded on the wire (see formEncode).
    public const val DEVICE_CODE_GRANT_TYPE: String = "urn:ietf:params:oauth:grant-type:device_code"

    // device_authorization defaults when the response omits the field.
    public const val DEFAULT_EXPIRES_IN_S: Long = 1800
    public const val DEFAULT_INTERVAL_S: Long = 5
    public const val MIN_INTERVAL_S: Long = 1

    /** The host a token is polled for and refreshed at. A credential already on disk refreshes where it always
     *  has: naming one of Kimi's own hosts in `KIMI_OAUTH_HOST` chooses the sign-in page ([signInHost]), never this. */
    public fun host(env: EnvReader): String =
        if (kimiOwn(env) != null) TOKEN_HOST else LoopbackOverride.url(env, OAUTH_HOST_ENV, TOKEN_HOST).trimEnd('/')

    /** The host a sign-in asks for its device code, which decides the page the person approves it on: each host
     *  answers with a link on its own site. kimi.ai, the international site, unless `KIMI_OAUTH_HOST` names
     *  Kimi's other host (kimi.com, the site for mainland China) or a stand-in on this machine. Measured Dec 9,
     *  2026: auth.kimi.com answers `www.kimi.com/code/authorize_device` and auth.kimi.ai answers
     *  `www.kimi.ai/code/authorize_device` to the same request, and a device code either one issues is
     *  `authorization_pending` at the other's token URL (a made-up code is `invalid_grant` at both), so the two are
     *  doors onto one authorization server and a code from here is polled at [host]. */
    public fun signInHost(env: EnvReader): String =
        kimiOwn(env) ?: LoopbackOverride.url(env, OAUTH_HOST_ENV, INTERNATIONAL_HOST).trimEnd('/')

    public fun deviceAuthorizationUrl(env: EnvReader): String =
        "${signInHost(env)}/api/oauth/device_authorization"

    public fun tokenUrl(env: EnvReader): String =
        "${host(env)}/api/oauth/token"

    /** `KIMI_OAUTH_HOST` when it is exactly one of Kimi's own two auth hosts, else null. Only the whole address
     *  matches: another scheme, port, path or look-alike name is not Kimi's, and falls to the loopback rule. */
    private fun kimiOwn(env: EnvReader): String? =
        env(OAUTH_HOST_ENV)?.trim()?.trimEnd('/')?.takeIf { it == TOKEN_HOST || it == INTERNATIONAL_HOST }
}

private const val OAUTH_HOST_ENV = "KIMI_OAUTH_HOST"

// kimi.com: the token and refresh endpoint every Kimi credential has been issued by, and the sign-in page for
// mainland China.
private const val TOKEN_HOST = "https://auth.kimi.com"

// kimi.ai: the international sign-in page.
private const val INTERNATIONAL_HOST = "https://auth.kimi.ai"

// wire field names (extracted so a drift is a single-point edit, not a scatter).
private const val F_CLIENT_ID = "client_id"
private const val F_GRANT_TYPE = "grant_type"
private const val F_REFRESH_TOKEN = "refresh_token"
private const val F_ACCESS_TOKEN = "access_token"
private const val F_EXPIRES_IN = "expires_in"

/** Parsed device_authorization response (expires_in default 1800; interval default 5, clamp >= 1). */
internal data class KimiDeviceAuthorization(
    val userCode: String,
    val deviceCode: String,
    val verificationUri: String,
    val verificationUriComplete: String,
    val expiresInS: Long,
    val intervalS: Long,
)

/** The kimi device-flow wire builders and response parsers. Collaborators construct one; it holds no state. */
internal class KimiOAuth {
    /** Device-authorization request body: `client_id=<id>` — NO scope param. */
    public fun kimiDeviceAuthorizationForm(clientId: String = KimiOAuthEndpoints.CLIENT_ID): String =
        FormEncoding.formEncode(F_CLIENT_ID to clientId)

    /** Token-poll body: client_id + device_code + the percent-encoded device-code grant_type. */
    public fun kimiTokenPollForm(deviceCode: String, clientId: String = KimiOAuthEndpoints.CLIENT_ID): String =
        FormEncoding.formEncode(
            F_CLIENT_ID to clientId,
            "device_code" to deviceCode,
            F_GRANT_TYPE to KimiOAuthEndpoints.DEVICE_CODE_GRANT_TYPE,
        )

    /** Refresh body: `client_id=<id>&grant_type=refresh_token&refresh_token=<rt>`. */
    public fun kimiRefreshForm(refreshToken: String, clientId: String = KimiOAuthEndpoints.CLIENT_ID): String =
        FormEncoding.formEncode(
            F_CLIENT_ID to clientId,
            F_GRANT_TYPE to F_REFRESH_TOKEN,
            F_REFRESH_TOKEN to refreshToken,
        )

    public fun parseKimiDeviceAuthorization(responseBody: String): KimiDeviceAuthorization {
        val obj = jsonObjectOrEmpty(kimiJson.parseToJsonElement(responseBody))
        return KimiDeviceAuthorization(
            userCode = JsonScalars.str(obj, "user_code").orEmpty(),
            deviceCode = JsonScalars.str(obj, "device_code").orEmpty(),
            verificationUri = JsonScalars.str(obj, "verification_uri").orEmpty(),
            verificationUriComplete = JsonScalars.str(obj, "verification_uri_complete").orEmpty(),
            expiresInS = JsonScalars.long(obj, "expires_in") ?: KimiOAuthEndpoints.DEFAULT_EXPIRES_IN_S,
            intervalS = maxOf(
                KimiOAuthEndpoints.MIN_INTERVAL_S,
                JsonScalars.long(obj, "interval") ?: KimiOAuthEndpoints.DEFAULT_INTERVAL_S,
            ),
        )
    }

    /** Parse a Kimi token-endpoint success body (login or refresh); null when a required rotation field is absent. */
    public fun parseKimiTokens(responseBody: String): KimiRefreshedTokens? {
        val obj = kimiJson.parseToJsonElement(responseBody) as? JsonObject ?: return null
        val access = JsonScalars.str(obj, F_ACCESS_TOKEN)
        val refresh = JsonScalars.str(obj, F_REFRESH_TOKEN)
        val expiresIn = JsonScalars.long(obj, F_EXPIRES_IN)
        val hasTokens = access != null && refresh != null
        return if (hasTokens && expiresIn != null) {
            KimiRefreshedTokens(
                accessToken = access,
                refreshToken = refresh,
                expiresIn = expiresIn,
                scope = JsonScalars.str(obj, "scope").orEmpty(),
                tokenType = JsonScalars.str(obj, "token_type") ?: "Bearer",
            )
        } else {
            null
        }
    }

    /**
     * Build the flat kimi-cli-compatible auth-file JSON from a token-endpoint response. access_token,
     * refresh_token and expires_in are REQUIRED — a missing field is a hard error (rotation is
     * mandatory, so refresh_token must always be present). `scope` is persisted verbatim.
     */
    public fun kimiAuthJsonFromTokenResponse(responseBody: String, nowMs: Long): JsonObject {
        val obj = jsonObjectOrEmpty(kimiJson.parseToJsonElement(responseBody))
        val tokens = KimiRefreshedTokens(
            accessToken = JsonScalars.str(obj, F_ACCESS_TOKEN) ?: error("kimi token response missing access_token"),
            refreshToken = JsonScalars.str(obj, F_REFRESH_TOKEN)
                ?: error("kimi token response missing refresh_token"),
            expiresIn = JsonScalars.long(obj, F_EXPIRES_IN) ?: error("kimi token response missing expires_in"),
            scope = JsonScalars.str(obj, "scope").orEmpty(),
            tokenType = JsonScalars.str(obj, "token_type") ?: "Bearer",
        )
        return kimiAuthJson(tokens, nowMs)
    }

    /** The flat auth-file shape (expires_at = now/1000 + expires_in, unix SECONDS). */
    public fun kimiAuthJson(tokens: KimiRefreshedTokens, nowMs: Long): JsonObject = buildJsonObject {
        put(F_ACCESS_TOKEN, JsonPrimitive(tokens.accessToken))
        put(F_REFRESH_TOKEN, JsonPrimitive(tokens.refreshToken))
        // DR-177: the file's unit is unix SECONDS, so the shared millisecond conversion is
        // divided back down rather than skipped. Byte-identical for every representable
        // lifetime — floor(now/1000) + s and floor((now + 1000s)/1000) are the same integer —
        // and only the wrapping and negative cases change, which is the whole row.
        put("expires_at", JsonPrimitive(CredentialExpiry.expiryFromNowMs(nowMs, tokens.expiresIn) / MS_PER_S))
        put("scope", JsonPrimitive(tokens.scope))
        put("token_type", JsonPrimitive(tokens.tokenType))
        put(F_EXPIRES_IN, JsonPrimitive(tokens.expiresIn))
    }

    /**
     * Plan-tier 401s are entitlement rejections, NOT token expiry — a refresh will not fix them.
     * KimiAuthProvider uses this to veto the transport's otherwise-correct single refresh on 401.
     */
    public fun isPlanTierRejection(body: String): Boolean {
        val lower = body.lowercase()
        return lower.contains("current subscription does not have access") ||
            lower.contains("supports only kimi-k3 up to 256k")
    }

    // JsonNull IS a JsonPrimitive with content "null"; every string extraction must filter it.
    internal fun jsonObjectOrEmpty(el: JsonElement): JsonObject =
        el as? JsonObject ?: JsonObject(emptyMap())

    internal fun parseSnapshot(
        authPath: Path,
        synthesizeExpiry: KimiAuthStore.SynthesizeExpiry,
        // Audit, Nov 9, 2026: read through the login's renewal (TokenRenewal.text), which serves a renewed document
        // whose write failed in the file's place until it is written.
        text: CredentialText,
    ): KimiAuthStore.Snapshot? {
        // DR-59: the read IS the absence probe (the old exists() pre-gate read an inaccessible
        // file as logged-out). Genuine absence returns null; anything else throws into the
        // caller's wrapper (readSnapshot's classified null, the exchange paths' ReadFailed).
        val raw = Cancellables.runCatchingCancellable { text.read() }
            .getOrElse { failure ->
                val genuinelyAbsent = failure is java.nio.file.NoSuchFileException &&
                    !Files.exists(authPath, java.nio.file.LinkOption.NOFOLLOW_LINKS)
                if (genuinelyAbsent) return null
                throw failure
            }
        val obj = jsonObjectOrEmpty(kimiJson.parseToJsonElement(raw))
        val access = JsonScalars.str(obj, "access_token") ?: return null
        return KimiAuthStore.Snapshot(
            access = access,
            refresh = JsonScalars.str(obj, "refresh_token"),
            expiresAtS = JsonScalars.long(obj, "expires_at")
                ?: synthesizeExpiry(Files.getLastModifiedTime(authPath).toMillis()),
            expiresInS = JsonScalars.long(obj, "expires_in") ?: 0L,
        )
    }
}

internal const val MS_PER_S: Long = 1000

// FILE SCOPE ON PURPOSE: one configured Json parser shared by every call. As a member it would be
// rebuilt per KimiOAuth construction, and the device-flow callers construct one per poll tick.
internal val kimiJson: Json = Json { ignoreUnknownKeys = true }
