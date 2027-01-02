// What a machine that still shares its door answers `GET /door/launch` with: what `claude` on another machine launches
// with to run on that machine's door. `splice remote add` and Claude Desktop's `--door` read it (RemoteDoor), from a
// machine on a build before share mode was removed; this build no longer answers it.
package splice.share.server

import kotlinx.serialization.Serializable

/** What a launch of `claude` on another machine is built from: the [machine] that serves it, the [window] its
 *  sessions declare, the selector a session starts on ([model], null with no account signed in) and the picker's
 *  [rows], in splice.toml's order of heads. */
@Serializable
public data class SharedDoorLaunch(
    val machine: String,
    val window: Long,
    val model: String? = null,
    val rows: List<SharedDoorRow> = emptyList(),
    /** #791: the client timeout a session there must outlive, the longest wall of that machine's providers; absent
     *  from a machine before it, and null while it has none. */
    val wallMs: Long? = null,
)

/** One row of the picker: the selector a pick sends, the model's label, and the command its head runs as there. */
@Serializable
public data class SharedDoorRow(
    val model: String,
    val label: String,
    val command: String,
)
