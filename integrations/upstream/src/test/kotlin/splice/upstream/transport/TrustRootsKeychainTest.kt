// Whom splice trusts on macOS: the certificates the keychain's trust settings approve for TLS, and no other certificate
// the keychain holds. The roots are read once per process, so a child JVM stands in for a Mac: its keychain is a key
// store that answers as the JDK's own does, and it opens a TLS connection to a server holding each certificate in turn.
package splice.upstream.transport

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.util.HandledFailures
import splice.core.util.LogSink
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.nio.file.Files
import java.nio.file.Path
import java.security.Key
import java.security.KeyStore
import java.security.KeyStoreSpi
import java.security.Provider
import java.security.Security
import java.security.cert.Certificate
import java.util.Collections
import java.util.Date
import java.util.Enumeration
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLSocket
import javax.net.ssl.X509TrustManager
import kotlin.concurrent.thread

private const val STORE_PASS = "keychain-test-only"
private const val TRUSTED = "kSecTrustSettingsResult=1"
private const val EVERYTHING = "2.5.29.37.0"
private const val TLS = "1.2.840.113635.100.1.3"
private const val MAIL = "1.2.840.113635.100.1.8"

// A policy as macOS describes itself, over several lines with braces and commas of its own, and its OID behind it.
private const val FOR_TLS = "kSecTrustSettingsPolicy=<SecPolicy: oid: $TLS.1 name: sslServer options {\n" +
    "    ExtendedKeyUsage =     (\n        {length = 0, bytes = 0x},\n        {length = 4, bytes = 0x551d2500}\n" +
    "    );\n} >, SecPolicyOid=$TLS"
private const val FOR_MAIL = "kSecTrustSettingsPolicy=<SecPolicy: oid: $MAIL name: SMIME options {\n" +
    "    BasicConstraints = 1;\n} >, SecPolicyOid=$MAIL"
private const val ANY_ERROR = "kSecTrustSettingsAllowedError=-2147409654"
private const val AT_ONE_HOST = "kSecTrustSettingsPolicyString=other.test"
private const val FROM_ONE_ADDRESS = "kSecTrustSettingsPolicyString=person@other.test"

/** What the keychain holds, each a self-signed certificate for 127.0.0.1: the purposes its trust settings approve it
 *  for, null for an identity, which has none; and those settings, both as the JDK's KeychainStore words them. */
private enum class Held(val purposes: String?, vararg settings: String) {
    IDENTITY(null),
    NO_SETTINGS(EVERYTHING),
    ANY_PURPOSE(EVERYTHING, TRUSTED),
    TLS_ONLY(TLS, "$TRUSTED, $FOR_TLS"),
    TLS_RESULT_UNSAID(TLS, FOR_TLS),
    TLS_AND_MAIL("[$MAIL, $TLS]", "$TRUSTED, $FOR_MAIL", "$TRUSTED, $FOR_TLS"),
    MAIL_ONLY(MAIL, "$TRUSTED, $FOR_MAIL"),
    ONE_HOST(TLS, "$AT_ONE_HOST, $TRUSTED, $FOR_TLS"),
    ONE_APP(EVERYTHING, "kSecTrustSettingsApplication=<app>, $TRUSTED"),
    ANY_HOST_AND_ONE_HOST(TLS, "$TRUSTED, $FOR_TLS", "$AT_ONE_HOST, $TRUSTED, $FOR_TLS"),
    ANY_HOST_AND_ONE_ADDRESS("[$TLS, $MAIL]", "$TRUSTED, $FOR_TLS", "$FROM_ONE_ADDRESS, $TRUSTED, $FOR_MAIL"),
    ONE_HOST_AND_ANY_MAIL("[$TLS, $MAIL]", "$AT_ONE_HOST, $TRUSTED, $FOR_TLS", "$TRUSTED, $FOR_MAIL"),
    ANY_KEY_USE(TLS, "kSecTrustSettingsKeyUsage=-1, $TRUSTED, $FOR_TLS"),
    ONE_KEY_USE(TLS, "kSecTrustSettingsKeyUsage=2, $TRUSTED, $FOR_TLS"),
    ONE_KEY_USE_AND_ANY_MAIL("[$TLS, $MAIL]", "kSecTrustSettingsKeyUsage=2, $TRUSTED, $FOR_TLS", "$TRUSTED, $FOR_MAIL"),
    ONE_HOST_AND_TLS_UNDECIDED(TLS, "$AT_ONE_HOST, $TRUSTED, $FOR_TLS", "kSecTrustSettingsResult=4, $FOR_TLS"),

    // One setting for one host each, whose host name holds what stands between two settings.
    CUT_BEFORE_THE_RESULT(TLS, "$AT_ONE_HOST}, {, $TRUSTED, $FOR_TLS"),
    CUT_INTO_A_SECOND_RESULT(TLS, "$AT_ONE_HOST}, {$TRUSTED, $TRUSTED, $FOR_TLS"),
    CUT_AFTER_THE_RESULT(TLS, "$TRUSTED, $AT_ONE_HOST}, {$ANY_ERROR, $FOR_TLS"),
    CUT_IN_AN_UNKNOWN_KEY(TLS, "$TRUSTED, kSecTrustSettingsOther=a}, {b, $AT_ONE_HOST, $FOR_TLS"),

    // Purposes and settings that do not say the same, or one without the other.
    PURPOSES_DISAGREE(TLS, TRUSTED),
    PURPOSES_MISSING(EVERYTHING, TRUSTED),
    SETTINGS_MISSING(EVERYTHING),
    ;

    val settings: String = settings.joinToString(prefix = "[", postfix = "]") { "{$it}" }

    val alias: String get() = name.lowercase()
}

class TrustRootsKeychainTest {

    @Test
    fun `only a certificate the trust settings approve for TLS is trusted`(@TempDir tmp: Path) {
        val held = tmp.resolve("held.p12")
        Held.entries.forEach { makeCertificate(held, it.alias) }
        val errors = tmp.resolve("mac.err")
        val process = ProcessBuilder(
            Path.of(System.getProperty("java.home"), "bin", "java").toString(),
            "-cp",
            System.getProperty("java.class.path"),
            "splice.upstream.transport.TrustRootsKeychainTestKt",
            held.toString(),
        ).redirectError(errors.toFile()).start()

        val trusted = process.inputStream.readAllBytes().decodeToString().lines().filter { it.isNotEmpty() }

        assertEquals(0, process.waitFor(), Files.readString(errors))
        val approved = listOf(
            Held.NO_SETTINGS,
            Held.ANY_PURPOSE,
            Held.TLS_ONLY,
            Held.TLS_RESULT_UNSAID,
            Held.TLS_AND_MAIL,
            Held.ANY_HOST_AND_ONE_HOST,
            Held.ANY_HOST_AND_ONE_ADDRESS,
            Held.ANY_KEY_USE,
        )
        assertEquals(approved.map { it.name }, trusted, Files.readString(errors))
    }

    private fun makeCertificate(store: Path, alias: String) {
        val process = ProcessBuilder(
            Path.of(System.getProperty("java.home"), "bin", "keytool").toString(),
            "-genkeypair", "-alias", alias, "-keyalg", "EC", "-groupname", "secp256r1",
            "-dname", "CN=$alias", "-ext", "SAN=ip:127.0.0.1", "-validity", "2", "-storetype", "PKCS12",
            "-keystore", store.toString(), "-storepass", STORE_PASS, "-keypass", STORE_PASS,
        ).redirectErrorStream(true).start()
        val output = process.inputStream.readAllBytes().decodeToString()
        check(process.waitFor() == 0) { "keytool failed: $output" }
    }
}

/** The Mac: prints the name of each certificate whose server it trusts. */
fun main(args: Array<String>) {
    val keys = KeyStore.getInstance("PKCS12")
    Files.newInputStream(Path.of(args.single())).use { keys.load(it, STORE_PASS.toCharArray()) }
    val _ = Security.insertProviderAt(KeychainProvider(keys), 1)
    System.setProperty("os.name", "Mac OS X")
    val trust = TrustRoots(LogSink { line -> System.err.print(line) }).manager()
    Held.entries.filter { TlsServer(keys, it.alias).trustedBy(trust) }.forEach { println(it.name) }
}

/** A TLS server holding the one certificate [alias] names. */
private class TlsServer(keys: KeyStore, alias: String) {
    private val context: SSLContext

    init {
        val pass = STORE_PASS.toCharArray()
        val own = KeyStore.getInstance("PKCS12").apply { load(null, null) }
        own.setKeyEntry(alias, keys.getKey(alias, pass), pass, keys.getCertificateChain(alias))
        val managers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
            .apply { init(own, pass) }.keyManagers
        context = SSLContext.getInstance("TLS").apply { init(managers, null, null) }
    }

    /** Whether a client that trusts [trust] finishes a handshake with this server. */
    fun trustedBy(trust: X509TrustManager): Boolean {
        val client = SSLContext.getInstance("TLS").apply { init(null, arrayOf(trust), null) }
        val loopback = InetAddress.getByName("127.0.0.1")
        return context.serverSocketFactory.createServerSocket(0, 1, loopback).use { server ->
            val _ = thread(isDaemon = true) {
                val served = runCatching { server.accept().use { it.getInputStream().read() } }
                HandledFailures.recordResult(served, "test.trust_roots_keychain.serve")
            }
            client.socketFactory.createSocket(loopback, server.localPort).use { socket ->
                check(socket is SSLSocket)
                try {
                    socket.startHandshake()
                    true
                } catch (untrusted: SSLHandshakeException) {
                    HandledFailures.record("test.trust_roots_keychain.handshake", untrusted)
                    false
                }
            }
        }
    }
}

/** Puts [Keychain] where the JDK puts the Mac's own. */
private class KeychainProvider(keys: KeyStore) : Provider("TestKeychain", "1", "a keychain for one test") {
    init {
        val service = object : Provider.Service(
            this@KeychainProvider,
            "KeyStore",
            "KeychainStore",
            Keychain::class.java.name,
            null,
            null,
        ) {
            override fun newInstance(constructorParameter: Any?): Any = Keychain(keys)
        }
        putService(service)
    }
}

/** One attribute of a keychain entry: [says] under [key]. */
private class Said(private val key: String, private val says: String) : KeyStore.Entry.Attribute {
    override fun getName(): String = key
    override fun getValue(): String = says
}

/** Every [Held] certificate of [keys], read as the JDK's KeychainStore reads the Mac's: one its trust settings approve
 *  is a certificate entry with its purposes and settings beside it, and any other is an identity's. */
private class Keychain(private val keys: KeyStore) : KeyStoreSpi() {
    private fun held(alias: String): Held? = Held.entries.firstOrNull { it.alias == alias }

    override fun engineAliases(): Enumeration<String> = Collections.enumeration(Held.entries.map { it.alias })
    override fun engineContainsAlias(alias: String): Boolean = held(alias) != null
    override fun engineSize(): Int = Held.entries.size
    override fun engineIsKeyEntry(alias: String): Boolean = held(alias)?.purposes == null
    override fun engineIsCertificateEntry(alias: String): Boolean = held(alias)?.purposes != null
    override fun engineGetCertificate(alias: String): Certificate? = keys.getCertificate(alias)
    override fun engineGetCertificateChain(alias: String): Array<Certificate>? = keys.getCertificateChain(alias)
    override fun engineGetCertificateAlias(cert: Certificate): String? = keys.getCertificateAlias(cert)
    override fun engineGetCreationDate(alias: String): Date = Date(0)
    override fun engineGetKey(alias: String, password: CharArray?): Key? = null
    override fun engineLoad(stream: InputStream?, password: CharArray?): Unit = Unit

    override fun engineGetEntry(alias: String, protParam: KeyStore.ProtectionParameter?): KeyStore.Entry? {
        val held = held(alias) ?: return null
        val purposes = held.purposes ?: return null
        val said = setOfNotNull(
            Said("2.16.840.1.113894.746875.1.1", purposes).takeIf { held != Held.PURPOSES_MISSING },
            Said("trustSettings", held.settings).takeIf { held != Held.SETTINGS_MISSING },
        )
        return KeyStore.TrustedCertificateEntry(keys.getCertificate(alias), said)
    }

    override fun engineSetKeyEntry(alias: String, key: Key, password: CharArray?, chain: Array<Certificate>?): Unit =
        readOnly()

    override fun engineSetKeyEntry(alias: String, key: ByteArray, chain: Array<Certificate>?): Unit = readOnly()
    override fun engineSetCertificateEntry(alias: String, cert: Certificate): Unit = readOnly()
    override fun engineDeleteEntry(alias: String): Unit = readOnly()
    override fun engineStore(stream: OutputStream?, password: CharArray?): Unit = readOnly()

    private fun readOnly(): Nothing = throw UnsupportedOperationException("splice only reads the keychain")
}
