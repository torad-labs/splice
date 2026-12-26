// NEW: kimi OAuth wire-contract pins — device flow endpoints, the exact form bodies (incl. the
// percent-encoded device-code grant_type), device-authorization parse defaults + interval clamp,
// the flat auth-file mapping (field-for-field, rotation-required), and plan-tier 401 classification.
// A constant drift here is a test failure, not a silent broken login.
package splice.provider.kimi

import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import splice.core.auth.SYNTHETIC_EXPIRY_TTL_MS

class KimiOAuthTest {

    private val oauth = KimiOAuth()
    private val cid = "17e5f671-d194-4dfb-9706-5516cb48c098"

    // Oct 10, 2026: the override carries the refresh token, so it may name a stand-in on this machine and no other
    // host.
    @Test
    fun `host is overridable to this machine, trimmed, and kept on Kimi for any other host`() {
        val local: (String) -> String? = { if (it == "KIMI_OAUTH_HOST") "http://127.0.0.1:31990/" else null }
        assertEquals("http://127.0.0.1:31990", KimiOAuthEndpoints.host(local))
        assertEquals("http://127.0.0.1:31990/api/oauth/token", KimiOAuthEndpoints.tokenUrl(local))
        assertEquals(
            "http://127.0.0.1:31990/api/oauth/device_authorization",
            KimiOAuthEndpoints.deviceAuthorizationUrl(local),
        )
        val remote: (String) -> String? = { if (it == "KIMI_OAUTH_HOST") "https://auth.example.test/" else null }
        assertEquals("https://auth.kimi.com/api/oauth/token", KimiOAuthEndpoints.tokenUrl(remote))
        assertEquals(INTERNATIONAL_DEVICE_URL, KimiOAuthEndpoints.deviceAuthorizationUrl(remote))
    }

    // Dec 9, 2026: auth.kimi.com answers a device code with a www.kimi.com link, the sign-in page for mainland
    // China, and auth.kimi.ai with a www.kimi.ai one. Mutant: ask auth.kimi.com again, and every `splice login kimi`
    // outside China opens the wrong page.
    @Test
    fun `a sign-in asks kimi ai for its device code and still polls and refreshes the token at kimi com`() {
        val unset: (String) -> String? = { null }
        assertEquals("https://auth.kimi.ai", KimiOAuthEndpoints.signInHost(unset))
        assertEquals(INTERNATIONAL_DEVICE_URL, KimiOAuthEndpoints.deviceAuthorizationUrl(unset))
        assertEquals("https://auth.kimi.com", KimiOAuthEndpoints.host(unset))
        assertEquals("https://auth.kimi.com/api/oauth/token", KimiOAuthEndpoints.tokenUrl(unset))
    }

    // Mutant: let the variable move the token URL too, and a credential issued before this change refreshes at a
    // host it never used.
    @Test
    fun `naming one of Kimi's own hosts picks the sign-in page and never moves the token URL`() {
        for (named in listOf("https://auth.kimi.com", "https://auth.kimi.com/", " https://auth.kimi.com ")) {
            val china: (String) -> String? = { if (it == "KIMI_OAUTH_HOST") named else null }
            assertEquals(
                "https://auth.kimi.com/api/oauth/device_authorization",
                KimiOAuthEndpoints.deviceAuthorizationUrl(china),
                named,
            )
            assertEquals("https://auth.kimi.com/api/oauth/token", KimiOAuthEndpoints.tokenUrl(china), named)
        }
        val international: (String) -> String? = { if (it == "KIMI_OAUTH_HOST") "https://auth.kimi.ai" else null }
        assertEquals(INTERNATIONAL_DEVICE_URL, KimiOAuthEndpoints.deviceAuthorizationUrl(international))
        assertEquals("https://auth.kimi.com/api/oauth/token", KimiOAuthEndpoints.tokenUrl(international))
    }

    // The device-code request carries the device identity and the poll carries the code that becomes a token, so a
    // name that only resembles Kimi's is refused like any other host. Mutant: match on a prefix or on the host alone.
    @Test
    fun `an address that only resembles one of Kimi's hosts is not Kimi's`() {
        val lookalikes = listOf(
            "http://auth.kimi.com",
            "https://auth.kimi.com:8443",
            "https://auth.kimi.com.example.test",
            "https://auth.kimi.com@example.test",
            "https://auth.kimi.ai/elsewhere",
            "https://AUTH.KIMI.AI.example.test",
        )
        for (named in lookalikes) {
            val env: (String) -> String? = { if (it == "KIMI_OAUTH_HOST") named else null }
            assertEquals(INTERNATIONAL_DEVICE_URL, KimiOAuthEndpoints.deviceAuthorizationUrl(env), named)
            assertEquals("https://auth.kimi.com/api/oauth/token", KimiOAuthEndpoints.tokenUrl(env), named)
        }
    }

    @Test
    fun `device authorization form is client_id only with no scope`() {
        assertEquals("client_id=$cid", oauth.kimiDeviceAuthorizationForm())
        assertFalse(oauth.kimiDeviceAuthorizationForm().contains("scope"))
    }

    @Test
    fun `token poll form carries client_id, device_code and percent-encoded grant_type`() {
        assertEquals(
            "client_id=$cid&device_code=DEV123&grant_type=urn%3Aietf%3Aparams%3Aoauth%3Agrant-type%3Adevice_code",
            oauth.kimiTokenPollForm("DEV123"),
        )
    }

    @Test
    fun `refresh form carries client_id, grant and refresh_token`() {
        assertEquals(
            "client_id=$cid&grant_type=refresh_token&refresh_token=my-rt",
            oauth.kimiRefreshForm("my-rt"),
        )
    }

    @Test
    fun `device authorization parse applies defaults and clamps interval`() {
        val full = oauth.parseKimiDeviceAuthorization(
            """{"user_code":"WXYZ-1234","device_code":"dev-abc",
                "verification_uri":"https://kimi.com/device",
                "verification_uri_complete":"https://kimi.com/device?code=WXYZ-1234",
                "expires_in":600,"interval":8}""",
        )
        assertEquals("WXYZ-1234", full.userCode)
        assertEquals("dev-abc", full.deviceCode)
        assertEquals("https://kimi.com/device", full.verificationUri)
        assertEquals("https://kimi.com/device?code=WXYZ-1234", full.verificationUriComplete)
        assertEquals(600L, full.expiresInS)
        assertEquals(8L, full.intervalS)

        // defaults: expires_in -> 1800, interval -> 5
        val defaults = oauth.parseKimiDeviceAuthorization("""{"user_code":"A","device_code":"b"}""")
        assertEquals(1800L, defaults.expiresInS)
        assertEquals(5L, defaults.intervalS)

        // interval clamp: 0 -> 1
        val clamped = oauth.parseKimiDeviceAuthorization("""{"user_code":"A","device_code":"b","interval":0}""")
        assertEquals(1L, clamped.intervalS)
    }

    @Test
    fun `token response maps to the flat kimi-cli auth file field-for-field`() {
        val body =
            """{"access_token":"at","refresh_token":"rt","expires_in":3600,"scope":"coding","token_type":"Bearer"}"""
        val obj = oauth.kimiAuthJson(requireNotNull(oauth.parseKimiTokens(body)), nowMs = 5000L)
        assertEquals("at", obj["access_token"]?.jsonPrimitive?.content)
        assertEquals("rt", obj["refresh_token"]?.jsonPrimitive?.content)
        assertEquals("3605", obj["expires_at"]?.jsonPrimitive?.content) // 5000/1000 + 3600
        assertEquals("coding", obj["scope"]?.jsonPrimitive?.content)
        assertEquals("Bearer", obj["token_type"]?.jsonPrimitive?.content)
        assertEquals("3600", obj["expires_in"]?.jsonPrimitive?.content)
    }

    // DR-177, the seconds-domain twin. kimi writes unix SECONDS, so this site never multiplied and
    // looked safe — but now/1000 + expires_in wraps just as readily, and the file's expires_at then
    // sits in the past forever. The unit is why the shared conversion is divided back down here
    // rather than skipped; the arm above pins that the ordinary case is byte-identical.
    @Test
    fun `an absurd expires_in cannot persist an expires_at in the past`() {
        val absurd = Long.MAX_VALUE - 1
        val body = """{"access_token":"at","refresh_token":"rt","expires_in":$absurd}"""
        val obj = oauth.kimiAuthJson(requireNotNull(oauth.parseKimiTokens(body)), nowMs = 5000L)
        val expiresAt = obj["expires_at"]!!.jsonPrimitive.content.toLong()
        assertTrue(expiresAt > 5L, "a wrapped expires_at reads as already-expired forever: got $expiresAt")
        assertEquals(
            (5000L + SYNTHETIC_EXPIRY_TTL_MS) / 1000,
            expiresAt,
            "an unusable lifetime takes the synthesized ceiling, in this file's SECONDS",
        )
    }

    @Test
    fun `scope defaults empty and token_type defaults Bearer when absent`() {
        val body = """{"access_token":"at","refresh_token":"rt","expires_in":100}"""
        val obj = oauth.kimiAuthJson(requireNotNull(oauth.parseKimiTokens(body)), nowMs = 0L)
        assertEquals("", obj["scope"]?.jsonPrimitive?.content)
        assertEquals("Bearer", obj["token_type"]?.jsonPrimitive?.content)
    }

    @Test
    fun `neither login nor refresh can use a partial rotation`() {
        assertNull(oauth.parseKimiTokens("""{"access_token":"at","refresh_token":null,"expires_in":3600}"""))
        assertNull(oauth.parseKimiTokens("""{"access_token":"at","refresh_token":"rt","expires_in":"invalid"}"""))
        assertNull(oauth.parseKimiTokens("[]"))
    }

    @Test
    fun `the throwing credential API still identifies the missing field`() {
        val incomplete = mapOf(
            "access_token" to """{"refresh_token":"rt","expires_in":3600}""",
            "refresh_token" to """{"access_token":"at","expires_in":3600}""",
            "expires_in" to """{"access_token":"at","refresh_token":"rt"}""",
        )
        for ((field, body) in incomplete) {
            assertNull(oauth.parseKimiTokens(body))
            val failure = assertThrows(IllegalStateException::class.java) {
                oauth.kimiAuthJsonFromTokenResponse(body, nowMs = 0L)
            }
            assertEquals("kimi token response missing $field", failure.message)
        }
    }

    @Test
    fun `plan-tier rejection recognises entitlement bodies and rejects token-expiry bodies`() {
        assertTrue(
            oauth.isPlanTierRejection("""{"error":{"message":"Your current subscription does not have access"}}"""),
        )
        assertTrue(oauth.isPlanTierRejection("This plan supports only kimi-k3 up to 256K context"))
        assertFalse(
            oauth.isPlanTierRejection("""{"error":{"type":"authentication_error","message":"invalid token"}}"""),
        )
        assertFalse(oauth.isPlanTierRejection("expired_token"))
    }
}

private const val INTERNATIONAL_DEVICE_URL = "https://auth.kimi.ai/api/oauth/device_authorization"
