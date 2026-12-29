// What a Responses head sends upstream for a tool schema it normalizes and for a picture it was given, read from the
// request an HTTP upstream receives.
package splice.provider.openai

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.util.Base64

private const val DEFS_KEY = "\$defs"

class ResponsesRequestShapesTest {
    private lateinit var rig: ResponsesHeadRig

    @BeforeEach
    fun setUp(@TempDir tmp: Path) = runBlocking {
        val quirks = OpenAiQuirks().defaultQuirks()
        rig = ResponsesHeadRig(tmp, quirks.copy(tools = quirks.tools.copy(normalizeToolSchemas = true)))
        rig.start()
    }

    @AfterEach
    fun tearDown() = runBlocking { rig.stop() }

    /** The parameters the upstream is sent for a tool declared with [schema]. */
    private suspend fun parametersFor(schema: String): JsonElement {
        rig.turn(""""messages":[{"role":"user","content":"go"}],"tools":[{"name":"look","input_schema":$schema}]""")
        return rig.sent.getValue("tools").jsonArray.single().jsonObject.getValue("parameters")
    }

    /** The names of the definitions left of [definition] for a tool that refers to [ref]. */
    private fun definitionsKept(ref: String, definition: String): Set<String> = runBlocking {
        val parameters = parametersFor(
            """{"type":"object","properties":{"x":{"$REF_KEY":"#/$DEFS_KEY/$ref"}},""" +
                """"$DEFS_KEY":{"$definition":{"type":"string"}}}""",
        )
        parameters.jsonObject[DEFS_KEY]?.jsonObject?.keys.orEmpty()
    }

    @Test
    fun `a reference that mixes plain accents and escapes keeps its definition`() {
        assertEquals(setOf("café name"), definitionsKept(ref = "café%20name", definition = "café name"))
        assertEquals(setOf("café"), definitionsKept(ref = "caf%C3%A9", definition = "café"))
    }

    @Test
    fun `a reference whose escapes are not two hex digits or not text names nothing`() {
        assertEquals(emptySet<String>(), definitionsKept(ref = "%+1", definition = "\\u0001"))
        assertEquals(emptySet<String>(), definitionsKept(ref = "caf%E9", definition = "caf\\ufffd"))
    }

    @Test
    fun `a schema whose properties are not a table is sent as written`() = runBlocking {
        val schema = """{"type":"object","properties":true,"title":"kept"}"""
        assertEquals(Json.parseToJsonElement(schema), parametersFor(schema))
    }

    /** What the upstream receives of a message holding only [jpeg]. */
    private suspend fun pictureSent(jpeg: ByteArray): String {
        val data = Base64.getEncoder().encodeToString(jpeg)
        rig.turn(
            """"messages":[{"role":"user","content":[{"type":"image","source":""" +
                """{"type":"base64","media_type":"image/jpeg","data":"$data"}}]}]""",
        )
        return rig.sent.getValue("input").toString()
    }

    @Test
    fun `a jpeg cut inside its scan is left out though its thumbnail is whole`() = runBlocking {
        val sent = pictureSent(CUT_JPEG)
        assertTrue(sent.contains("[Image omitted: incomplete or invalid image data."), sent)
        assertFalse(sent.contains("input_image"), sent)
    }

    @Test
    fun `a whole jpeg with a restart marker, a stuffed byte and padding is sent`() = runBlocking {
        val sent = pictureSent(CUT_JPEG + bytes(0xFF, 0xD9, 0, 0))
        assertTrue(sent.contains("data:image/jpeg;base64,"), sent)
        assertFalse(sent.contains("Image omitted"), sent)
    }
}

private const val REF_KEY = "\$ref"

private fun bytes(vararg values: Int): ByteArray = ByteArray(values.size) { values[it].toByte() }

/** SOI, an APP1 segment holding a thumbnail with its own SOI and EOI, a 16x16 frame header, then a scan that stops. */
private val CUT_JPEG: ByteArray =
    bytes(0xFF, 0xD8) +
        bytes(0xFF, 0xE1, 0, 8, 0xFF, 0xD8, 0, 0, 0xFF, 0xD9) +
        bytes(0xFF, 0xC0, 0, 17, 8, 0, 16, 0, 16, 3, 1, 0x11, 0, 2, 0x11, 0, 3, 0x11, 0) +
        bytes(0xFF, 0xDA, 0, 12, 3, 1, 0, 2, 0, 3, 0, 0, 63, 0) +
        bytes(0x12, 0xFF, 0, 0x34, 0xFF, 0xD0, 0x56)
