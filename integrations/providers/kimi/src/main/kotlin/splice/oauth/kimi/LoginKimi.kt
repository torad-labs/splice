// NEW: Moonshot / Kimi RFC-8628 device-login spec. Split from
// LoginCommand.kt so that file is not billed for three vendor OAuth
// surfaces at once (concentration HIGH, 2026-08-19). Status table lives
// on StatusTable (V4-21); this file keeps only the device-login spec.
package splice.oauth.kimi

import splice.core.topology.AuthKind
import splice.core.util.EnvReader
import splice.oauth.AuthJsonResult
import splice.oauth.DeviceAuthEndpoint
import splice.oauth.DeviceAuthForm
import splice.oauth.DeviceAuthParse
import splice.oauth.DeviceAuthorization
import splice.oauth.DeviceClient
import splice.oauth.DeviceLoginSpec
import splice.oauth.DeviceTokenEndpoint
import splice.oauth.OAuthLoginReservation
import splice.oauth.TokenPollForm
import splice.provider.kimi.KimiDeviceIdentity
import splice.provider.kimi.KimiOAuth
import splice.provider.kimi.KimiOAuthEndpoints
import java.nio.file.Path

public class LoginKimi {

    private val oauth = KimiOAuth()
    private val env: EnvReader = EnvReader(System::getenv)
    private val loginReservations = OAuthLoginReservation()

    public fun spec(head: String, authPath: Path, label: String? = null): DeviceLoginSpec =
        loginReservations.withReservedAccount(
            kind = AuthKind.KimiOAuth,
            authPath = authPath,
            label = label,
            releaseOp = "oauth.kimi.release_reservation",
        ) { account ->
            DeviceLoginSpec(
                head = head,
                client = DeviceClient(
                    id = KimiOAuthEndpoints.CLIENT_ID,
                    headers = KimiDeviceIdentity().headers(),
                ),
                deviceAuth = DeviceAuthEndpoint(
                    url = KimiOAuthEndpoints.deviceAuthorizationUrl(env),
                    form = DeviceAuthForm { oauth.kimiDeviceAuthorizationForm(it) },
                    parse = DeviceAuthParse(::deviceAuth),
                ),
                tokenEndpoint = DeviceTokenEndpoint(
                    url = KimiOAuthEndpoints.tokenUrl(env),
                    pollForm = TokenPollForm { code, id -> oauth.kimiTokenPollForm(code, id) },
                    toAuthJson = ::authJson,
                ),
                authPath = authPath,
                account = account,
            )
        }

    private fun authJson(body: String): AuthJsonResult {
        val tokens = oauth.parseKimiTokens(body)
            ?: return AuthJsonResult.Refused("token endpoint returned incomplete kimi credentials; NOT signed in")
        return AuthJsonResult.Credential(oauth.kimiAuthJson(tokens, System.currentTimeMillis()))
    }

    private fun deviceAuth(body: String): DeviceAuthorization {
        val parsed = oauth.parseKimiDeviceAuthorization(body)
        return DeviceAuthorization(
            userCode = parsed.userCode,
            deviceCode = parsed.deviceCode,
            verificationUri = parsed.verificationUri,
            verificationUriComplete = parsed.verificationUriComplete,
            expiresInS = parsed.expiresInS,
            intervalS = parsed.intervalS,
        )
    }
}
