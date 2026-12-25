// NEW: desktop-policy-console. splice's policy for Claude Desktop, layer by layer, lowest first: the default the build
// ships (DesktopPolicyDefaults), what the person set up in Claude Code laid over it (DesktopAppConfig.policy), and the
// values they set in the console (DesktopPolicyOverrides). What every configuration on the door holds over any policy
// (DesktopPolicy.standing) and the connection to the door sit above all three, and no override reaches them.
//
// A configuration splice made is written whole from these layers; one that points Desktop at the door but is the
// person's own is filled where it says nothing, and then given the console's values over what it says, since those
// are the person's newest choice. A value put back to its default is written back as the layers below hold it.
// A key a configuration already holds is otherwise left alone, so one written before a layer changed keeps the value it
// was given: what Desktop holds is read off the configuration it applies ([given]), never worked out from the layers.
package splice.desktop.setup

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import splice.client.desktop.DesktopAppConfig
import splice.client.desktop.POLICY_IMPORT

public class DesktopPolicyLayers(
    private val config: DesktopAppConfig,
    private val defaults: DesktopPolicyDefaults,
    /** The console's values; none when null. */
    public val overrides: DesktopPolicyOverrides?,
    /** The configuration Desktop applies on the door; null when none does. */
    private val applied: JsonObject? = null,
) {
    /** These layers beside [applied], the configuration Desktop applies on the door. */
    public fun beside(applied: JsonObject?): DesktopPolicyLayers =
        DesktopPolicyLayers(config, defaults, overrides, applied)

    /** What Desktop is given: the values its applied configuration holds, or with none on the door, [effective]. */
    public fun given(base: JsonObject, held: JsonObject): JsonObject = applied ?: effective(base, held)

    /** The policy without the console's values: the build's default with the person's Claude Code laid over it. */
    public fun base(): JsonObject = config.policy(defaults.read())

    /** [base] with the console's values ([held]) laid over it. */
    public fun effective(base: JsonObject = base(), held: JsonObject = held()): JsonObject =
        JsonObject(base + over(base, held))

    /** [current], a configuration on the door already given splice's policy, with the console's values over what it
     *  says, and each key of [reset] (whose value the console no longer holds) as the layers below hold it, or gone
     *  where they hold none. */
    public fun forced(current: JsonObject, reset: Set<String>): JsonObject {
        val base = base()
        val held = held()
        val back = reset - held.keys
        val restored = back.mapNotNull { key -> base[key]?.let { key to it } }.toMap()
        val dropped = back.filterNot { it in base }.toSet()
        return JsonObject(current + over(base, held) + restored - dropped)
    }

    private fun held(): JsonObject = overrides?.values() ?: JsonObject(emptyMap())

    /** [held] as it is laid over [base]: an import setting the console holds only part of keeps the rest of
     *  [base]'s. */
    private fun over(base: JsonObject, held: JsonObject): Map<String, JsonElement> = held.mapValues { (key, value) ->
        val under = (base[key] as? JsonObject)?.takeIf { key == POLICY_IMPORT }
        if (value is JsonObject && under != null) JsonObject(under + value) else value
    }
}
