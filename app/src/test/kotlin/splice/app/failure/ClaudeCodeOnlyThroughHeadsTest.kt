// Dec 20, 2026: an API client that is not Claude Code sent claude-haiku-5-5 and claude-sonnet-5-5
// turns through the door. Anthropic answered each with a 429 whose whole message is "Error" and no Retry-After, while
// Claude Code sessions on the same login were served: it serves a Claude subscription login only to Claude Code. Splice
// read the answer as a rate limit, sent each turn four times, held the shared login for 20 s, and told the client
// "anthropic is still limiting requests" for 20 minutes. These routes hold what it must do instead: end the turn at
// once with a line that says plainly why, and leave the login open to the Claude Code sessions it serves.
package splice.app.failure

import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.app.provider.HeadReplies
import splice.head.scripted.HeadSays
import splice.head.scripted.ProviderRequest
import splice.head.scripted.ScriptedLogin
import splice.head.scripted.ScriptedReply
import splice.head.scripted.reply
import splice.head.scripted.withScriptedHeads
import java.nio.file.Path

private const val TOO_MANY_REQUESTS = 429
private const val BAD_REQUEST = 400

/** Two logins of one Claude provider, named so a line that names one cannot be mistaken for any other word. */
private const val KESTREL = "kestrel"
private const val OSPREY = "osprey"

private val CLAUDE = HeadSays(providerName = "Anthropic")

class ClaudeCodeOnlyThroughHeadsTest {
    @Test
    fun `a client Anthropic serves no subscription login to is told so at once, not that a limit holds`(
        @TempDir tmp: Path,
    ) = runTest {
        withScriptedHeads(tmp) {
            provider.script(notClaudeCode(), reply { anthropicAnswer("not reached") })
            val head = pooledAnthropic(listOf(KESTREL, OSPREY), HeadReplies.claude, CLAUDE)

            val answer = head.client.send()

            val line = answer.error?.message.orEmpty()
            assertEquals(1, provider.requests.size, "no re-send and no other login changes it: ${answer.describe()}")
            assertEquals(BAD_REQUEST, answer.status, answer.describe())
            assertEquals("invalid_request_error", answer.error?.type, answer.describe())
            assertEquals("false", answer.shouldRetry, answer.describe())
            assertTrue("without a reason" in line && "not from Claude Code" in line, "says what was answered: $line")
            assertTrue("Use another provider" in line, "says what to do: $line")
            assertFalse("limit" in line, "no limit holds: $line")
        }
    }

    @Test
    fun `the login that refused such a client goes on serving the next turn at once`(@TempDir tmp: Path) = runTest {
        withScriptedHeads(tmp) {
            provider.script(notClaudeCode(), reply { anthropicAnswer("served on the same login") })
            val head = pooledAnthropic(listOf(KESTREL, OSPREY), HeadReplies.claude, CLAUDE)
            head.client.send()

            val next = head.client.send()

            assertEquals("served on the same login", next.text, next.describe())
            assertEquals(listOf(KESTREL, KESTREL), provider.requests.map(::login), "nothing held the login")
        }
    }

    @Test
    fun `a limit that names itself is still read as a limit`(@TempDir tmp: Path) = runTest {
        withScriptedHeads(tmp) {
            provider.script(
                reply {
                    status(TOO_MANY_REQUESTS)
                    anthropicErrorBody(
                        "rate_limit_error",
                        "This request would exceed your account's rate limit. Please try again later.",
                    )
                },
            )
            val head = anthropic(replies = HeadReplies.claude, says = CLAUDE)

            val answer = head.client.send()

            // A limit is waited on and asked again, where the refused client is answered after one send.
            assertTrue(provider.requests.size > 1, "a limit is asked again: ${answer.describe()}")
            val line = answer.error?.message.orEmpty()
            assertFalse("not from Claude Code" in line, "not a refused client: ${answer.describe()}")
        }
    }

    @Test
    fun `a bare answer that names a wait is a limit, asked again`(@TempDir tmp: Path) = runTest {
        withScriptedHeads(tmp) {
            provider.script(
                reply {
                    status(TOO_MANY_REQUESTS)
                    header("retry-after", "1")
                    anthropicErrorBody("rate_limit_error", "Error")
                },
            )
            val head = anthropic(replies = HeadReplies.claude, says = CLAUDE)

            val answer = head.client.send()

            assertTrue(provider.requests.size > 1, "a limit is asked again: ${answer.describe()}")
            assertFalse("not from Claude Code" in answer.error?.message.orEmpty(), answer.describe())
        }
    }

    @Test
    fun `a bare answer that carries a spent plan window is that limit, not a refused client`(
        @TempDir tmp: Path,
    ) = runTest {
        withScriptedHeads(tmp) {
            provider.script(
                reply {
                    status(TOO_MANY_REQUESTS)
                    header("anthropic-ratelimit-unified-status", "rejected")
                    header("anthropic-ratelimit-unified-representative-claim", "five_hour")
                    header("anthropic-ratelimit-unified-reset", "4102444800")
                    anthropicErrorBody("rate_limit_error", "Error")
                },
            )
            val head = anthropic(replies = HeadReplies.claude, says = CLAUDE)

            val answer = head.client.send()

            val line = answer.error?.message.orEmpty()
            assertEquals("rate_limit_error", answer.error?.type, answer.describe())
            assertFalse("not from Claude Code" in line, "the window is spent, the client is not refused: $line")
        }
    }

    /** Anthropic's answer of Dec 20, 2026 to a subscription login's request from a client other than Claude Code. */
    private fun notClaudeCode(): ScriptedReply = reply {
        status(TOO_MANY_REQUESTS)
        anthropicErrorBody("rate_limit_error", "Error")
    }

    /** Which login [request] was signed with. */
    private fun login(request: ProviderRequest): String? =
        request.headers["authorization"]?.removePrefix("Bearer ${ScriptedLogin.FIRST}-")
}
