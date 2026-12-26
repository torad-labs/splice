// NEW: Kimi (Moonshot) device headers — the five X-Msh-* runtime headers sent on OAuth calls and
// upstream turns. Every header value is ASCII-sanitized: non-ASCII chars are stripped and an empty
// result becomes "unknown", because Ktor rejects non-Latin1 header values and CJK hostnames exist in
// the wild. These headers use only platform/version/hostname/OS data and never touch disk.
package splice.provider.kimi

import splice.core.GATEWAY_VERSION
import splice.core.util.HandledFailures
import java.io.IOException
import java.net.InetAddress

private const val ASCII_CEILING = 0x80

public class KimiDeviceIdentity(
    private val version: String = GATEWAY_VERSION,
    private val rawHostname: String = KimiHostname().defaultHostname(),
    private val osName: String = System.getProperty("os.name").orEmpty(),
    private val osVersion: String = System.getProperty("os.version").orEmpty(),
    private val osArch: String = System.getProperty("os.arch").orEmpty(),
) {

    /** The X-Msh-* identity headers; every value ASCII-sanitized. */
    public fun headers(): Map<String, String> = mapOf(
        "X-Msh-Platform" to asciiSanitize("splice"),
        "X-Msh-Version" to asciiSanitize(version),
        "X-Msh-Device-Name" to asciiSanitize(rawHostname),
        "X-Msh-Device-Model" to asciiSanitize("$osName $osVersion $osArch"),
        "X-Msh-Os-Version" to asciiSanitize(osVersion),
    )

    private fun asciiSanitize(value: String): String =
        value.filter { it.code < ASCII_CEILING }.ifEmpty { "unknown" }
}

// FILE SCOPE ON PURPOSE: `rawHostname`'s constructor default is evaluated before an instance of
// KimiDeviceIdentity exists, so the lookup cannot be an instance member. A one-method class keeps
// it out of the top-level function namespace AND preserves per-construction evaluation (a top-level
// `val` would resolve the hostname once per classloader instead of once per identity).
private class KimiHostname {
    fun defaultHostname(): String =
        try {
            InetAddress.getLocalHost().hostName
        } catch (failure: IOException) {
            // Hostname is cosmetic header data; "unknown" is the designed fallback.
            HandledFailures.record("kimi.device_identity.hostname", failure)
            "unknown"
        }
}
