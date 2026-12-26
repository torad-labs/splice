// NEW: splice.toml's `[modes.<name>]` tables (modes/README.md), read apart from the schema decode the way capability
// tables are: the parse takes them out of the text, and what they set rides the topology.
package splice.topology

import splice.core.capability.CapabilityText
import splice.core.capability.CapabilityToml
import splice.core.mode.MODE_TABLES

internal object ModeTables {
    /** [text] with its `[modes.<name>]` tables taken out (same line count), and those tables. */
    fun split(text: String): CapabilityText = CapabilityToml.split(text, MODE_TABLES)
}
