// NEW: Jan 2, 2027. Share mode is removed: the listener that answered another machine by its address, `splice share`
// and `[share]` as a setting. A splice.toml from before still has the table, and a start neither boots past it in
// silence nor repairs the file: it is a finding, said by key path with what replaces it, and the table is left out.
package splice.topology

import splice.core.topology.Topology
import splice.core.topology.TopologyFinding

/** `[share]` in a file from before share mode was removed. A table that had sharing on names something this machine
 *  did, so a restart and an upgrade ask before they go on without it; one that had it off set nothing. */
internal class RetiredShareCheck(private val topology: Topology) {
    fun findings(): List<TopologyFinding> = listOfNotNull(
        topology.share?.let { share ->
            val why = if (share.enabled) SHARE_REMOVED else SHARE_REMOVED_UNUSED
            TopologyFinding(SHARE_TABLE, why, inert = !share.enabled)
        },
    )
}

// What a file that still turns share mode on is told. It names what this machine does, and no command for the other
// machine, so it stays true whatever that machine presents the key with.
private const val SHARE_REMOVED =
    "share mode is removed, so this machine no longer answers another machine by its address; each of your other " +
        "machines now uses this one's server listener with a device key made here (`splice server key create " +
        "--person <owner> --device <name>`); then remove the [share] table"

private const val SHARE_REMOVED_UNUSED =
    "share mode is removed, and this table had it off, so it sets nothing; remove the [share] table"
