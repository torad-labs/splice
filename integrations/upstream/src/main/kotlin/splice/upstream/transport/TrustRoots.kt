// NEW: custom-provider (issue #680, cp-tls). A provider reached through a company's TLS-inspecting proxy presents a
// certificate its company's own root signed, which the roots Java ships with do not know, so every turn failed with a
// bare PKIX error. splice's upstream client now trusts the roots Java ships with, the operating system's own trust
// store read at start, and, for one provider, the PEM bundle its `ca_file` names. Hostname verification stays on: this
// only widens whom a certificate may be signed by, never whether it must name the host.
package splice.upstream.transport

import splice.core.util.Cancellables
import splice.core.util.EnvReader
import splice.core.util.LogSink
import splice.core.util.SafeFailureText
import java.io.ByteArrayInputStream
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.security.KeyStore
import java.security.cert.Certificate
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

/** The roots every provider is trusted by: Java's own and the operating system's, read once per process. */
internal class TrustRoots(private val log: LogSink, private val env: EnvReader = EnvReader(System::getenv)) {
    /** The trust a provider's client checks certificates with: the shared roots and [extra], its `ca_file`. */
    public fun manager(extra: List<X509Certificate> = emptyList()): X509TrustManager {
        val store = KeyStore.getInstance(KeyStore.getDefaultType()).apply { load(null, null) }
        (base() + extra).forEachIndexed { i, cert -> store.setCertificateEntry("root-$i", cert) }
        val factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
        factory.init(store)
        return factory.trustManagers.filterIsInstance<X509TrustManager>().first()
    }

    private fun base(): List<X509Certificate> = SharedRoots.roots ?: synchronized(SharedRoots) {
        SharedRoots.roots ?: (java() + system()).also { SharedRoots.roots = it }
    }

    /** The roots Java ships with: its default trust manager's accepted issuers. */
    private fun java(): List<X509Certificate> {
        val factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
        factory.init(null as KeyStore?)
        return factory.trustManagers.filterIsInstance<X509TrustManager>().flatMap { it.acceptedIssuers.toList() }
    }

    /** The operating system's trust store: the bundle SSL_CERT_FILE names, else the first distribution bundle that
     *  exists; on macOS its bundle and the roots its trust settings approve. One that cannot be read is skipped with one
     *  log line: the person did not write it, so it is never a reason to refuse anything. */
    private fun system(): List<X509Certificate> {
        val mac = System.getProperty("os.name").orEmpty().startsWith("Mac")
        val named = env(SSL_CERT_FILE)?.takeIf { it.isNotBlank() }?.let { Paths.get(it) }
        val bundles = if (mac) listOf(MAC_BUNDLE) else LINUX_BUNDLES
        val bundle = named ?: bundles.map { Paths.get(it) }.firstOrNull(Files::exists)
        val fromBundle = bundle?.let(::pem).orEmpty()
        return if (mac) fromBundle + keychain() else fromBundle
    }

    private fun pem(path: Path): List<X509Certificate> = Cancellables.runCatchingCancellable {
        CertificateFactory.getInstance("X.509").generateCertificates(ByteArrayInputStream(Files.readAllBytes(path)))
            .filterIsInstance<X509Certificate>()
    }.getOrElse { failure ->
        val why = SafeFailureText.render(failure)
        log("[tls] the trust store $path could not be read, so its roots are not trusted: $why\n")
        emptyList()
    }

    /** The certificates the person's or the administrator's trust settings approve for TLS: the JDK lists only a
     *  certificate those settings trust as a certificate entry. The keychain also holds identities, each a private key
     *  over a certificate of its own, which no one approved to sign for a provider. */
    private fun keychain(): List<X509Certificate> = Cancellables.runCatchingCancellable {
        val store = KeyStore.getInstance(MAC_KEYCHAIN).apply { load(null, null) }
        store.aliases().toList()
            .filter(store::isCertificateEntry)
            .mapNotNull { store.getEntry(it, null) as? KeyStore.TrustedCertificateEntry }
            .filter(::approvedForTls)
            .mapNotNull { it.trustedCertificate as? X509Certificate }
    }.getOrElse { failure ->
        val why = SafeFailureText.render(failure)
        log("[tls] the system keychain could not be read, so its roots are not trusted: $why\n")
        emptyList()
    }

    /** Whether one of [entry]'s trust settings approves it for TLS to any host. One approved for mail or code signing
     *  alone, or for one host or one app, is not a root for every provider. Each setting is judged by itself: a narrow
     *  one takes nothing from a wide one, and a wide one for mail lends it nothing. */
    private fun approvedForTls(entry: KeyStore.TrustedCertificateEntry): Boolean {
        val said = entry.attributes.associate { it.name to it.value }
        val purposes = said[TRUSTED_FOR].orEmpty().removeSurrounding("[", "]").split(", ")
        if (EVERY_PURPOSE !in purposes && APPLE_TLS !in purposes) return false
        val settings = said[TRUST_SETTINGS].orEmpty().removeSurrounding("[", "]").removeSurrounding("{", "}")
        // No setting at all approves a self-signed certificate for everything, and the JDK lists no other without one.
        return settings.isEmpty() || settings.split("}, {").any { approvesTls(it, entry.trustedCertificate) }
    }

    /** Whether [setting] alone approves [cert] for TLS to any host. The JDK does not quote what it writes, so a value
     *  that holds "}, {" is cut in two: a piece that does not start as a setting does approves nothing. */
    private fun approvesTls(setting: String, cert: Certificate): Boolean {
        val forTls = SETTING_POLICY !in setting || setting.endsWith(", $SETTING_OID=$APPLE_TLS")
        return setting.startsWith(SETTING_START) && forTls && NARROWED_TO.none { it in setting } &&
            trusts(setting, cert)
    }

    /** Whether [setting]'s result is trust. One that says none trusts a self-signed certificate alone. */
    private fun trusts(setting: String, cert: Certificate): Boolean {
        val results = SETTING_RESULT.findAll(setting).map { it.groupValues[1] }.toList()
        if (results.isNotEmpty()) return results.all { it in TRUSTING }
        return Cancellables.runCatchingCancellable { cert.verify(cert.publicKey) }.isSuccess
    }
}

/** The process's shared roots, read by the first client that asks: the OS store is read at start, once. */
private object SharedRoots {
    @Volatile
    var roots: List<X509Certificate>? = null
}

private const val SSL_CERT_FILE = "SSL_CERT_FILE"
private const val MAC_BUNDLE = "/etc/ssl/cert.pem"
private const val MAC_KEYCHAIN = "KeychainStore"

// The two attributes the JDK gives a keychain certificate entry (apple.security.KeychainStore): the purposes it is
// trusted for, one OID or "[oid, oid]", and its trust settings as macOS keeps them.
private const val TRUSTED_FOR = "2.16.840.1.113894.746875.1.1"
private const val TRUST_SETTINGS = "trustSettings"
private const val EVERY_PURPOSE = "2.5.29.37.0"
private const val APPLE_TLS = "1.2.840.113635.100.1.3"

// How the JDK writes one setting: macOS's own keys, all of which start alike, then the OID of the policy if it has one.
private const val SETTING_START = "kSecTrustSettings"
private const val SETTING_POLICY = "kSecTrustSettingsPolicy"
private const val SETTING_OID = "SecPolicyOid"
private val SETTING_RESULT = Regex("kSecTrustSettingsResult=([^,]*)")

/** The results that trust: kSecTrustSettingsResultTrustRoot and kSecTrustSettingsResultTrustAsRoot. */
private val TRUSTING = setOf("1", "2")

/** The settings that approve a certificate for one host name, or in one app, alone. */
private val NARROWED_TO = listOf("kSecTrustSettingsPolicyString", "kSecTrustSettingsApplication")
private val LINUX_BUNDLES =
    listOf("/etc/ssl/certs/ca-certificates.crt", "/etc/pki/tls/certs/ca-bundle.crt", "/etc/ssl/cert.pem")
