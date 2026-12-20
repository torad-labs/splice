package splice.codemode.bridge.stream

import splice.codemode.bridge.state.CodeModeSessionEnd
import splice.codemode.bridge.state.lease.CodeModeSessionAlive

/** Record cleanup does not imply death of a native client session or its stored values and yielded cells. */
internal class CodeModeNativeSessions(
    private val cells: CodeModeNativeCells,
    private val alive: CodeModeSessionAlive,
    private val close: CodeModeSessionEnd,
) {
    fun ended(): List<String> = cells.services.endedSessions(alive)

    fun closeSession(key: String) {
        val owner = cells.services.nativeSession(key)
        val client = cells.services.clientSession(key)
        if (client != null && alive(client) != false) return
        cells.closeSession(key)
        close(owner)
    }
}
