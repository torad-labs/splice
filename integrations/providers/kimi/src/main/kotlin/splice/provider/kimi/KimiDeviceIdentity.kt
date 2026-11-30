// NEW: Kimi (Moonshot) device identity — the five X-Msh-* runtime headers sent on OAuth calls and
// upstream turns, plus a deviceId() helper that persists a stable UUID when explicitly requested.
// Every header value is ASCII-sanitized: non-ASCII chars are stripped and an empty result becomes
// "unknown", because Ktor rejects non-Latin1 header values and CJK hostnames exist in the wild.
// The header map contains platform/version/hostname/OS values; it does not read or expose device_id.
// CREDENTIAL-WRITE-EXEMPT[2026-09-21]: the device identity file, never a credential. It carries a
// single generated device id that kimi's API wants echoed back; nothing else writes it, so there
// is no foreign field to preserve. It uses the atomic 0600 write for the permissions, not the merge.
package splice.provider.kimi

import splice.core.GATEWAY_VERSION
import splice.core.util.Cancellables
import splice.core.util.HandledFailures
import splice.core.util.SafeFailureText
import splice.core.util.SecureFile
import java.io.IOException
import java.net.InetAddress
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID

private const val ASCII_CEILING = 0x80

public class KimiDeviceIdentity(
    private val deviceIdPath: Path,
    private val version: String = GATEWAY_VERSION,
    private val rawHostname: String = KimiHostname().defaultHostname(),
    private val osName: String = System.getProperty("os.name").orEmpty(),
    private val osVersion: String = System.getProperty("os.version").orEmpty(),
    private val osArch: String = System.getProperty("os.arch").orEmpty(),
) {

    /** Read-or-create the persisted device_id (uuid, 0600). Minting happens ONLY on proven
     *  absence (DR-59, codex): an unreadable file is NOT a first run — a fresh uuid here ROTATES
     *  the device identity kimi has bound to the operator's session, so indeterminate access
     *  throws instead, naming the file. */
    public fun deviceId(): String {
        val read = Cancellables.runCatchingCancellable { Files.readString(deviceIdPath).trim() }
        val failure = read.exceptionOrNull()
        if (failure != null) {
            val genuinelyAbsent = failure is java.nio.file.NoSuchFileException &&
                !Files.exists(deviceIdPath, java.nio.file.LinkOption.NOFOLLOW_LINKS)
            if (!genuinelyAbsent) {
                throw java.io.IOException(
                    "$deviceIdPath unreadable (${SafeFailureText.render(failure)}); refusing to " +
                        "mint a NEW device id over an existing identity; fix the file or remove it",
                    failure,
                )
            }
        }
        // Non-absence failures threw above, so a failure here is proven absence.
        val existing = if (failure == null) read.getOrThrow() else null
        if (!existing.isNullOrEmpty()) return existing
        val id = UUID.randomUUID().toString()
        writeSecure(deviceIdPath, id)
        return id
    }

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

    // Atomic 0600 write (device_id file) — routes to the shared primitive, mirroring the private
    // member CodexAuthProvider/GrokAuthProvider already carry. The old body here was
    // write-then-chmod, which left the file world-readable for a window; SecureFile closes it.
    private fun writeSecure(path: Path, content: String) {
        SecureFile.writeAtomic0600(path, content)
    }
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
