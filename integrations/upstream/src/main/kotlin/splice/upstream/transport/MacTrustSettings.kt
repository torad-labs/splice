// The trust settings macOS keeps for a certificate, as the JDK's KeychainStore hands them over: one string, a Java
// list of maps with nothing quoted. A value holding "}, {" would read as a second setting, so text is taken for
// settings only when every setting in it is worded exactly as the JDK words one.
package splice.upstream.transport

import splice.core.util.Cancellables
import java.security.cert.Certificate

/** The settings [text] says for [cert], which the JDK found trusted for [purposes]. */
internal class MacTrustSettings(
    private val text: String,
    private val purposes: List<String>,
    private val cert: Certificate,
) {
    /** Whether one setting, by itself, approves the certificate for TLS to any host. A narrow setting takes nothing
     *  from a wide one, and a wide one for mail lends it nothing. The JDK worked out [purposes] from the settings
     *  before it wrote them down, so settings that add up to other purposes were misread, and approve nothing. */
    fun approveTls(): Boolean {
        if (text == NO_SETTINGS) return purposes == listOf(EVERY_PURPOSE)
        val trusting = settings().filter(::trusts)
        return trusting.map { it.purpose }.distinct() == purposes &&
            trusting.any { !it.narrowed && (it.purpose == EVERY_PURPOSE || it.purpose == APPLE_TLS) }
    }

    /** Every setting of [text], or none when any part of it is not worded as a setting. */
    private fun settings(): List<Setting> {
        val said = text.removeSurrounding("[{", "}]")
        if (said == text) return emptyList()
        val read = said.split("}, {").mapNotNull(::setting)
        return read.takeIf { it.size == said.split("}, {").size }.orEmpty()
    }

    private fun setting(said: String): Setting? {
        if (!SETTING.matches(said)) return null
        val fields = FIELD.findAll(said).map { it.groupValues[1] to it.groupValues[2] }.toList()
        val byName = fields.toMap()
        return Setting(byName).takeIf { byName.size == fields.size && (POLICY in byName) == (POLICY_OID in byName) }
    }

    /** Whether [setting]'s result is trust. One that says none trusts a self-signed certificate alone. */
    private fun trusts(setting: Setting): Boolean = when (setting.result) {
        null -> Cancellables.runCatchingCancellable { cert.verify(cert.publicKey) }.isSuccess
        TRUST_ROOT, TRUST_AS_ROOT -> true
        else -> false
    }
}

/** One setting: macOS's own keys, and the OID of its policy, which the JDK adds when it has one. */
private class Setting(fields: Map<String, String>) {
    val result: String? = fields["kSecTrustSettingsResult"]
    val purpose: String = fields[POLICY_OID] ?: EVERY_PURPOSE

    /** Whether it approves the certificate for one host name, in one app or for some uses of its key alone. */
    val narrowed: Boolean = "kSecTrustSettingsPolicyString" in fields || "kSecTrustSettingsApplication" in fields ||
        fields["kSecTrustSettingsKeyUsage"].let { it != null && it !in ANY_KEY_USE }
}

private const val EVERY_PURPOSE = "2.5.29.37.0"
private const val APPLE_TLS = "1.2.840.113635.100.1.3"

/** What the JDK says of a self-signed certificate trusted with no setting beside it. */
private const val NO_SETTINGS = "[]"
private const val POLICY = "kSecTrustSettingsPolicy"
private const val POLICY_OID = "SecPolicyOid"

// kSecTrustSettingsResultTrustRoot and kSecTrustSettingsResultTrustAsRoot.
private const val TRUST_ROOT = "1"
private const val TRUST_AS_ROOT = "2"

// kSecTrustSettingsKeyUseAny is every bit of a 32-bit number, written with its sign or without.
private val ANY_KEY_USE = setOf("-1", "4294967295")

// One key and its value. macOS describes a policy over many lines, with braces and commas inside its angle brackets.
private val FIELD = Regex(
    "(kSecTrustSettings(?:Result|AllowedError|KeyUsage)|kSecTrustSettingsPolicy(?:String|Name)|" +
        "kSecTrustSettingsApplication|$POLICY|$POLICY_OID)=(<[^<>]*>|[^\\s,{}=<>]+)",
)
private val SETTING = Regex("(?:$FIELD(?:, $FIELD)*)?")
