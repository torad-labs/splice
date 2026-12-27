package splice.core.prompt

import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path

class HeadSystemPromptTest {

    @TempDir
    lateinit var tmp: Path

    @Test
    fun `an absent config resolves nothing`() {
        assertNull(HeadSystemPrompt().resolve())
    }

    @Test
    fun `an empty inline prompt resolves nothing rather than an empty prompt`() {
        assertNull(HeadSystemPrompt(text = "", source = "head:codex").resolve())
    }

    @Test
    fun `setting both inline text and a file is a config error, never silent precedence`() {
        val failure = assertThrows(IllegalArgumentException::class.java) {
            HeadSystemPrompt(text = "inline", file = "standing.md", source = "head:codex")
        }

        assertTrue(failure.message?.contains("both") == true, failure.message)
    }

    @Test
    fun `an unreadable file is a config error, never an empty prompt`() {
        val failure = assertThrows(IllegalArgumentException::class.java) {
            HeadSystemPrompt(
                file = "standing.md",
                configDir = tmp,
                source = "head:codex",
                readFile = SystemPromptFileRead { throw IOException("permission denied") },
            )
        }

        assertTrue(failure.message?.contains("head:codex") == true, failure.message)
    }

    /** V4-172: the zero-byte file a botched write leaves used to skip validation, resolve to null and
     *  strip nothing forever while doctor printed a row saying the field was being edited. */
    @Test
    fun `an empty strip pattern source is a load error, not a layer that silently strips nothing`() {
        val file = Files.writeString(tmp.resolve("hedges.strip"), "")

        val failure = assertThrows(IllegalArgumentException::class.java) {
            HeadSystemPrompt(
                file = file.toString(),
                mode = SystemPromptMode.STRIP,
                readFile = SystemPromptFileRead { Files.readString(it) },
                source = "head:boreal",
            )
        }

        assertTrue(failure.message!!.contains("names no pattern"), failure.message)
    }
}
