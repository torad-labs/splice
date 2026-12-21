// NEW: splice services offered to a mode's raw management routes (modes/README.md, "Host services"). Every answer is
// read live from the running daemon; no credential is retained or returned.
package splice.modeshost

import splice.core.turn.NativePrincipal
import splice.modes.api.ModeHost
import splice.modes.api.ModeLaunchInfo
import splice.modes.api.ModeNativeKeyVerdict
import splice.modes.api.ModeNativePrincipal
import splice.server.caller.NativeKeyVerdict
import splice.server.caller.NativeKeys

public fun interface ModeNativeKeys {
    public fun current(): NativeKeys?
}

public class ModeHostServices(
    private val launches: splice.mods.sessions.ModLaunches?,
    private val nativeKeys: ModeNativeKeys = ModeNativeKeys { null },
) : ModeHost {
    private val keys: NativeKeys? get() = nativeKeys.current()

    override val nativeChatAvailable: Boolean get() = keys != null

    override suspend fun verifyNativeKey(secret: String, command: String): ModeNativeKeyVerdict {
        val server = keys ?: return ModeNativeKeyVerdict.Refused("server_unavailable")
        return when (val verdict = server.verifyKey(secret, command)) {
            is NativeKeyVerdict.Eligible -> ModeNativeKeyVerdict.Eligible(
                verdict.keyId,
                verdict.person,
                verdict.command,
            )
            is NativeKeyVerdict.Refused -> ModeNativeKeyVerdict.Refused(verdict.reason)
        }
    }

    override suspend fun allowedNative(principal: ModeNativePrincipal): Boolean {
        val server = keys ?: return false
        return server.allowed(NativePrincipal(principal.keyId, principal.person, principal.command))
    }

    override fun launch(owner: String): ModeLaunchInfo? {
        val stored = launches?.stored(owner) ?: return null
        val launch = stored.launch
        val off = launch.settings.modsOff
        return ModeLaunchInfo(owner, launch.pid, stored.isAlive(), off.all, off.names)
    }
}
