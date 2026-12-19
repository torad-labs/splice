// NEW: door launch association for modes (modes/README.md, "Launch claims"). A mode may claim a launch created on
// this daemon's own door and return the proof token splice carries in the launch's local header to that session.
package splice.modes.api

/** A mode that claims door launches. Asked when splice composes a door launch's proof. */
public interface ModeLaunchClaims {
    /** Return the proof token to send for the claimed launch, or null to leave the existing proof unchanged. */
    public fun claimLaunch(request: ModeLaunchRequest): String? = null
}

/** One launch as splice knows it when the proof is composed. */
public data class ModeLaunchRequest(
    val launch: ModeLaunchInfo,
    val cwd: String?,
    val existingProof: String?,
    val store: ModeStore,
) {
    public val owner: String get() = launch.owner
    public val pid: Long? get() = launch.pid
    public val modsOff: Boolean get() = launch.modsOff
    public val modsOffNames: Set<String> get() = launch.modsOffNames
    public val alive: Boolean get() = launch.alive

    public fun suppresses(mode: String): Boolean = launch.suppresses(mode)
}
