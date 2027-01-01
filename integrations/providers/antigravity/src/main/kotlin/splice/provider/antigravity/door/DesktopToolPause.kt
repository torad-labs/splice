package splice.provider.antigravity.door

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.selects.select

/**
 * Desktop closed its HTTP stream with tool_use. Only its matching tool_result can open the
 * next one. Meanwhile the same ACP reader can run a signed correction on the same session.
 */
internal class DesktopToolPause(val original: ActivePrompt) : DoorAgySink {
    private val output = mutableListOf<Part>()
    private var driver: PromptDriver? = null
    private var terminal: DoorAgyTurnResult? = null

    @Volatile
    private var callback = CompletableDeferred<Unit>()

    fun returning() {
        callback.complete(Unit)
    }

    /** Called with the session lock. A partial result hands the reader back to the pause. */
    fun arm(): CompletableDeferred<Unit> = CompletableDeferred<Unit>().also { callback = it }

    suspend fun waitForForce(port: DoorInput, returning: CompletableDeferred<Unit>): Boolean {
        if (driver != null) return terminal == null
        return select {
            returning.onAwait { false }
            port.interrupt().onAwait { true }
        }
    }

    suspend fun read(returning: CompletableDeferred<Unit>, create: PromptDriver) {
        if (callback !== returning || returning.isCompleted || terminal != null) return
        val reader = driver ?: create.also { driver = it }
        terminal = reader.untilCallback(returning)
    }

    fun reader(): PromptDriver? = driver

    suspend fun attach(reader: PromptDriver, sink: DoorAgySink): DoorAgyTurnResult {
        for (part in output) {
            when (part.kind) {
                Kind.TEXT -> sink.onText(part.text.toString())
                Kind.THOUGHT -> sink.onThinking(part.text.toString())
                Kind.NOTICE -> sink.onNotice(part.text.toString())
            }
        }
        output.clear()
        return terminal ?: reader.attached(sink)
    }

    private fun append(kind: Kind, text: String) {
        if (text.isEmpty()) return
        val part = output.lastOrNull()?.takeIf { it.kind == kind }
            ?: Part(kind).also { output.add(it) }
        part.text.append(text)
    }

    override suspend fun onThinking(text: String) = append(Kind.THOUGHT, text)
    override suspend fun onText(text: String) = append(Kind.TEXT, text)
    override suspend fun onNotice(text: String) = append(Kind.NOTICE, text)

    override suspend fun onToolUse(id: String, name: String, inputJson: String): Unit =
        error("Desktop tool dispatch needs the callback stream")

    private enum class Kind { TEXT, THOUGHT, NOTICE }
    private class Part(val kind: Kind, val text: StringBuilder = StringBuilder())
}
