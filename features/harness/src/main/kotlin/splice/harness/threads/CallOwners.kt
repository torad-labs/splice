// NEW: the agent's call (docs/specs/harness.md, decision 12, Beside the client's calls). Which daemon works a kept call:
// two run for a while at a restart, the one that hands over finishing what it started while the next one takes the
// sessions' requests.
package splice.harness.threads

import kotlinx.serialization.Serializable
import kotlin.math.abs

/** A daemon's process, told from a later one of the same id by when it started; null where the system does not say. */
@Serializable
internal data class CallOwner(val pid: Long, val startedMs: Long? = null)

/** Whose calls are this daemon's, which is [process], and whose are those of another that still runs. */
internal class CallOwners(process: ProcessHandle) {
    val self: CallOwner = of(process)

    /** Whether another daemon works [owner]'s calls, and still runs. */
    fun elsewhere(owner: CallOwner?): Boolean = owner != null && owner != self &&
        ProcessHandle.of(owner.pid).filter { it.isAlive && same(of(it), owner) }.isPresent

    private fun of(process: ProcessHandle) =
        CallOwner(process.pid(), process.info().startInstant().map { it.toEpochMilli() }.orElse(null))

    private fun same(live: CallOwner, owner: CallOwner): Boolean {
        val now = live.startedMs ?: return false
        val then = owner.startedMs ?: return false
        return abs(now - then) <= START_SLACK_MS
    }
}

/** why: each process works a start time out from its own reading of the boot time, in whole seconds, and no process id
 *  comes round again that soon. */
private const val START_SLACK_MS = 2_000L
