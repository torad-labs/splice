// NEW: Moonshot / Kimi RFC-8628 device-login spec. Split from
// LoginCommand.kt so that file is not billed for three vendor OAuth
// surfaces at once (concentration HIGH, 2026-08-19). Status table lives
// on StatusTable (V4-21); this file keeps only the device-login spec.
package splice.oauth.kimi

import splice.core.topology.AuthKind
import splice.core.util.Cancellables
import splice.core.util.EnvReader
import splice.core.util.HandledFailures
import splice.oauth.AUTO
import splice.oauth.DeviceAuthEndpoint
import splice.oauth.DeviceAuthForm
import splice.oauth.DeviceAuthParse
import splice.oauth.DeviceAuthorization
import splice.oauth.DeviceClient
import splice.oauth.DeviceLoginSpec
import splice.oauth.DeviceTokenEndpoint
import splice.oauth.OAuthAccountFiles
import splice.oauth.OAuthLoginAccount
import splice.oauth.OAuthLoginReservation
import splice.oauth.TokenPollForm
import splice.provider.kimi.KimiDeviceIdentity
import splice.provider.kimi.KimiOAuth
import splice.provider.kimi.KimiOAuthEndpoints
import java.nio.file.Path

public class LoginKimi {

    private val oauth = KimiOAuth()
    private val env: EnvReader = EnvReader(System::getenv)
    private val accountFiles = OAuthAccountFiles()
    private val loginReservations = OAuthLoginReservation()

    public fun spec(head: String, authPath: Path, label: String? = null): DeviceLoginSpec {
        val planned = accountFiles.loginAccount(AuthKind.KimiOAuth, authPath, label)
        val poolDir = accountFiles.poolDir(AuthKind.KimiOAuth, authPath)
        val reservation = when {
            planned.primary -> null
            label == AUTO -> loginReservations.reserveOrdinal(AuthKind.KimiOAuth, poolDir)
            else -> loginReservations.reserveLabel(poolDir, requireNotNull(planned.label))
        }
        val account = if (label == AUTO) {
            planned.withReservedLabel(requireNotNull(reservation).label)
        } else {
            planned
        }
        var handedOff = false
        try {
            reservation?.let(account::holdReservation)
            val identity = KimiDeviceIdentity(deviceIdPath = deviceIdPath(authPath, account))
            val spec = DeviceLoginSpec(
                head = head,
                client = DeviceClient(
                    id = KimiOAuthEndpoints.CLIENT_ID,
                    headers = identity.headers(),
                ),
                deviceAuth = DeviceAuthEndpoint(
                    url = KimiOAuthEndpoints.deviceAuthorizationUrl(env),
                    form = DeviceAuthForm { oauth.kimiDeviceAuthorizationForm(it) },
                    parse = DeviceAuthParse(::deviceAuth),
                ),
                tokenEndpoint = DeviceTokenEndpoint(
                    url = KimiOAuthEndpoints.tokenUrl(env),
                    pollForm = TokenPollForm { code, id -> oauth.kimiTokenPollForm(code, id) },
                    toAuthJson = { body ->
                        oauth.kimiAuthJsonFromTokenResponse(body, System.currentTimeMillis()).toString()
                    },
                ),
                authPath = authPath,
                account = account,
            )
            handedOff = true
            return spec
        } finally {
            if (!handedOff) {
                HandledFailures.recordResult(
                    Cancellables.runCatchingCleanup { reservation?.close() },
                    "oauth.kimi.release_reservation",
                )
            }
        }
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

    private fun deviceIdPath(authPath: Path, account: OAuthLoginAccount): Path = if (account.primary) {
        authPath.resolveSibling("device_id")
    } else {
        val label = requireNotNull(account.resolvedLabel())
        accountFiles.poolDir(account.kind, authPath).resolve("$label-device_id")
    }
}
