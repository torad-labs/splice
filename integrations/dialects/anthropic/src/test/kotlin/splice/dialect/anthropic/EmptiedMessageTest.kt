// V4-39: an allowlist-dropped message must never reach the wire with an empty content array.
//
// THE FIXTURE IS THE LIVE SHAPE, not a hand-invented one, because that is the whole reason this
// defect is real rather than theoretical: Claude Code sends exactly this — a user message whose
// entire content is ONE base64 image block — the first time the operator pastes a screenshot with
// no accompanying text. On a head whose allowlist has no `image`, the message was left with nothing and
// the turn 400d. The allowlist below is synthetic: it stands for any such head, not for a shipped profile.
package splice.dialect.anthropic

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import splice.core.util.LogSink

class EmptiedMessageTest {
    private val json = Json

    /** A head whose upstream takes no images. No shipped profile: a synthetic allowlist. */
    private val noImages = PassthroughQuirks(
        providerTag = "claude-no-images",
        request = PassthroughRequestQuirks(
            blockAllowlist = setOf(
                "text",
                "thinking",
                "tool_use",
                "tool_result",
                "server_tool_use",
                "web_search_tool_result",
            ),
        ),
    )

    @Test
    fun `a text-plus-image message keeps its text and loses only the image`() {
        val content = scrub(
            noImages,
            """{"role":"user","content":[{"type":"text","text":"what is wrong here?"},""" +
                """{"type":"image","source":{"type":"base64","media_type":"image/png","data":"$PNG"}}]}""",
        ).single().jsonObject.getValue("content").jsonArray

        assertEquals(1, content.size, "the text survives and no marker is added")
        assertEquals("what is wrong here?", content.single().jsonObject.getValue("text").jsonPrimitive.content)
    }

    @Test
    fun `a message whose blocks all survive is byte-identical`() {
        val request = """{"role":"user","content":[{"type":"text","text":"hello"},{"type":"text","text":"again"}]}"""
        val before = json.parseToJsonElement(request).jsonObject

        assertEquals(
            before.toString(),
            scrub(noImages, request).single().toString(),
            "the fix must not move a byte on the path that was already correct",
        )
    }

    @Test
    fun `an already-empty array and a bare string are the client's shape and are left alone`() {
        assertEquals(
            """{"role":"user","content":[]}""",
            scrub(noImages, """{"role":"user","content":[]}""").single().toString(),
        )
        assertEquals(
            """{"role":"user","content":"just text"}""",
            scrub(noImages, """{"role":"user","content":"just text"}""").single().toString(),
        )
    }

    // Every head but the ones that opted in has NO allowlist, and must be byte-identical to before
    // this existed — including the very image the allowlisted head now answers with a sentence.
    @Test
    fun `with no allowlist the same image rides upstream untouched`() {
        val request = """{"role":"user","content":[{"type":"image","source":{"type":"base64",""" +
            """"media_type":"image/png","data":"$PNG"}}]}"""

        assertEquals(
            json.parseToJsonElement(request).jsonObject.toString(),
            scrub(PassthroughQuirks(providerTag = "kimi"), request).single().toString(),
        )
    }

    // THE COMPOSITION of the two features, which nothing else pins: one call both reports the drop
    // on the anomaly channel (83a76be1) and leaves the message with a substitute block (V4-39).
    // A fake sink collecting into a list — never a real one.
    @Test
    fun `an emptied message both logs its dropped type and carries the substitute block`() {
        val logged = mutableListOf<String>()
        val scrubber = PassthroughMessageScrubber(
            noImages,
            PassthroughCacheControl(false),
            log = LogSink { line -> logged += line },
        )

        val content = scrubber.scrubMessages(
            json.parseToJsonElement(
                """[{"role":"user","content":[{"type":"image","source":{"type":"base64",""" +
                    """"media_type":"image/png","data":"$PNG"}}]}]""",
            ),
        ).single().jsonObject.getValue("content").jsonArray

        assertEquals(1, logged.size, "one line for the drop, latched per type: $logged")
        assertTrue(logged.single().contains("'image'"), logged.single())
        assertEquals(1, content.size, "and the message still tells the model something")
        assertTrue(
            content.single().jsonObject.getValue("text").jsonPrimitive.content.contains("omitted by"),
            content.single().toString(),
        )
    }

    /** Takes ONE message and returns the scrubbed MESSAGES ARRAY, which is what scrubMessages
     *  consumes — the single-message shape above is the readable form, the array is the wire's. */
    private fun scrub(quirks: PassthroughQuirks, message: String): JsonArray =
        PassthroughMessageScrubber(quirks, PassthroughCacheControl(false))
            .scrubMessages(json.parseToJsonElement("[$message]"))
}

/** A one-pixel PNG, encoded the way Claude Code sends a pasted screenshot. */
private const val PNG =
    "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mNk+M9QDwADhgGAWjR9awAAAABJRU5ErkJggg=="
