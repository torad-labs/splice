// NEW: W3-Cleanup — live repository adapter implementing CodeModeKeptStore for a running head.
// Routes census, age-trim, and clear through the live registry trimmer and upstream history store
// so active turns, running cells, and handover-held conversations are never disturbed and live
// storage files are never blindly unlinked externally.
package splice.codemode.bridge.state.kept

import splice.codemode.bridge.CodeModeStateLocation
import splice.codemode.bridge.CodexCodeModeRegistry
import splice.codemode.bridge.clientscripts.ClientScriptOutputs
import splice.codemode.bridge.history.CodeModeUpstreamHistory
import splice.codemode.bridge.state.CodeModeTurnLocks

/** Live [CodeModeKeptStore] backed by an open [CodexCodeModeRegistry] and [CodeModeUpstreamHistory]. */
internal class LiveCodeModeKeptStore(
    private val location: CodeModeStateLocation,
    private val registry: CodexCodeModeRegistry,
    private val history: CodeModeUpstreamHistory,
    private val locks: CodeModeTurnLocks,
    private val clientScripts: ClientScriptOutputs,
) : CodeModeKeptStore {
    private val artifacts = CodeModeStoreArtifacts()

    override fun census(): CodeModeKeptCensus = artifacts.census(location.dir, location.legacyFile)

    override fun trimBefore(beforeMs: Long) {
        // Asked again for each conversation: a turn may start while the trim runs, and its conversation then stays.
        val active = CodeModeActiveConversations { locks.active() + registry.trimmer.busyKeys() }
        val heldDigests = registry.files.held.digests()
        registry.trimmer.trimBefore(beforeMs, active)
        history.kept.trimBefore(beforeMs, active, heldDigests)
        // A live conversation's outputs stay in memory, so clearing the disk changes nothing it sends.
        clientScripts.trimBefore(beforeMs)
    }

    override fun clear() {
        trimBefore(Long.MAX_VALUE)
    }
}
