// NEW: generic splice services offered to a mode's raw management routes (modes/README.md, "Host services").
// Credentials are presented to splice's own checks and never stored or returned by the host.
package splice.modes.api

/** Splice services available to a mode while it answers a raw route. */
public interface ModeHost {
    /** Check a candidate server key and command without recording use or retiring older keys. */
    public suspend fun verifyNativeKey(secret: String, command: String): ModeNativeKeyVerdict

    /** Whether server-native chat is available on this daemon right now. */
    public val nativeChatAvailable: Boolean

    /** Recheck an existing ordinary non-admin principal and its command live, without its credential. */
    public suspend fun allowedNative(principal: ModeNativePrincipal): Boolean

    /** The launch splice knows for [owner], with its liveness and mod opt-out as they stand now; null if unknown. */
    public fun launch(owner: String): ModeLaunchInfo?
}

/** Management preflight returns public binding fields or a fixed reason, never the credential. */
public sealed class ModeNativeKeyVerdict {
    public data class Eligible(val keyId: String, val person: String, val command: String) : ModeNativeKeyVerdict()

    public data class Refused(val reason: String) : ModeNativeKeyVerdict()
}
