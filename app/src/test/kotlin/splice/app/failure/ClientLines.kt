// What the failure-handling tests read off a client's own wire: the one [splice] line an answer ended with.
package splice.app.failure

import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import splice.head.scripted.ClientAnswer

/** The prefix every line a person reads opens with. */
internal const val LINE_PREFIX = "[splice] "

/** Reads the line a client was given: an in-band error event's message, or the error body of a status. */
internal object ClientLines {
    /** Passes when [answer] ended with a splice line, whatever it says. */
    fun assertSpliceLine(answer: ClientAnswer) {
        val message = answer.error?.message.orEmpty()
        assertTrue(message.startsWith(LINE_PREFIX), "a person reads one [splice] line: ${answer.describe()}")
    }

    /** The line [answer] ended with; fails when it is not a splice line. */
    fun lineOf(answer: ClientAnswer): String {
        assertSpliceLine(answer)
        return answer.error?.message.orEmpty()
    }

    /** Passes when [answer]'s line holds [fragment]. */
    fun assertLine(answer: ClientAnswer, fragment: String) {
        val line = lineOf(answer)
        assertTrue(fragment in line, "says \"$fragment\": $line")
    }

    /** [assertLine], for a turn splice asked again: its line never counts the attempts for the person. */
    fun assertLineWithoutAttempts(answer: ClientAnswer, fragment: String) {
        assertLine(answer, fragment)
        val line = lineOf(answer)
        assertFalse("attempt" in line, line)
    }
}
