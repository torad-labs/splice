// 2026-08-11 PRODUCTION INCIDENT REGRESSION TEST. A daemon up 91h stopped serving turns: requests
// were accepted and never dispatched, while the control plane still reported 4/4 heads ready. Cause:
// ResponsesWsSession kept `chains`/`epochs` in plain LinkedHashMaps with NO lock — only a naming
// convention (`trimLocked`) implying one — and `completed`/`cleared` are driven from Netty
// event-loop threads with several conversations in flight. Concurrent mutation corrupted the map's
// internal list into a cycle; six event loops were found spinning in HashMap.remove at ~2 CPU-HOURS
// each, and because Netty loops are shared, every connection they served was starved.
//
// This test hammers the same entry points from many threads. Against the unsynchronized version it
// hangs or throws; the timeout is what turns "hangs forever" into a failing test instead of a
// wedged CI job — the same distinction the production bug turned on.
package splice.dialect.responses.websocket

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import splice.dialect.responses.websocket.ResponsesWsIdentity.PendingCommit
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

// One input item and the properties, each held as a 44-byte padded Base64 SHA-256.
private const val CHAIN_BYTES = 88L
private const val KEPT_CHAINS = 100

class ResponsesWsSessionConcurrencyTest {

    private fun request(n: Int): JsonObject = buildJsonObject {
        put("model", "gpt-5.6-sol")
        put(
            "input",
            buildJsonArray {
                add(
                    buildJsonObject {
                        put("type", "message")
                        put("id", "m$n")
                    },
                )
            },
        )
    }

    @Test
    @Timeout(60)
    fun `concurrent commits and clears never corrupt the chain maps`() {
        val session = ResponsesWsSession(maxTotalBytes = KEPT_CHAINS * CHAIN_BYTES)
        val threads = 12
        val opsPerThread = 4_000
        val pool = Executors.newFixedThreadPool(threads)
        val failures = java.util.Collections.synchronizedList(mutableListOf<Throwable>())

        repeat(threads) { t ->
            pool.submit {
                try {
                    for (i in 0 until opsPerThread) {
                        // Many distinct keys at once, each a live conversation: concurrent access to the map is
                        // exactly what corrupted it in prod.
                        val key = "conv-${(t * opsPerThread + i) % 512}"
                        val req = request(i)
                        session.frameFor(key, req, generation = 1L)
                        val epoch = session.epochOf(key)
                        if (i % 3 == 0) {
                            session.cleared(key)
                        } else {
                            session.completed(key, PendingCommit(req, 1L, epoch), "resp-$i")
                        }
                    }
                } catch (t: Throwable) {
                    failures.add(t)
                }
            }
        }
        pool.shutdown()
        val finished = pool.awaitTermination(45, TimeUnit.SECONDS)

        assertTrue(finished, "workers did not finish — the chain maps wedged, which is the 2026-08-11 outage")
        assertTrue(failures.isEmpty(), "concurrent access threw: ${failures.firstOrNull()}")
        // Still functional afterwards: a new chain is kept and extended, and the byte cap still drops the oldest one.
        val first = request(1)
        val added = request(2).getValue("input").jsonArray
        val extended = JsonObject(first + ("input" to JsonArray(first.getValue("input").jsonArray + added)))
        commit(session, "conv-after", first)
        val chained = session.frameFor("conv-after", extended, generation = 1L)
        assertTrue(chained.chained, "a chain committed after the stress run is lost")
        assertEquals(added, Json.parseToJsonElement(chained.json).jsonObject["input"], "only the new item is sent")
        repeat(KEPT_CHAINS) { commit(session, "conv-new-$it", first) }
        val evicted = session.frameFor("conv-after", extended, generation = 1L)
        assertEquals("no_prior_chain", evicted.fullSendCode, "the byte cap no longer counts what it holds")
    }

    private fun commit(session: ResponsesWsSession, key: String, request: JsonObject) =
        session.completed(key, PendingCommit(request, 1L, session.epochOf(key)), "resp-$key")
}
