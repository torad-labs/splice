// NEW: V4-257 — the client grammar ClaudeArgv logs an argv by, case by case: what commander takes as an
// option's value is kept, what it takes as the prompt is withheld, and what nothing places fails closed.
package splice.client

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class ClaudeArgvTest {

    private fun logged(vararg args: String): List<String> = ClaudeArgv.promptFree(listOf("claude", *args))

    @Test
    fun `an option's value is kept, spaced, glued or after an equals sign`() {
        assertEquals(listOf("claude", "--model", "opus"), logged("--model", "opus"))
        assertEquals(listOf("claude", "--model=opus"), logged("--model=opus"))
        assertEquals(listOf("claude", "-rabc", "<3 chars withheld>"), logged("-rabc", "fix"))
        assertEquals(listOf("claude", "-r", "abc"), logged("-r", "abc"))
    }

    @Test
    fun `an optional value is taken only when the next word is not a flag`() {
        assertEquals(listOf("claude", "-r", "--verbose", "<3 chars withheld>"), logged("-r", "--verbose", "fix"))
    }

    @Test
    fun `a variadic option takes every word up to the next flag`() {
        assertEquals(
            listOf("claude", "--add-dir", "/a", "/b", "-p", "<3 chars withheld>"),
            logged("--add-dir", "/a", "/b", "-p", "fix"),
        )
    }

    @Test
    fun `a prompt option's value is withheld in every spelling`() {
        assertEquals(listOf("claude", "--system-prompt", "<4 chars withheld>"), logged("--system-prompt", "be x"))
        assertEquals(listOf("claude", "--system-prompt=<4 chars withheld>"), logged("--system-prompt=be x"))
        assertEquals(listOf("claude", "--cloud", "<4 chars withheld>"), logged("--cloud", "task"))
        // an option that needs a value takes the next word whatever it looks like, so these words are the prompt
        assertEquals(
            listOf("claude", "--system-prompt", "<7 chars withheld>", "<7 chars withheld>"),
            logged("--system-prompt", "--model", "private"),
        )
        assertEquals(
            listOf("claude", "--system-prompt", "<2 chars withheld>", "--model", "opus", "--", "<3 chars withheld>"),
            logged("--system-prompt", "--", "--model", "opus", "--", "fix"),
        )
    }

    // 2.1.287 removes --client-data-url: the old signed URL still fails closed as an unlisted value,
    // and the next known option resumes ordinary argument placement.
    @Test
    fun `a removed signed client-data URL is withheld in every spelling`() {
        assertEquals(
            listOf("claude", "--client-data-url", "<12 chars withheld>", "--model", "opus"),
            logged("--client-data-url", "https://h/?s", "--model", "opus"),
        )
        assertEquals(
            listOf("claude", "--client-data-url=<12 chars withheld>"),
            logged("--client-data-url=https://h/?s"),
        )
    }

    // 2.1.285's --help added --desktop, a switch. Listed, it is logged whole in every spelling, where an
    // unlisted flag would have its inline `=value` withheld, and the word after it is placed as usual.
    @Test
    fun `a switch 2_1_285 added is listed, so it is logged whole`() {
        assertEquals(listOf("claude", "--desktop=x", "-p", "<3 chars withheld>"), logged("--desktop=x", "-p", "fix"))
        assertEquals(listOf("claude", "--desktop", "-c"), logged("--desktop", "-c"))
    }

    @Test
    fun `a flag the client does not list fails closed`() {
        assertEquals(listOf("claude", "--x-unlisted", "<3 chars withheld>"), logged("--x-unlisted", "fix"))
        assertEquals(listOf("claude", "--x-unlisted=<3 chars withheld>"), logged("--x-unlisted=fix"))
        assertEquals(listOf("claude", "-z", "<3 chars withheld>"), logged("-z", "fix"))
    }

    @Test
    fun `every word after -- is positional`() {
        assertEquals(listOf("claude", "--", "<7 chars withheld>"), logged("--", "--model"))
    }

    @Test
    fun `namesModel passes over a --model that is another option's value, a positional word, or after --`() {
        assertEquals(false, ClaudeArgv.options(emptyList()).namesModel)
        assertEquals(false, ClaudeArgv.options(listOf("--system-prompt", "--model")).namesModel)
        assertEquals(false, ClaudeArgv.options(listOf("--", "--model", "opus")).namesModel)
        assertEquals(false, ClaudeArgv.options(listOf("write --model docs")).namesModel)
        assertEquals(false, ClaudeArgv.options(listOf("--models", "x")).namesModel)
    }
}
