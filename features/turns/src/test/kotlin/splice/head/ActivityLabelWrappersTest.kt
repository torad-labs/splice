// NEW: the activity label of a Bash call whose command sits behind thousands of wrappers. Each wrapper was dropped by a
// call of its own on a copy of what was left, so a long enough run of them ended the request with a stack overflow.
package splice.head

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.head.scripted.ClientRequest
import splice.head.scripted.withScriptedHeads
import java.nio.file.Path

/** Claude Code's activity side query, which the head answers itself (ActivityLabel). */
private const val SIDE_QUERY = "Describe your most recent action in 3-5 words using present tense (-ing)."

/** Enough wrappers that one call for each does not fit a one-megabyte thread stack. */
private const val WRAPPERS = 20_000

class ActivityLabelWrappersTest {
    @Test
    fun `a command behind thousands of wrappers is still named in the activity label`(@TempDir tmp: Path) = runTest {
        withScriptedHeads(tmp) {
            val head = responses()
            val commands = listOf(
                "nohup ".repeat(WRAPPERS) + "git status",
                "sudo A=1 timeout -k 5 600 nice -n 10 ".repeat(WRAPPERS / 2) + "git status",
            )

            val labels = commands.map { head.client.send(sideQuery(it)).text }

            assertEquals(listOf("Running git status", "Running git status"), labels)
            assertEquals(0, provider.requests.size, "the side query never goes upstream")
        }
    }

    /** The side query after a transcript whose last action is the Bash call [command]. */
    private fun sideQuery(command: String) = ClientRequest(
        extra = buildJsonObject {
            putJsonArray("messages") {
                addJsonObject {
                    put("role", "user")
                    put("content", "check the tree")
                }
                addJsonObject {
                    put("role", "assistant")
                    putJsonArray("content") {
                        addJsonObject {
                            put("type", "tool_use")
                            put("id", "toolu_1")
                            put("name", "Bash")
                            putJsonObject("input") { put("command", command) }
                        }
                    }
                }
                addJsonObject {
                    put("role", "user")
                    put("content", SIDE_QUERY)
                }
            }
        },
    )
}
