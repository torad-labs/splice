package splice.topology

import splice.core.capability.CapabilityToml
import splice.core.mode.MODE_TABLES
import splice.core.topology.desktop.DesktopToml
import splice.core.topology.mods.ModsToml

/** splice.toml split into what the schema decodes ([rest]) and the tables read apart from it, the same way for a start
 *  and for every other read. */
internal class TopologyFileParts(text: String) {
    val capabilities = CapabilityToml.split(text)
    val modes = CapabilityToml.split(capabilities.rest, MODE_TABLES)
    val mods = ModsToml(modes.rest).split()
    val desktop = DesktopToml.split(mods.rest)
    val rest: String get() = desktop.rest
}
