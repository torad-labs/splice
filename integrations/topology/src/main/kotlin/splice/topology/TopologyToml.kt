// NEW: the whole-topology TOML writer the install canary uses for its scratch splice.toml. It encodes the sanitized
// topology through the schema's own serializers, so keys, enum names and defaults are the loader's, and renders the
// canonical tree through [TomlDocument].
package splice.topology

import kotlinx.serialization.json.jsonObject
import splice.core.json.SpliceJson
import splice.core.topology.Topology
import splice.core.topology.toml.TomlKeys
import splice.topology.toml.TomlDocument
import splice.topology.toml.TomlEmit

public class TopologyToml {
    /** [topology] as TOML text that `TopologyLoader.parse` reads back to the same values. */
    public fun render(topology: Topology): String {
        val keys = TomlKeys()
        val tree = keys.canonical(SpliceJson.sparseTree.encodeToJsonElement(Topology.serializer(), topology)).jsonObject
        return TomlDocument(keys, TomlEmit(keys)).render(tree)
    }
}
