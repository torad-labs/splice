// Before Oct 26, 2026 the daemon saved an image a script showed cut at 64 KiB, and a conversation from then gets each one
// whole again from the tool result it came from. Two screenshots can start with the same 64 KiB. Then nothing saved says
// which one the script showed where, so GPT reads that an image is missing there, and never the wrong picture. Both
// pictures still reach GPT beside the output, as the results they are.
//
// Driven the way Claude Code drives a codex head in code mode, through /v1/messages, with a restart in between. What is
// checked is what GPT's backend received.
package splice.app.provider

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.util.JsonScalars
import splice.dialect.responses.media.ResponsesImages
import splice.head.scripted.withScriptedHeads
import splice.upstream.codemode.CodeModeCall
import splice.upstream.codemode.CodeModeStep
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.Base64
import javax.imageio.ImageIO

private const val DATA_URL = "data:image/png;base64,"

/** What the old daemon kept of a value: this many bytes, its marker included. */
private const val OLD_CUT = 65_536

/** Bytes that follow the picture in its file: they take both files past the old cut, so only their ends differ. */
private const val SAME_BYTES = 60_000

class CodeModeSavedImageMatchTest {
    @Test
    fun `two saved images cut to the same start are never shown to GPT as one another`(
        @TempDir tmp: Path,
    ) = runBlocking {
        val pictures = listOf("one", "two").map(::picture)
        val shown = pictures.map { url ->
            buildJsonObject {
                put("type", "input_image")
                put("image_url", DATA_URL + url)
            }
        }
        val reads = List(2) { CodeModeCall("read-$it", "Read", JsonObject(emptyMap())) }
        val steps = listOf(CodeModeStep.Calls(reads), CodeModeStep.Completed("", content = shown))
        val head = CodeModeRigHead(webSocket = false, runtime = { CodeModeStepRuntime(steps) })
        val gpt = ScriptedGpt()
        val talk = CodeModeConversation("synthetic-saved-images", "Compare the two synthetic screenshots.")
        withScriptedHeads(tmp) {
            val rig = CodeModeRig.start(this, tmp, BackendLedger(this, gpt), head)
            val ids = talk.answered(rig.turn(talk, gpt.exec("steps")))
            talk.messages += results(ids.zip(pictures))
            talk.answered(rig.turn(talk, gpt.answer("They differ.")))
        }
        saveAsBefore(tmp.resolve("records-codex"))

        withScriptedHeads(tmp) {
            val ledger = BackendLedger(this, gpt)
            val rig = CodeModeRig.start(this, tmp, ledger, head)
            talk.user("Where do they differ?")
            rig.turn(talk, gpt.answer("At the end."))

            val sent = ledger.reads().last().input
            val output = sent.single { JsonScalars.str(it, "type") == "custom_tool_call_output" }
            val parts = output.getValue("output").jsonArray.drop(1).map { it.jsonObject }
            val read = parts.map { JsonScalars.str(it, "image_url") ?: JsonScalars.str(it, "text") }
            assertEquals(List(2) { ResponsesImages.NOTICE }, read) { ledger.summary(rig) }
            val beside = JsonArray(sent - output).toString()
            assertTrue(pictures.all { it in beside }) { "a result's own picture is gone\n${ledger.summary(rig)}" }
        }
    }

    /** A real picture, then bytes no reader looks at, the last of them [end]: complete, and past the old cut. */
    private fun picture(end: String): String {
        val bytes = ByteArrayOutputStream()
        check(ImageIO.write(BufferedImage(8, 8, BufferedImage.TYPE_INT_RGB), "png", bytes))
        return Base64.getEncoder().encodeToString(bytes.toByteArray() + ByteArray(SAME_BYTES) + end.toByteArray())
    }

    private fun results(answers: List<Pair<String, String>>): JsonObject = buildJsonObject {
        put("role", "user")
        putJsonArray("content") {
            answers.forEach { (id, data) ->
                addJsonObject {
                    put("type", "tool_result")
                    put("tool_use_id", id)
                    putJsonArray("content") {
                        addJsonObject {
                            put("type", "image")
                            putJsonObject("source") {
                                put("type", "base64")
                                put("media_type", "image/png")
                                put("data", data)
                            }
                        }
                    }
                }
            }
        }
    }

    /** Makes [records] what the old daemon left: each image of a script's output cut, the results' own pictures whole,
     *  and no journal of what GPT was last sent, which came later. */
    private fun saveAsBefore(records: Path) {
        val journals = Files.list(records).use { files -> files.filter { "$it".endsWith(".jsonl") }.toList() }
        journals.forEach { journal ->
            val lines = Files.readAllLines(journal).map { line ->
                if (line.isBlank()) line else cut(Json.parseToJsonElement(line), inOutput = false).toString()
            }
            Files.write(journal, lines)
        }
        assertTrue(journals.any { " chars]" in Files.readString(it) }, "no saved script output holds an image")
        records.resolve("history").toFile().deleteRecursively()
    }

    private fun cut(element: JsonElement, inOutput: Boolean): JsonElement = when (element) {
        is JsonObject -> JsonObject(
            element.mapValues { (name, value) ->
                if (inOutput && name == "image_url") {
                    JsonPrimitive(cut(JsonScalars.str(element, name).orEmpty()))
                } else {
                    cut(value, inOutput || name == "nativeOutput")
                }
            },
        )
        is JsonArray -> JsonArray(element.map { cut(it, inOutput) })
        is JsonPrimitive -> element
    }

    private fun cut(url: String): String {
        val kept = OLD_CUT - " [truncated 00000 chars]".length
        return url.take(kept) + " [truncated ${url.length - kept} chars]"
    }
}
