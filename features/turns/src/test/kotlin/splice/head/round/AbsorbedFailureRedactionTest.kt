// A round that failed and was sent again leaves lines in the daemon log. A header the provider quoted in its failure
// loses its value in every one of them, as it does in the line of a turn that ends on such a failure.
package splice.head.round

import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.head.scripted.reply
import splice.head.scripted.withScriptedHeads
import java.nio.file.Path

private const val QUOTED_VALUE = "synthetic-quoted-value"

/** A 200 with no stream in it that names no failure the head knows, so the request is sent again. */
private const val DEAD_BODY = """{"x-auth-token":"$QUOTED_VALUE","note":"the backend is away"}"""

class AbsorbedFailureRedactionTest {
    @Test
    fun `a header a failed round quoted never reaches the log`(@TempDir tmp: Path) = runTest {
        withScriptedHeads(tmp) {
            provider.script(reply { body(DEAD_BODY) }, reply { responsesAnswer("answered") })
            val head = responses()

            val answer = head.client.send()

            assertEquals("answered", answer.text, answer.describe())
            assertEquals(emptyList<String>(), head.log.filter { QUOTED_VALUE in it }, "lines that quote the header")
            val absorbed = head.log.filter { "absorbed by re-anchor" in it }
            assertEquals(1, absorbed.size, "${head.log}")
            assertTrue("the backend is away" in absorbed.single(), "what the provider said stays: $absorbed")
        }
    }
}
