// A daemon from before the history journals kept a conversation's history in one file, and that file can hold no post yet.
// The conversation goes on after the upgrade, now and after the next restart, and its first post takes the number the old
// file had reserved for it.
//
// Driven the way Claude Code drives a codex head in code mode, through /v1/messages, over the files the old daemon left.
package splice.app.provider

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.util.JsonScalars
import splice.head.scripted.withScriptedHeads
import java.nio.file.Files
import java.nio.file.Path

private const val RESERVED = 7
private const val FIRST_ANSWER = "synthetic first answer"
private const val SECOND_ANSWER = "synthetic second answer"

class CodeModeEmptyHistoryTest {
    @Test
    fun `a conversation whose old history file holds no post is answered after the upgrade and after a restart`(
        @TempDir tmp: Path,
    ) = runBlocking {
        val gpt = ScriptedGpt()
        // The conversation as it is saved now names the file and the key the old daemon saved it under.
        said(tmp, gpt, conversation(), FIRST_ANSWER)
        val journal = Files.list(tmp.resolve("records-codex/history")).use { files ->
            files.filter { "$it".endsWith(".jsonl") }.toList().single()
        }
        val old = buildJsonObject {
            put("key", JsonScalars.str(firstLine(journal), "key"))
            putJsonArray("posts") {}
            put("nextId", RESERVED)
        }
        Files.delete(journal)
        Files.writeString(journal.resolveSibling(journal.fileName.toString().removeSuffix("l")), old.toString())

        val talk = conversation()
        said(tmp, gpt, talk, FIRST_ANSWER)
        assertEquals(RESERVED, JsonScalars.int(firstLine(journal)["post"]?.jsonObject, "id"))
        talk.user("Go on.")
        said(tmp, gpt, talk, SECOND_ANSWER)
    }

    private fun conversation() = CodeModeConversation("synthetic-empty-history", "Start the synthetic task.")

    private fun firstLine(journal: Path): JsonObject =
        Json.parseToJsonElement(Files.readAllLines(journal).first()).jsonObject

    /** A daemon starts on the files in [tmp], answers [talk]'s next request with [words], and stops. */
    private suspend fun said(tmp: Path, gpt: ScriptedGpt, talk: CodeModeConversation, words: String) =
        withScriptedHeads(tmp) {
            val ledger = BackendLedger(this, gpt)
            val rig = CodeModeRig.start(this, tmp, ledger, webSocket = false)
            val answer = rig.turn(talk, gpt.answer(words))
            talk.answered(answer)
            assertEquals(words, answer.text) { "${answer.describe()}\n${ledger.summary(rig)}" }
        }
}
