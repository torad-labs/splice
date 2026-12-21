package splice.app.control.api.desktop

import kotlinx.serialization.json.JsonObject
import splice.client.desktop.GatewayModel
import splice.desktop.setup.DesktopPolicyLayers
import splice.desktop.setup.DesktopPolicySettings
import splice.desktop.setup.PolicyOverridesRead

/** HTTP refuses an empty or entirely invalid patch; partial success names each refused key. */
internal sealed class PolicyPatch {
    class Changes(edits: DesktopPolicySettings.Edits) : PolicyPatch() {
        val set = edits.set
        val reset = edits.reset
        val refused = edits.refused
    }

    data class Refused(val why: String, val keys: Map<String, String>) : PolicyPatch()
}

internal class DesktopPolicyRouteOps(private val settings: DesktopPolicySettings = DesktopPolicySettings()) {
    fun parse(body: JsonObject): PolicyPatch {
        if (body.isEmpty()) return PolicyPatch.Refused("name at least one policy key", emptyMap())
        val edits = settings.parse(body)
        if (edits.refused.size != body.size) return PolicyPatch.Changes(edits)
        val (key, why) = edits.refused.entries.first()
        return PolicyPatch.Refused("$key: $why", edits.refused)
    }

    fun changed(held: JsonObject, patch: PolicyPatch.Changes): JsonObject = JsonObject(held + patch.set - patch.reset)

    fun snapshot(
        layers: DesktopPolicyLayers,
        read: PolicyOverridesRead,
        restartRequired: Boolean,
        models: List<GatewayModel>,
    ): JsonObject = settings.snapshot(layers, read, restartRequired, models)
}
