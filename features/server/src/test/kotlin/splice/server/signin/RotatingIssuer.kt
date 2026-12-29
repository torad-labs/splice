// An OpenID Connect provider on loopback for the tests of how the server follows its signing keys and reads its
// answers (docs/specs/server-mode.md, F2): a discovery document, a JWKS, and a token endpoint that answers any code
// with an RS256 ID token for one person. The test replaces or withdraws the published key, pads the token answer and
// sets its status.
package splice.server.signin

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import java.math.BigInteger
import java.net.InetSocketAddress
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.interfaces.RSAPublicKey
import java.util.Base64

internal class RotatingIssuer : AutoCloseable {
    val clientId = "splice-team"

    /** How many bytes of filler the token answer carries beside its ID token. */
    @Volatile
    var padding = 0

    /** The status the token endpoint answers with. */
    @Volatile
    var tokenStatus = HTTP_OK

    // The key ID tokens are signed with, and the key and id the JWKS publishes: the same until the test parts them.
    @Volatile
    private var signing = rsaPair()

    @Volatile
    private var published = signing

    @Volatile
    private var publishedKid = SIGNING_KID

    private val base64 = Base64.getUrlEncoder().withoutPadding()
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        createContext("/") { exchange -> exchange.use { answer(it) } }
        start()
    }

    val url: String = "http://127.0.0.1:${server.address.port}"

    /** The provider signs with new key material from now on, and publishes it under the id the old one had. */
    fun replaceKey() {
        signing = rsaPair()
        published = signing
    }

    /** The provider withdraws its key: it publishes another under another id, and tokens signed with the old one still
     *  arrive. */
    fun withdrawKey() {
        published = rsaPair()
        publishedKid = "rotating-2"
    }

    override fun close() {
        server.stop(0)
    }

    private fun answer(exchange: HttpExchange) {
        exchange.requestBody.use { it.readBytes() }
        val (status, body) = when (exchange.requestURI.path) {
            "/.well-known/openid-configuration" -> HTTP_OK to discovery()
            "/jwks" -> HTTP_OK to jwks()
            else -> tokenStatus to token()
        }
        val bytes = body.toByteArray()
        exchange.responseHeaders.add("Content-Type", "application/json")
        exchange.sendResponseHeaders(status, bytes.size.toLong())
        exchange.responseBody.use { it.write(bytes) }
    }

    private fun discovery(): String = buildJsonObject {
        put("issuer", url)
        put("authorization_endpoint", "$url/authorize")
        put("token_endpoint", "$url/token")
        put("jwks_uri", "$url/jwks")
    }.toString()

    private fun jwks(): String = buildJsonObject {
        val key = published.public as RSAPublicKey
        putJsonArray("keys") {
            addJsonObject {
                put("kty", "RSA")
                put("kid", publishedKid)
                put("use", "sig")
                put("n", unsigned(key.modulus))
                put("e", unsigned(key.publicExponent))
            }
        }
    }.toString()

    private fun token(): String = buildJsonObject {
        put("id_token", idToken())
        put("filler", "x".repeat(padding))
    }.toString()

    private fun idToken(): String {
        val claims = buildJsonObject {
            put("iss", url)
            put("aud", clientId)
            put("email", ROTATING_EMAIL)
            put("email_verified", true)
            put("nonce", ROTATING_NONCE)
            put("exp", FAR_FUTURE_EPOCH_SECONDS)
        }
        val head = base64.encodeToString("""{"alg":"RS256","kid":"$SIGNING_KID","typ":"JWT"}""".toByteArray())
        val signed = "$head.${base64.encodeToString(claims.toString().toByteArray())}"
        val signature = Signature.getInstance("SHA256withRSA").run {
            initSign(signing.private)
            update(signed.toByteArray())
            sign()
        }
        return "$signed.${base64.encodeToString(signature)}"
    }

    /** [n] as JWK writes it: its unsigned big-endian bytes, base64url. */
    private fun unsigned(n: BigInteger): String =
        base64.encodeToString(n.toByteArray().dropWhile { it == 0.toByte() }.toByteArray())

    private fun rsaPair(): KeyPair =
        KeyPairGenerator.getInstance("RSA").apply { initialize(RSA_BITS) }.generateKeyPair()
}

/** Whom every ID token of [RotatingIssuer] names, and the nonce it carries. */
internal const val ROTATING_EMAIL = "rae@team.example"
internal const val ROTATING_NONCE = "nonce-of-the-rotating-issuer"

private const val SIGNING_KID = "rotating-1"
private const val RSA_BITS = 2048

// The year 2100: the tests set the server's clock, and no token of theirs is to expire on it.
private const val FAR_FUTURE_EPOCH_SECONDS = 4_102_444_800L
private const val HTTP_OK = 200
