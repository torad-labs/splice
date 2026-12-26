package splice.core.client

/** The daemon-local launch identity Claude Code sends on turns, not an upstream header or credential. */
public const val LAUNCH_OWNER_HEADER: String = "x-splice-launch-owner"

/** Local proof only. Avoid credential-like names: the client copies those to its own service requests. */
public const val MOD_PROOF_HEADER: String = "x-splice-mod-proof"
