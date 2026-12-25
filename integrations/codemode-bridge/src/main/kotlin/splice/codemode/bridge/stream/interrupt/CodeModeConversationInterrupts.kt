package splice.codemode.bridge.stream.interrupt

import splice.codemode.bridge.CodeModeInterruptOutcome
import splice.codemode.bridge.CodexCodeModeRegistry
import splice.codemode.bridge.clientscripts.ClientScripts
import splice.codemode.bridge.state.CodeModeTurnIdentity

/** User interruption retires live execution, of the parked path and of the client's own scripts, while accepted
 *  callbacks retain their durable ownership. */
internal class CodeModeConversationInterrupts(
    private val registry: CodexCodeModeRegistry,
    private val clientScripts: ClientScripts,
) {
    suspend fun interrupt(sessionId: String, conversationKey: String): CodeModeInterruptOutcome {
        require(sessionId.isNotBlank()) { "A client session identity is required" }
        val conversation = CodeModeTurnIdentity().conversationId(sessionId, conversationKey)
        val parked = registry.nativeCells.interrupt(conversation, sessionId)
        if (parked is CodeModeInterruptOutcome.Interrupted) {
            val ended = parked.cells.filter { it.terminated && it.failure == null }.mapTo(HashSet()) { it.cellId }
            registry.interruptionRecords.interrupt(conversation, ended)
        }
        val run = clientScripts.interrupt(conversation) ?: return parked
        val before = (parked as? CodeModeInterruptOutcome.Interrupted)?.cells.orEmpty()
        return CodeModeInterruptOutcome.Interrupted(before + run)
    }
}
