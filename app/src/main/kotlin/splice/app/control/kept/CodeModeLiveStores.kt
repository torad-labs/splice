// NEW: W3-Cleanup — live open Code Mode repository lookup for Settings census/clear, history cuts,
// and closed-store removal guards. Replaces InUseFileStamp's raw Path-exclusion workaround so open
// stores handle census/trim/clear internally and closed-store removal never unlinks an open store.
package splice.app.control.kept

import splice.codemode.bridge.state.kept.CodeModeKeptStore

/** Lookup of currently open Code Mode repositories by head key, read fresh at each operation. */
internal interface CodeModeLiveStores {
    fun open(): Map<String, CodeModeKeptStore>
}

/** Default lookup when no live Code Mode bridges are wired (boot sweep or standalone tests). */
internal class NoLiveCodeModeStores : CodeModeLiveStores {
    override fun open(): Map<String, CodeModeKeptStore> = emptyMap()
}
