// NEW: 2026-11-09 — a detached compaction whose upstream tears after its client left, end to end through a head.
package splice.head.compact

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assertions.fail
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.client.AGENT_HEADER
import splice.core.client.REQUEST_CLASS_AUXILIARY
import splice.core.client.REQUEST_CLASS_HEADER
import splice.head.scripted.ClientRequest
import splice.head.scripted.ScriptedHead
import splice.head.scripted.reply
import splice.head.scripted.withScriptedHeads
import java.nio.file.Path

/** Claude Code's summarizer instruction, which makes a request a compaction (CompactClassifier). */
private const val COMPACTION_SYSTEM = "You are tasked with summarizing conversations for another agent."

/** How often the test looks again at the head's log, in real time, and how many looks make twenty seconds. */
private const val LOOK_AGAIN_MS = 10L
private const val MAX_LOOKS = 2_000

private const val OK = 200

/**
 * The client of a compaction hangs up, so the drive goes on detached with its recording as the reader; then the
 * upstream tears. The recording still reads every frame for the client's retry, so the tear is the upstream's
 * failure to carry on from (ClientChannel.readerGone), never a client that abandoned the turn: the round is
 * re-anchored, and the retry receives the whole summary from the recording, with no error and no further provider
 * request.
 */
class DetachedCompactionTearTest {

    @Test
    fun `a detached compaction whose upstream tears is re-anchored and its retry gets the whole answer`(
        @TempDir tmp: Path,
    ) = runTest {
        withScriptedHeads(tmp) {
            provider.script(
                reply { responsesStart(); responsesText("summary so far"); hold(); cut() },
                reply { responsesStart(); responsesText(" and the rest"); responsesEnd() },
            )
            val head = responses()
            val compaction = ClientRequest(
                session = "compacting-session",
                extra = buildJsonObject { put("system", COMPACTION_SYSTEM) },
            )
            val first = head.client.open(compaction)
            first.awaitText("summary so far")
            first.hangUp()
            awaitLog(head, "continues detached")
            provider.release()
            awaitLog(head, "detached compaction finished")

            val answer = head.client.send(compaction)

            assertEquals(OK, answer.status, answer.describe())
            assertNull(answer.error, answer.describe())
            assertEquals("summary so far and the rest", answer.text, answer.describe())
            // The torn round continued from the partial summary (not from scratch), and the retry used the recording.
            assertEquals(2, provider.requests.size, provider.requests.joinToString("\n"))
            assertTrue("summary so far" in provider.requests[1].body, provider.requests[1].body)
            // DriveSignals.onRoundFailure: the tear counts as the upstream's failure, absorbed by the re-anchor.
            assertTrue(head.log.any { "absorbed by re-anchor" in it }, head.log.joinToString("\n"))
        }
    }

    /**
     * The client leaves before the summary's first word, so that word goes to the recording alone, where a retry
     * already following it reads it. A proxy cannot un-send it: the tear that follows is carried on from that
     * word, as it is for a client still attached, and never asked again from scratch behind what the retry holds.
     */
    @Test
    fun `a tear after a detached compaction's first recorded word carries on from that word`(
        @TempDir tmp: Path,
    ) = runTest {
        withScriptedHeads(tmp) {
            val detached = CompletableDeferred<Unit>()
            val followed = CompletableDeferred<Unit>()
            provider.script(
                reply {
                    responsesStart()
                    awaitSignal(detached)
                    responsesText("summary so far")
                    awaitSignal(followed)
                    cut()
                },
                reply { responsesStart(); responsesText(" and the rest"); responsesEnd() },
            )
            val head = responses()
            val compaction = ClientRequest(
                session = "compacting-session",
                extra = buildJsonObject { put("system", COMPACTION_SYSTEM) },
            )
            val first = head.client.open(compaction)
            val _ = provider.awaitRequests(1)
            first.hangUp()
            awaitLog(head, "continues detached")
            val retry = head.client.open(compaction)
            val opened = retry.awaitAnswer { answer -> answer.events.any { it.name == "message_start" } }
            assertEquals("", opened.text, opened.describe())
            detached.complete(Unit)
            val heard = retry.awaitText("summary so far")
            assertEquals("summary so far", heard.text, heard.describe())
            followed.complete(Unit)

            val answer = retry.finish()

            assertEquals(OK, answer.status, answer.describe())
            assertNull(answer.error, answer.describe())
            assertTrue(answer.completed, answer.describe())
            assertEquals(2, provider.requests.size, provider.requests.joinToString("\n"))
            // The second request carries the word the retry already holds, so the provider continues after it.
            assertTrue("summary so far" in provider.requests[1].body, provider.requests[1].body)
            assertEquals("summary so far and the rest", answer.text, answer.describe())
        }
    }

    @Test
    fun `a detached compaction is cancelled when the same session thread moves on to a new turn`(
        @TempDir tmp: Path,
    ) = runTest {
        withScriptedHeads(tmp) {
            provider.script(
                reply { responsesStart(); responsesText("stale partial"); hold(); responsesEnd() },
                reply { responsesStart(); responsesText("side answer"); responsesEnd() },
                reply { responsesStart(); responsesText("subagent answer"); responsesEnd() },
                reply { responsesStart(); responsesText("fresh summary"); responsesEnd() },
            )
            val head = responses()
            val tools = buildJsonObject {
                putJsonArray("tools") {
                    addJsonObject {
                        put("name", "Read")
                        put("description", "Read file")
                        putJsonObject("input_schema") { put("type", "object") }
                    }
                }
            }
            val first = head.client.open(
                ClientRequest(
                    text = "compact attempt 1",
                    session = "moving-session",
                    extra = buildJsonObject { put("system", COMPACTION_SYSTEM) },
                ),
            )
            first.awaitText("stale partial")
            first.hangUp()
            awaitLog(head, "continues detached")

            // A side request and a subagent turn on the same session must leave the main thread's detached compaction
            // untouched. The side request is one as Claude Code 2.1.330 sends it with its gateway hint headers on:
            // no tools, and its own word that it is auxiliary.
            val side = ClientRequest(
                text = "title?",
                session = "moving-session",
                headers = mapOf(REQUEST_CLASS_HEADER to REQUEST_CLASS_AUXILIARY),
            )
            assertEquals(OK, head.client.send(side).status)
            val subagent = head.client.send(
                ClientRequest(
                    text = "subagent work",
                    session = "moving-session",
                    extra = tools,
                    headers = mapOf(AGENT_HEADER to "subagent-1"),
                ),
            )
            assertEquals(OK, subagent.status)
            assertFalse(head.log.any { "ending superseded detached" in it }, head.log.joinToString("\n"))

            // Once the main session thread itself sends a new compaction with updated history, the stale detached
            // compaction is superseded and cancelled immediately.
            val replacement = head.client.send(
                ClientRequest(
                    text = "compact attempt 2 after another message",
                    session = "moving-session",
                    extra = buildJsonObject { put("system", COMPACTION_SYSTEM) },
                ),
            )
            assertEquals(OK, replacement.status, replacement.describe())
            assertEquals("fresh summary", replacement.text, replacement.describe())
            awaitLog(head, "ending superseded detached compaction")
            // Its upstream is still held, so only the cancel can end the stale drive before the release.
            awaitLog(head, "detached compaction ended without a terminal frame")
            provider.release()
        }
    }

    /** Returns once [fragment] is in [head]'s log: a detached drive signals nothing else. */
    private suspend fun awaitLog(head: ScriptedHead, fragment: String) {
        withContext(Dispatchers.Default) {
            repeat(MAX_LOOKS) {
                if (head.log.any { fragment in it }) return@withContext
                delay(LOOK_AGAIN_MS)
            }
            fail<Unit>("the head never logged \"$fragment\":\n${head.log.joinToString("\n")}")
        }
    }
}
