// NEW: server mode (docs/specs/server-mode.md, F2). The server's side of a team member's sign-in with the company's
// identity provider: the provider's OpenID Connect discovery document (where a laptop sends the person, where a code
// is traded, where the signing keys are published), its published keys, and the trade of an authorization code for an
// ID token. Only the server holds the client secret, so the laptop brings the code here and never sees it. What the
// provider answers is read here; whether the ID token is to be believed is IdTokens'.
package splice.server.signin

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import splice.core.json.SpliceJson
import splice.core.server.RemoteAnswer
import splice.core.topology.ServerSignin
import splice.core.util.Cancellables
import splice.core.util.FormEncoding
import splice.core.util.HandledFailures
import splice.core.util.JsonScalars
import splice.core.util.SafeFailureText
import splice.core.wire.HttpStatus
import splice.http.HttpClients
import java.io.InputStream
import java.math.BigInteger
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.security.KeyFactory
import java.security.PublicKey
import java.security.spec.InvalidKeySpecException
import java.security.spec.RSAPublicKeySpec
import java.time.Clock
import java.time.Duration
import java.util.Base64

/** Where the provider's discovery document says each part of a sign-in happens. */
internal data class IssuerDoc(val authorizationEndpoint: String, val tokenEndpoint: String, val jwksUri: String)

/** What the server holds to ask the provider with: the client secret, read from the environment at boot. */
internal class SigninClient(val signin: ServerSignin, private val secret: String?) {
    /** The token request's client fields, form-encoded: the id always, and the secret when the provider registered
     *  one. */
    fun fields(): String = FormEncoding.formEncode("client_id" to signin.clientId) +
        secret?.let { "&" + FormEncoding.formEncode("client_secret" to it) }.orEmpty()

    override fun toString(): String = "SigninClient(issuer=${signin.issuer}, secret=<redacted>)"
}

internal class SigninIssuer(
    private val client: SigninClient,
    private val io: CoroutineDispatcher,
    private val clock: Clock = Clock.systemUTC(),
) {
    private val issuer = client.signin.issuer.trim().trimEnd('/')
    private val json = SpliceJson.ignoreUnknown
    private val http: HttpClient = HttpClients().jdk(connectTimeout = Duration.ofMillis(ISSUER_CONNECT_MS))
    private val rsa = KeyFactory.getInstance("RSA")

    @Volatile
    private var doc: IssuerDoc? = null

    @Volatile
    private var keys: Map<String, PublicKey> = emptyMap()

    @Volatile
    private var keysReadAt = 0L

    private val reading = Mutex()

    /** The provider's discovery document, read once and kept; asked again only after a read that failed. */
    suspend fun doc(): RemoteAnswer<IssuerDoc> {
        doc?.let { return RemoteAnswer.Had(it) }
        return get("$issuer$DISCOVERY_PATH").then { body ->
            val read = JsonScalars.objectOrNull(json, body)
            val found = IssuerDoc(
                JsonScalars.str(read, "authorization_endpoint").orEmpty(),
                JsonScalars.str(read, "token_endpoint").orEmpty(),
                JsonScalars.str(read, "jwks_uri").orEmpty(),
            )
            val endpoints = listOf(found.authorizationEndpoint, found.tokenEndpoint, found.jwksUri)
            if (endpoints.any { SigninRedirects.provider(it, issuer) == null }) {
                RemoteAnswer.Refused("the identity provider's discovery did not supply safe OpenID Connect endpoints")
            } else {
                doc = found
                RemoteAnswer.Had(found)
            }
        }
    }

    /** Trades [code] for an ID token at the provider's token endpoint, proving the laptop's PKCE [verifier] and
     *  naming the [redirect] the code was sent to. The provider's error body is never repeated: it may echo what it
     *  was sent. */
    suspend fun trade(code: String, verifier: String, redirect: String): RemoteAnswer<String> {
        val form = FormEncoding.formEncode(
            "grant_type" to "authorization_code",
            "code" to code,
            "redirect_uri" to redirect,
            "code_verifier" to verifier,
        ) + "&" + client.fields()
        return doc().then { posted(it.tokenEndpoint, form) }.then(::idToken)
    }

    /** The provider's signing key [kid] names. A key not yet seen reads the published keys again, at most once a
     *  minute, so a provider that rotated its keys is followed and a caller naming made-up keys costs it nothing. A
     *  key already seen is believed for an hour, then the published keys are read again, so one the provider replaced
     *  or withdrew is not believed for good. One read at a time: callers that find the keys old together wait for the
     *  first one's read and use what it found. A read that fails leaves the keys as they were. */
    suspend fun key(kid: String?): PublicKey? = reading.withLock {
        val age = clock.millis() - keysReadAt
        val keep = if (keyNamed(kid) == null) JWKS_REREAD_MS else JWKS_KEEP_MS
        if (keys.isEmpty() || age >= keep) {
            val read = doc().then { get(it.jwksUri) }
            if (read is RemoteAnswer.Had) {
                keysReadAt = clock.millis()
                keys = published(read.value)
            }
        }
        keyNamed(kid)
    }

    private suspend fun posted(endpoint: String, form: String): RemoteAnswer<IssuerAnswer> {
        val request = request(endpoint) ?: return unaskable()
        return send(
            request.header("content-type", "application/x-www-form-urlencoded")
                .header("accept", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(form))
                .build(),
        )
    }

    /** The provider's error body is not trusted to keep the code or client secret out of a refusal. */
    private fun idToken(answered: IssuerAnswer): RemoteAnswer<String> {
        val body = JsonScalars.objectOrNull(json, answered.body)
        val token = JsonScalars.str(body, "id_token")
        return when {
            answered.status != HttpStatus.OK -> RemoteAnswer.Refused(
                "the identity provider refused the code (HTTP ${answered.status})",
            )
            token == null -> RemoteAnswer.Refused("the identity provider sent no ID token")
            else -> RemoteAnswer.Had(token)
        }
    }

    /** The key [kid] names, or the one key there is when the token names none. */
    private fun keyNamed(kid: String?): PublicKey? = if (kid == null) keys.values.singleOrNull() else keys[kid]

    /** The RSA signing keys of a JWKS document, by key id. */
    private fun published(body: String): Map<String, PublicKey> {
        val listed = JsonScalars.objectOrNull(json, body)?.get("keys") as? JsonArray ?: return emptyMap()
        return listed.mapNotNull { it as? JsonObject }
            .filter { JsonScalars.str(it, "kty") == "RSA" && JsonScalars.str(it, "use") in setOf(null, "sig") }
            .mapNotNull { jwk -> rsaKey(jwk)?.let { (JsonScalars.str(jwk, "kid") ?: "") to it } }
            .toMap()
    }

    /** [jwk]'s RSA public key, or null for one whose numbers are not base64url or not a key. */
    private fun rsaKey(jwk: JsonObject): PublicKey? {
        val n = JsonScalars.str(jwk, "n") ?: return null
        val e = JsonScalars.str(jwk, "e") ?: return null
        val decoder = Base64.getUrlDecoder()
        return try {
            rsa.generatePublic(RSAPublicKeySpec(BigInteger(1, decoder.decode(n)), BigInteger(1, decoder.decode(e))))
        } catch (failure: IllegalArgumentException) {
            HandledFailures.record("signin_issuer.decode_jwk", failure)
            null
        } catch (failure: InvalidKeySpecException) {
            HandledFailures.record("signin_issuer.jwk_key_spec", failure)
            null
        }
    }

    private suspend fun get(uri: String): RemoteAnswer<String> {
        val request = request(uri) ?: return unaskable()
        return when (val sent = send(request.GET().build())) {
            is RemoteAnswer.Refused -> sent
            is RemoteAnswer.Had -> if (sent.value.status == HttpStatus.OK) {
                RemoteAnswer.Had(sent.value.body)
            } else {
                RemoteAnswer.Refused("the identity provider answered HTTP ${sent.value.status}")
            }
        }
    }

    /** A request to [uri] with the answer timeout, or null when [uri] is no address. */
    private fun request(uri: String): HttpRequest.Builder? = try {
        HttpRequest.newBuilder(URI.create(uri)).timeout(Duration.ofMillis(ISSUER_ANSWER_MS))
    } catch (failure: IllegalArgumentException) {
        HandledFailures.record("signin_issuer.build_request", failure)
        null
    }

    private fun unaskable(): RemoteAnswer.Refused =
        RemoteAnswer.Refused("the identity provider did not supply an address the server can ask")

    /** Only a 200's body is read, and no further than an answer may be long: a refusal's body may be of any size and
     *  may echo what the provider was sent. */
    private fun answered(response: HttpResponse<InputStream>): RemoteAnswer<IssuerAnswer> {
        val status = response.statusCode()
        val bytes = response.body().use { body ->
            if (status == HttpStatus.OK) body.readNBytes(ISSUER_ANSWER_MAX_BYTES + 1) else ByteArray(0)
        }
        return if (bytes.size > ISSUER_ANSWER_MAX_BYTES) {
            RemoteAnswer.Refused("the identity provider's answer is larger than $ISSUER_ANSWER_MAX_BYTES bytes")
        } else {
            RemoteAnswer.Had(IssuerAnswer(status, bytes.toString(Charsets.UTF_8)))
        }
    }

    private suspend fun send(request: HttpRequest): RemoteAnswer<IssuerAnswer> {
        val sent = withContext(io) {
            Cancellables.runCatchingCancellable {
                answered(http.send(request, HttpResponse.BodyHandlers.ofInputStream()))
            }
        }
        return sent.fold(
            onSuccess = { it },
            onFailure = {
                val where = "${request.uri().scheme}://${request.uri().authority}"
                RemoteAnswer.Refused("the identity provider at $where can't be reached: ${SafeFailureText.render(it)}")
            },
        )
    }
}

/** What the provider answered: its [status], and its [body] when that is 200, else nothing. */
private data class IssuerAnswer(val status: Int, val body: String)

private const val DISCOVERY_PATH = "/.well-known/openid-configuration"

// why: the provider is a large service on the internet; five seconds to connect says one that is down while the
// person still waits at the laptop.
private const val ISSUER_CONNECT_MS = 5_000L

// why: a token trade answers in well under a second; fifteen covers a slow provider and still ends a hung one before
// the laptop gives up on the server.
private const val ISSUER_ANSWER_MS = 15_000L

// why: providers rotate signing keys over days, publishing the next one ahead; reading the keys again at most once a
// minute follows a rotation at once and caps what a token naming made-up keys can make the server ask.
private const val JWKS_REREAD_MS = 60_000L

// why: a key the provider withdrew or replaced under the same id must stop being believed; an hour is the life of an
// ID token at the providers teams use, and one read of the keys an hour costs nothing.
private const val JWKS_KEEP_MS = 3_600_000L

// why: a discovery document and a token answer are a few kilobytes, and a JWKS that carries certificates tens of them;
// 1 MiB holds any provider's answer and bounds what a wrong one makes the server hold.
private const val ISSUER_ANSWER_MAX_BYTES = 1024 * 1024
