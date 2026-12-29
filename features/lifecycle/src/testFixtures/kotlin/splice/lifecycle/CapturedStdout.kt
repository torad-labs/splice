package splice.lifecycle

import java.io.ByteArrayOutputStream
import java.io.PrintStream

/** What a test's code printed on System.out, which every test of the JVM shares: it is put back whatever happens. */
public object CapturedStdout {
    public fun of(block: () -> Unit): String {
        val terminal = System.out
        val printed = ByteArrayOutputStream()
        System.setOut(PrintStream(printed, true, Charsets.UTF_8))
        try {
            block()
        } finally {
            System.setOut(terminal)
        }
        return printed.toString(Charsets.UTF_8)
    }
}
