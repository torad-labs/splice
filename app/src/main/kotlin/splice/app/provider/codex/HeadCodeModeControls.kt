package splice.app.provider.codex

import splice.codemode.bridge.CodexCodeModeBridge
import splice.codemode.bridge.state.kept.CodeModeKeptStore
import java.util.concurrent.ConcurrentHashMap

/** The actual bridge assembled for each head, read by explicit conversation controls at request time. */
internal class HeadCodeModeControls(internal val liveness: CodeModeSessionLiveness? = null) {
    private val bridges = ConcurrentHashMap<String, CodexCodeModeBridge>()

    internal fun register(head: String, bridge: CodexCodeModeBridge?) {
        if (bridge == null) bridges.remove(head) else bridges[head] = bridge
    }

    internal fun remove(head: String, bridge: CodexCodeModeBridge) {
        bridges.remove(head, bridge)
    }

    internal fun bridge(head: String): CodexCodeModeBridge? = bridges[head]

    /** Repository-level maintenance handles for every currently open Code Mode head. */
    internal fun keptStores(): Map<String, CodeModeKeptStore> =
        bridges.mapValues { (_, bridge) -> bridge.keptStore() }
}
