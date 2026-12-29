// An OpenID Connect provider on loopback for the tests of what an ID token must say (docs/specs/server-mode.md, F2):
// a discovery document, a JWKS, and a token endpoint that answers any code with an RS256 ID token for one person,
// whose audience and authorized party the test sets.
package splice.server.signin

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import java.math.BigInteger
import java.net.InetSocketAddress
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.interfaces.RSAPublicKey
import java.time.Instant
import java.util.Base64

internal class ClaimsIssuer : AutoCloseable {
    val clientId = "splice-team"

    /** The `aud` of the next ID token. */
    @Volatile
    var audience: JsonElement = JsonPrimitive(clientId)

    /** The `azp` of the next ID token; none when null. */
    @Volatile
    var party: String? = null

    private val pair = KeyPairGenerator.getInstance("RSA").apply { initialize(RSA_BITS) }.generateKeyPair()
    private val base64 = Base64.getUrlEncoder().withoutPadding()
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        createContext("/") { exchange -> exchange.use { answer(it) } }
        start()
    }

    val url: String = "http://127.0.0.1:${server.address.port}"

    override fun close() {
        server.stop(0)
    }

    private fun answer(exchange: HttpExchange) {
        exchange.requestBody.use { it.readBytes() }
        val body = when (exchange.requestURI.path) {
            "/.well-known/openid-configuration" -> discovery()
            "/jwks" -> jwks()
            else -> buildJsonObject { put("id_token", idToken()) }.toString()
        }
        val bytes = body.toByteArray()
        exchange.responseHeaders.add("Content-Type", "application/json")
        exchange.sendResponseHeaders(HTTP_OK, bytes.size.toLong())
        exchange.responseBody.use { it.write(bytes) }
    }

    private fun discovery(): String = buildJsonObject {
        put("issuer", url)
        put("authorization_endpoint", "$url/authorize")
        put("token_endpoint", "$url/token")
        put("jwks_uri", "$url/jwks")
    }.toString()

    private fun jwks(): String = buildJsonObject {
        val key = pair.public as RSAPublicKey
        putJsonArray("keys") {
            addJsonObject {
                put("kty", "RSA")
                put("kid", KID)
                put("use", "sig")
                put("n", unsigned(key.modulus))
                put("e", unsigned(key.publicExponent))
            }
        }
    }.toString()

    private fun idToken(): String {
        val claims = buildJsonObject {
            put("iss", url)
            put("aud", audience)
            party?.let { put("azp", it) }
            put("email", SIGNED_IN_EMAIL)
            put("email_verified", true)
            put("nonce", SIGNIN_NONCE)
            put("exp", Instant.now().epochSecond + TOKEN_LIFE_SECONDS)
        }
        val head = base64.encodeToString("""{"alg":"RS256","kid":"$KID","typ":"JWT"}""".toByteArray())
        val signed = "$head.${base64.encodeToString(claims.toString().toByteArray())}"
        val signature = Signature.getInstance("SHA256withRSA").run {
            initSign(pair.private)
            update(signed.toByteArray())
            sign()
        }
        return "$signed.${base64.encodeToString(signature)}"
    }

    /** [n] as JWK writes it: its unsigned big-endian bytes, base64url. */
    private fun unsigned(n: BigInteger): String =
        base64.encodeToString(n.toByteArray().dropWhile { it == 0.toByte() }.toByteArray())
}

/** Whom every ID token of [ClaimsIssuer] names, and the nonce it carries. */
internal const val SIGNED_IN_EMAIL = "dana@team.example"
internal const val SIGNIN_NONCE = "nonce-of-this-sign-in"

private const val KID = "claims-1"
private const val RSA_BITS = 2048
private const val TOKEN_LIFE_SECONDS = 3_600L
private const val HTTP_OK = 200
