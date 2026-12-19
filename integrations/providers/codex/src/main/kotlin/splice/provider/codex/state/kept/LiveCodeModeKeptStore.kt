// NEW: W3-Cleanup — live repository adapter implementing CodeModeKeptStore for a running head.
// Routes census, age-trim, and clear through the live registry trimmer and upstream history store
// so active turns, running cells, and handover-held conversations are never disturbed and live
// storage files are never blindly unlinked externally.
package splice.provider.codex.state.kept

import splice.provider.codex.CodeModeStateLocation
import splice.provider.codex.CodexCodeModeRegistry
import splice.provider.codex.history.CodeModeUpstreamHistory
import splice.provider.codex.state.CodeModeTurnLocks

/** Live [CodeModeKeptStore] backed by an open [CodexCodeModeRegistry] and [CodeModeUpstreamHistory]. */
internal class LiveCodeModeKeptStore(
    private val location: CodeModeStateLocation,
    private val registry: CodexCodeModeRegistry,
    private val history: CodeModeUpstreamHistory,
    private val locks: CodeModeTurnLocks,
) : CodeModeKeptStore {
    private val artifacts = CodeModeStoreArtifacts()

    override fun census(): CodeModeKeptCensus = artifacts.census(location.dir, location.legacyFile)

    override fun trimBefore(beforeMs: Long) {
        val active = locks.active() + registry.trimmer.busyKeys()
        val heldDigests = registry.files.held.digests()
        registry.trimmer.trimBefore(beforeMs, active)
        history.kept.trimBefore(beforeMs, active, heldDigests)
    }

    override fun clear() {
        trimBefore(Long.MAX_VALUE)
    }
}
