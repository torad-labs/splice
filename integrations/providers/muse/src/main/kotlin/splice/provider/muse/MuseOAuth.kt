// NEW: Muse device OAuth wire constants, forms, and response contracts.
package splice.provider.muse

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import splice.core.json.SpliceJson
import splice.core.util.EnvReader
import splice.core.util.FormEncoding
import splice.core.util.HandledFailures
import splice.core.util.JsonScalars
import splice.core.util.LoopbackOverride
import java.net.URI

internal object MuseOAuthEndpoints {
    public const val CLIENT_ID: String = "1031625952748946"
    public const val DEVICE_CODE_GRANT_TYPE: String = "urn:ietf:params:oauth:grant-type:device_code"
    public const val DEVICE_AUTHORIZATION_URL: String = "https://auth.meta.com/oidc/device/authorization/"
    public const val TOKEN_URL: String = "https://auth.meta.com/oidc/device/token/"
    public const val KEY_URL: String = "https://api.meta.ai/muse-code/key"
    public const val DEFAULT_EXPIRES_IN_S: Long = 600L
    public const val DEFAULT_INTERVAL_S: Long = 5L
    public const val MIN_INTERVAL_S: Long = 1L

    public fun deviceAuthorizationUrl(env: EnvReader): String =
        LoopbackOverride.url(env, "MUSE_OAUTH_DEVICE_AUTHORIZATION_URL", DEVICE_AUTHORIZATION_URL)

    public fun tokenUrl(env: EnvReader): String =
        LoopbackOverride.url(env, "MUSE_OAUTH_TOKEN_URL", TOKEN_URL)

    public fun keyUrl(env: EnvReader): String =
        LoopbackOverride.url(env, "MUSE_OAUTH_KEY_URL", KEY_URL)
}

/** Parsed Muse device-authorization response. */
internal data class MuseDeviceAuthorization(
    public val userCode: String,
    public val deviceCode: String,
    public val verificationUri: String,
    public val verificationUriComplete: String,
    public val expiresInS: Long,
    public val intervalS: Long,
)

/** Muse OAuth wire helpers and strict subscription-key response classification. */
internal class MuseOAuth {
    private val trustedActionHosts = setOf(
        "meta.ai",
        "www.meta.ai",
        "api.meta.ai",
        "auth.meta.com",
        "meta.com",
        "www.meta.com",
    )

    public fun museDeviceAuthorizationForm(clientId: String = MuseOAuthEndpoints.CLIENT_ID): String =
        FormEncoding.formEncode("client_id" to clientId)

    public fun museTokenPollForm(
        deviceCode: String,
        clientId: String = MuseOAuthEndpoints.CLIENT_ID,
    ): String = FormEncoding.formEncode(
        "client_id" to clientId,
        "device_code" to deviceCode,
        "grant_type" to MuseOAuthEndpoints.DEVICE_CODE_GRANT_TYPE,
    )

    public fun parseMuseDeviceAuthorization(responseBody: String): MuseDeviceAuthorization {
        val obj = parseObject(responseBody)
            ?: throw IllegalArgumentException("muse device authorization response was not JSON")
        val userCode = JsonScalars.strIfString(obj["user_code"])
        val deviceCode = JsonScalars.strIfString(obj["device_code"])
        require(userCode.isNotBlank() && deviceCode.isNotBlank()) {
            "muse device authorization response missing user_code or device_code"
        }
        return MuseDeviceAuthorization(
            userCode = userCode,
            deviceCode = deviceCode,
            verificationUri = JsonScalars.strIfString(obj["verification_uri"]),
            verificationUriComplete = JsonScalars.strIfString(obj["verification_uri_complete"]),
            expiresInS = JsonScalars.long(obj, "expires_in") ?: MuseOAuthEndpoints.DEFAULT_EXPIRES_IN_S,
            intervalS = maxOf(
                MuseOAuthEndpoints.MIN_INTERVAL_S,
                JsonScalars.long(obj, "interval") ?: MuseOAuthEndpoints.DEFAULT_INTERVAL_S,
            ),
        )
    }

    /** The device-token success value; token_type is tolerated and no refresh/expiry fields exist. */
    public fun parseMuseAccessToken(responseBody: String): String? =
        parseMuseTokenResponse(responseBody)?.let { JsonScalars.strIfString(it["access_token"]) }

    /** The whole device-token answer; null unless it is an object with a nonblank access token. */
    internal fun parseMuseTokenResponse(responseBody: String): JsonObject? =
        parseObject(responseBody)?.takeIf { JsonScalars.strIfString(it["access_token"]).isNotBlank() }

    public fun parseMuseKeyResponse(responseBody: String): MuseMintAttempt {
        val obj = parseObject(responseBody) ?: return MuseMintAttempt.Denied("malformed key response")
        val subscription = subscriptionState(obj)
            ?: return MuseMintAttempt.Denied("key response missing subscription state")
        val actionUrl = actionUrl(obj)
        val paymentBlocked = !subscription.first || subscription.second
        return if (paymentBlocked) {
            MuseMintAttempt.SubscriptionRequired(safeActionOrigin(actionUrl))
        } else {
            JsonScalars.strIfString(obj["api_key"])
                .takeIf(String::isNotBlank)
                ?.let { MuseMintAttempt.Granted(MuseSubscriptionKey(it, obj)) }
                ?: MuseMintAttempt.Denied("key response missing api_key")
        }
    }

    /** The body as a JSON object; null for a non-JSON one, which every caller names (a thrown error, Denied, or a
     *  token persistIfSignedIn refuses). */
    private fun parseObject(responseBody: String): JsonObject? = try {
        museJson.parseToJsonElement(responseBody) as? JsonObject
    } catch (failure: IllegalArgumentException) {
        HandledFailures.record("muse.oauth.parse_response", failure)
        null
    }

    private fun subscriptionState(obj: JsonObject): Pair<Boolean, Boolean>? =
        strictBoolean(obj, "is_subs_active")?.let { active ->
            strictBoolean(obj, "require_payment")?.let { requiresPayment -> active to requiresPayment }
        }

    private fun strictBoolean(obj: JsonObject, field: String): Boolean? {
        val value = obj[field] as? JsonPrimitive ?: return null
        return value.takeUnless(JsonPrimitive::isString)?.booleanOrNull
    }

    private fun actionUrl(obj: JsonObject): String? =
        JsonScalars.strIfString(obj["action_url"]).takeIf(String::isNotBlank)
            ?: JsonScalars.strIfString(obj["require_payment_action_url"]).takeIf(String::isNotBlank)

    public fun isPlanTierRejection(body: String): Boolean =
        body.lowercase().contains("plan limit")

    private fun uriOrNull(text: String): URI? = try {
        URI.create(text)
    } catch (failure: IllegalArgumentException) {
        HandledFailures.record("muse.oauth.parse_uri", failure)
        null
    }

    internal fun safeActionOrigin(raw: String?): String? {
        // An origin that does not parse is untrusted, which is the safe answer.
        val uri = raw?.let(::uriOrNull) ?: return null
        val host = uri.host?.lowercase() ?: return null
        val trustedHttps = uri.scheme.equals("https", ignoreCase = true) && host in trustedActionHosts
        val standardAuthority = uri.rawUserInfo == null && uri.port == -1
        return if (trustedHttps && standardAuthority) "https://$host/" else null
    }
}

internal val museJson: Json = SpliceJson.ignoreUnknown
