package splice.core.client

import splice.core.turn.GymHeaders

/** Private correlation and launch credentials never cross a provider boundary. */
public object LocalLaunchHeaders {
    public const val GYM_SESSION: String = "x-splice-session-id"

    public fun privateHeader(name: String): Boolean =
        GymHeaders.reserved(name) || name.equals(GYM_SESSION, true) ||
            name.equals(LAUNCH_OWNER_HEADER, true) || name.equals(MOD_PROOF_HEADER, true)
}
