package splice.provider.antigravity.door

import kotlinx.coroutines.CompletableDeferred

/**
 * Desktop closed its HTTP stream with tool_use. Only its matching tool_result can open the
 * next one. Meanwhile the same ACP reader can run a signed correction on the same session.
 */
internal class DesktopToolPause(val original: ActivePrompt) : DoorAgySink {
    val output = PausedOutput()
    private var driver: PromptDriver? = null

    @Volatile
    private var callback = CompletableDeferred<Unit>()

    fun returning() {
        callback.complete(Unit)
    }

    /** Called with the session lock. A partial result hands the reader back to the pause. */
    fun arm(): CompletableDeferred<Unit> = CompletableDeferred<Unit>().also { callback = it }

    suspend fun waitForForce(port: DoorInput, returning: CompletableDeferred<Unit>): Boolean {
        if (driver != null) return true
        return port.awaitForce(returning)
    }

    suspend fun read(returning: CompletableDeferred<Unit>, create: PromptDriver) {
        if (callback !== returning || returning.isCompleted) return
        val reader = driver ?: create.also { driver = it }
        reader.untilCallback(returning)
    }

    fun reader(): PromptDriver? = driver

    suspend fun attach(
        reader: PromptDriver,
        sink: DoorAgySink,
        steer: CompletableDeferred<List<String>>,
    ): DoorAgyTurnResult {
        if (driver == null) return reader.drive()
        return reader.drive(sink, steer)
    }

    override suspend fun onThinking(text: String) = output.append(PausedOutput.Kind.THOUGHT, text)
    override suspend fun onText(text: String) = output.append(PausedOutput.Kind.TEXT, text)
    override suspend fun onNotice(text: String) = output.append(PausedOutput.Kind.NOTICE, text)

    override suspend fun onToolUse(id: String, name: String, inputJson: String): Unit =
        error("Desktop tool dispatch needs the callback stream")
}
