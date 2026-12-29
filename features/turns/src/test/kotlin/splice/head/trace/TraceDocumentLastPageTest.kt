// NEW: a captured text that fills its last page exactly ends there: no further page is offered, which would be empty.
package splice.head.trace

import io.ktor.http.HttpStatusCode
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path

private const val PAGE_CHARS = 16_384

class TraceDocumentLastPageTest {
    /** The length of the first page's text at [path], and where it says the next one begins. */
    private fun firstPage(dir: Path, body: String, path: String): Pair<Int, Any?> {
        val (status, text) = TraceDocumentPages(dir, body).page(path)
        assertEquals(HttpStatusCode.OK, status, text)
        val page = Json.parseToJsonElement(text).jsonObject
        return page.getValue("value").jsonPrimitive.content.length to page["next"]
    }

    @Test
    fun `a string of exactly one page has no next page`(@TempDir dir: Path) {
        val body = """{"text":"${"a".repeat(PAGE_CHARS)}"}"""
        assertEquals(PAGE_CHARS to JsonNull, firstPage(dir, body, "/text"))
    }

    @Test
    fun `a body that is not JSON, of exactly one page, has no next page`(@TempDir dir: Path) {
        assertEquals(PAGE_CHARS to JsonNull, firstPage(dir, "x".repeat(PAGE_CHARS), ""))
    }

    @Test
    fun `a string whose last pair straddles the page's end has no next page`(@TempDir dir: Path) {
        val body = """{"text":"${"a".repeat(PAGE_CHARS - 1)}🦊"}"""
        assertEquals(PAGE_CHARS + 1 to JsonNull, firstPage(dir, body, "/text"))
    }

    @Test
    fun `a string one character longer than a page has a next page`(@TempDir dir: Path) {
        val body = """{"text":"${"a".repeat(PAGE_CHARS + 1)}"}"""
        assertEquals(PAGE_CHARS to JsonPrimitive(PAGE_CHARS), firstPage(dir, body, "/text"))
    }
}
