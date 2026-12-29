// A code-mode engine whose close fails must cost the client nothing but that engine: the turn that let the script go
// goes on, and a start that could not be saved is reported as the storage failure it was.
//
// Driven as Claude Code drives a codex head in code mode, through /v1/messages, with a runtime whose cells throw when
// they are closed.
package splice.app.provider

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.head.scripted.withScriptedHeads
import splice.upstream.codemode.NativeCodeModeCell
import splice.upstream.codemode.NativeCodeModeLifecycle
import splice.upstream.codemode.NativeCodeModeOptions
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path

class CodeModeFailedCloseTest {
    @Test
    fun `a parked script whose engine fails to close does not fail the turn that superseded it`(
        @TempDir tmp: Path,
    ) = runBlocking {
        withScriptedHeads(tmp) {
            val gpt = ScriptedGpt()
            val ledger = BackendLedger(this, gpt)
            val head = CodeModeRigHead(webSocket = false, runtime = { FailingCloseRuntime() })
            val rig = CodeModeRig.start(this, tmp, ledger, head)
            val talk = CodeModeConversation("failed-close", "Read the synthetic file.")
            ledger.toolCall(talk, rig.turn(talk, gpt.exec("cell:c1 read")), rig)

            // The person interrupts: the client forgets the call it was asked for and sends something else.
            talk.messages.removeAt(talk.messages.lastIndex)
            talk.user("Never mind the file. Say hello.")
            val answer = rig.turn(talk, gpt.answer("Hello."))

            assertNull(answer.error, answer.describe())
            assertEquals("Hello.", answer.text, answer.describe())
        }
    }

    @Test
    fun `a script start that cannot be saved says so when its engine also fails to close`(
        @TempDir tmp: Path,
    ) = runBlocking {
        withScriptedHeads(tmp) {
            val gpt = ScriptedGpt()
            val ledger = BackendLedger(this, gpt)
            val folder = BlockableFolder(tmp.resolve("records-codex"))
            val head = CodeModeRigHead(
                webSocket = false,
                runtime = { FailingCloseRuntime(started = folder::block, closing = folder::free) },
            )
            val rig = CodeModeRig.start(this, tmp, ledger, head)
            val talk = CodeModeConversation("unsaved-start", "Read the synthetic file.")

            val answer = rig.turn(talk, gpt.exec("cell:c1 read"))

            val told = answer.error?.message.orEmpty()
            assertTrue("save its code-mode state because storage I/O failed" in told, "$told\n${answer.describe()}")
        }
    }
}

/** The head's records folder, which a plain file can stand in the way of. */
private class BlockableFolder(private val dir: Path) {
    private val aside = dir.resolveSibling("records-aside")

    /** Puts the file in the folder's place. A save already under way can make the folder again first, so that one goes
     *  aside too. */
    fun block() {
        Files.move(dir, aside)
        var remade = 0
        while (!dir.toFile().createNewFile()) Files.move(dir, dir.resolveSibling("records-remade-${remade++}"))
    }

    fun free() {
        if (Files.isDirectory(dir)) return
        Files.delete(dir)
        Files.move(aside, dir)
    }
}

/** The scripted runtime, with cells that throw once [closing] ran. */
private class FailingCloseRuntime(
    private val started: () -> Unit = {},
    private val closing: () -> Unit = {},
) : NativeCodeModeLifecycle {
    private val scripted = ScriptedCodeModeRuntime()

    override suspend fun startNativeSession(
        sessionKey: String,
        source: String,
        tools: Set<String>,
        descriptions: Map<String, String>,
        options: NativeCodeModeOptions,
    ): NativeCodeModeCell =
        FailingCloseCell(scripted.startNativeSession(sessionKey, source, tools, descriptions, options), closing)
            .also { started() }

    override fun close() = Unit
}

private class FailingCloseCell(cell: NativeCodeModeCell, private val closing: () -> Unit) : NativeCodeModeCell by cell {
    override fun close() {
        closing()
        throw IOException("the synthetic engine did not close")
    }
}
