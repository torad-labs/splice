// A reset cannot be undone, so an ask whose answer was lost is repeated under one request id until Anthropic says what
// became of it, whatever it says to the asks in between. A label that has passed to another account asks for that
// account's own reset.
package splice.auth.claude

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.client.plugins.HttpTimeout
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.IOException
import java.nio.file.Path

private const val TWO_WEEKLY_RESETS = """{"cedar_ember":{"eligible":true,"grants":[
{"id":"weekly-1","type":"weekly","resets_total":1,"resets_left":1,"clears":["seven_day"],"usable_now":true},
{"id":"weekly-2","type":"weekly","resets_total":1,"resets_left":1,"clears":["seven_day"],"usable_now":true}]}}"""

private const val FIRST_PROFILE = """{"account":{"uuid":"account-a"},"organization":{"uuid":"org-a"}}"""

class ClaudeLimitResetsTest {
    @TempDir
    lateinit var dir: Path

    /** Every spend's grant and request id, in order. */
    private val spends = mutableListOf<Pair<String, String>>()

    /** What Anthropic's stand-in answers each spend with, in order; null loses the answer on the way back. */
    private val answers = ArrayDeque<HttpStatusCode?>()

    /** The organization each spend was made under, in order. */
    private val orgs = mutableListOf<String>()

    /** Anthropic's profile of the login that holds the label now; null when it cannot be read. */
    private var profile: String? = FIRST_PROFILE

    private val resets by lazy {
        ClaudeLimitResets(
            { "claude-cli/2.1.325" },
            {},
            UnconfirmedSpends(dir.resolve("unconfirmed-resets.json")),
            AuthClient { anthropic() },
        )
    }

    private fun anthropic() = HttpClient(
        MockEngine { request ->
            when {
                request.method == HttpMethod.Post -> {
                    val body = Json.parseToJsonElement(request.body.toByteArray().decodeToString()).jsonObject
                    val sent = listOf("grant_id", "request_id").map { body.getValue(it).jsonPrimitive.content }
                    spends += sent.first() to sent.last()
                    orgs += request.url.encodedPath.substringAfter("organizations/").substringBefore('/')
                    val status = answers.removeFirst() ?: throw IOException("the answer was lost")
                    respond("""{"result":"reset","resets_left":0}""", status)
                }
                request.url.encodedPath == "/api/oauth/usage" -> respond(TWO_WEEKLY_RESETS)
                else -> respond(profile ?: throw IOException("the profile was lost"))
            }
        },
    ) { install(HttpTimeout) }

    private suspend fun ask(): String = resets.spend("work", "synthetic-token", "weekly").outcome

    @Test
    fun `a refused retry of an unconfirmed reset never leads to a second one`() = runTest {
        answers += listOf(null, HttpStatusCode.TooManyRequests, HttpStatusCode.Unauthorized, HttpStatusCode.OK)

        assertEquals(listOf("unconfirmed", "rate_limited", "refused", "reset"), List(4) { ask() })

        assertEquals(1, spends.toSet().size, "one grant under one request id: $spends")
    }

    @Test
    fun `a label that passed to another organization spends that login's own reset`() = runTest {
        answers += listOf(null, HttpStatusCode.OK)
        assertEquals("unconfirmed", ask())

        profile = """{"account":{"uuid":"account-b"},"organization":{"uuid":"org-b"}}"""
        assertEquals("reset", ask())

        assertEquals(listOf("org-a", "org-b"), orgs)
        assertNotEquals(spends.first().second, spends.last().second)
    }

    @Test
    fun `a label that passed to another member of the same organization starts afresh`() = runTest {
        answers += listOf(null, HttpStatusCode.OK)
        assertEquals("unconfirmed", ask())

        profile = """{"account":{"uuid":"account-b"},"organization":{"uuid":"org-a"}}"""
        assertEquals("reset", ask())

        assertNotEquals(spends.first().second, spends.last().second)
    }

    @Test
    fun `an unconfirmed reset keeps its request id while the login's profile cannot be read`() = runTest {
        answers += listOf(null, HttpStatusCode.OK)
        assertEquals("unconfirmed", ask())

        profile = null
        assertEquals("reset", ask())

        assertEquals(1, spends.toSet().size, "one grant under one request id: $spends")
    }

    @Test
    fun `a reset Anthropic confirmed is not asked for again under its old id`() = runTest {
        answers += listOf(HttpStatusCode.OK, HttpStatusCode.OK)

        assertEquals(listOf("reset", "reset"), List(2) { ask() })

        assertNotEquals(spends.first().second, spends.last().second)
    }
}
