// NEW: desktop-policy-console. What the console's Desktop policy routes reach of the daemon's Claude Desktop part
// (DaemonDesktop): splice's policy layer by layer with the console's values among them, a publication of those values
// to every Desktop on the door, and whether Desktop has yet to read the last one.
package splice.desktop.setup

import splice.client.desktop.GatewayModel

public interface DesktopPolicyTarget {
    /** splice's policy for Desktop, layer by layer, beside the configuration Desktop applies; its overrides are the
     *  console's values. */
    public val policyLayers: DesktopPolicyLayers

    /** The console's values given to every Desktop on the door, each key of [reset] put back to splice's policy; how
     *  many configurations changed, or null while the door is not open. Throws an IOException naming each
     *  configuration that could not be written, once every other one has been; the next publication tries it again. */
    public suspend fun publishPolicy(reset: Set<String>): Int?

    /** Whether Desktop has not been reopened since splice last changed its configuration; null when that can't be
     *  told. */
    public fun restartPending(): Boolean?

    /** Served gateway models for Desktop policy model pickers (e.g. `autoModeClassifierModel`). */
    public suspend fun gatewayModels(): List<GatewayModel> = emptyList()
}
