package splice.oauth

import com.sun.net.httpserver.HttpServer
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import splice.provider.kimi.KimiOAuth
import java.net.InetSocketAddress
import java.nio.file.Path

/** Replaces browser process creation entirely; false also exercises the manual-URL fallback. */
internal class RecordingBrowserOpener : BrowserOpener {
    val urls = mutableListOf<String>()

    override fun open(url: String): Boolean {
        urls.add(url)
        return false
    }
}

/** What a loopback device-flow provider answers beside the token. [complete] is the link that carries the code, as Kimi
 *  and Meta send it, or "" for a provider that sends none; [status] is the token poll's. The interval of 0 and the
 *  short expiry let the poll run once with neither under test; an injected waiter makes the interval a no-op
 *  regardless. */
internal data class DeviceAnswers(
    val userCode: String = "ABCD-EFGH",
    val complete: String = "",
    val status: Int = 200,
    val expiresIn: Long = 30,
    val interval: Long = 0,
)

/** A loopback device-flow provider: a valid device authorization, then [tokenBody] on poll. The test stops it. */
internal fun deviceProvider(tokenBody: String, answers: DeviceAnswers = DeviceAnswers()): HttpServer {
    val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    server.createContext("/device") { ex ->
        val body = """
            {"user_code":"${answers.userCode}","device_code":"dev-code",
             "verification_uri":"http://127.0.0.1:${server.address.port}/verify",
             "verification_uri_complete":"${answers.complete}",
             "expires_in":${answers.expiresIn},"interval":${answers.interval}}
        """.trimIndent().toByteArray()
        ex.sendResponseHeaders(200, body.size.toLong())
        ex.responseBody.use { it.write(body) }
    }
    server.createContext("/token") { ex ->
        val body = tokenBody.toByteArray()
        ex.sendResponseHeaders(answers.status, body.size.toLong())
        ex.responseBody.use { it.write(body) }
    }
    server.start()
    return server
}

/** A device login at [server] in Kimi's own forms, with the permissive token mapping the affected providers use. */
internal fun deviceSpec(
    server: HttpServer,
    authPath: Path,
    account: OAuthLoginAccount? = null,
    afterPersist: DeviceLoginFinalizer = DeviceLoginFinalizer { _, _ -> },
): DeviceLoginSpec {
    val oauth = KimiOAuth()
    return DeviceLoginSpec(
        head = "probe",
        client = DeviceClient(id = "cid", headers = emptyMap()),
        deviceAuth = DeviceAuthEndpoint(
            url = "http://127.0.0.1:${server.address.port}/device",
            form = DeviceAuthForm { oauth.kimiDeviceAuthorizationForm(it) },
            parse = DeviceAuthParse { body ->
                val parsed = oauth.parseKimiDeviceAuthorization(body)
                DeviceAuthorization(
                    userCode = parsed.userCode,
                    deviceCode = parsed.deviceCode,
                    verificationUri = parsed.verificationUri,
                    verificationUriComplete = parsed.verificationUriComplete,
                    expiresInS = parsed.expiresInS,
                    intervalS = parsed.intervalS,
                )
            },
        ),
        tokenEndpoint = DeviceTokenEndpoint(
            url = "http://127.0.0.1:${server.address.port}/token",
            pollForm = TokenPollForm { code, id -> oauth.kimiTokenPollForm(code, id) },
            // An absent token becomes "".
            toAuthJson = { body ->
                val token = Regex(""""access_token"\s*:\s*"([^"]*)"""").find(body)?.groupValues?.get(1).orEmpty()
                AuthJsonResult.Credential(buildJsonObject { put("access_token", JsonPrimitive(token)) })
            },
        ),
        authPath = authPath,
        account = account,
        afterPersist = afterPersist,
    )
}
