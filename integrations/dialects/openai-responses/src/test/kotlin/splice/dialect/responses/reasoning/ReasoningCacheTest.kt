// RC-2 walls: any-id lookup, re-read grace (a client-retried request sees the same envelopes),
// TTL expiry against an injected clock, oldest-first eviction under both bounds, stale eviction,
// conversation scoping (review 2026-07-24: one instance serves every concurrent conversation on
// a head — a bare-id lookup could cross-inject), and the reasoningCacheActive gate seam.
package splice.dialect.responses.reasoning

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import splice.dialect.responses.ResponsesLiteQuirks
import splice.dialect.responses.ResponsesQuirks
import splice.dialect.responses.ResponsesRoundTripQuirks

private val cachePolicy = ReasoningCachePolicy()

private const val CONV = "conv-1"

class ReasoningCacheTest {

    @Test
    fun `any id of the turn resolves the same ordered envelopes, and re-reads are free`() {
        val c = ReasoningCache(clock = { 1000L })
        c.put(CONV, listOf("call_a", "call_b"), listOf("e1", "e2"))
        assertEquals(listOf("e1", "e2"), c.lookup(CONV, "call_a"))
        assertEquals(listOf("e1", "e2"), c.lookup(CONV, "call_b"))
        assertEquals(listOf("e1", "e2"), c.lookup(CONV, "call_a"), "retried requests re-read the same entry")
    }

    @Test
    fun `lookups are conversation-scoped - another conversation's identical id never resolves`() {
        val c = ReasoningCache(clock = { 0L })
        c.put("conv-a", listOf("call_1"), listOf("plan-of-a"))
        assertNull(c.lookup("conv-b", "call_1"), "review risk 8: cross-conversation bleed")
        assertNull(c.lookup(null, "call_1"), "the null scope is its own namespace")
        assertEquals(listOf("plan-of-a"), c.lookup("conv-a", "call_1"))
    }

    @Test
    fun `eviction is deliberately bare-id - a stale 400 clears every scope that carried the id`() {
        val c = ReasoningCache(clock = { 0L })
        c.put("conv-a", listOf("call_1"), listOf("e1"))
        c.put("conv-b", listOf("call_1"), listOf("e2"))
        c.evictByToolId("call_1")
        assertNull(c.lookup("conv-a", "call_1"), "over-evicting on collision costs a miss, never a wrong injection")
        assertNull(c.lookup("conv-b", "call_1"))
    }

    @Test
    fun `a keyed conversation never expires on idle - it ends at compaction or under the bounds`() {
        // Was "ttl expires IDLE entries" (2026-07-30). V4-334: a paused session came back to no
        // reasoning at all, while codex-rs keeps every item until compaction. The TTL is the
        // null-key class's alone now (pinned below).
        var now = 0L
        val c = ReasoningCache(ttlMs = 100, clock = { now })
        c.put(CONV, listOf("call_a"), listOf("e1"))
        now = 1_000_000 // ten thousand TTLs of true idle
        assertEquals(listOf("e1"), c.lookup(CONV, "call_a"))
    }

    @Test
    fun `an ACTIVE conversation never partially expires - the prefix-stability contract`() {
        // THE REGRESSION THIS PINS: the builder injects each round's reasoning immediately before
        // that round's first function_call, so losing ONE round mid-conversation deletes an item
        // from the middle of the input array and shifts everything after it. Turn N+1 then stops
        // being a prefix-extension of turn N and OpenAI re-bills the remainder. Before the fix,
        // round 1 expired on the raw insertion TTL while later rounds lived on -- measured at 7.7%
        // prefix reuse (ResponsesPrefixStabilityTest).
        var now = 0L
        val c = ReasoningCache(ttlMs = 100, clock = { now })
        c.put(CONV, listOf("call_1"), listOf("e1"))
        // A long conversation: a new round every 60ms, each turn re-reading every earlier round
        // exactly as the builder's walk does.
        for (round in 2..10) {
            now += 60
            for (earlier in 1 until round) {
                assertEquals(
                    listOf("e$earlier"),
                    c.lookup(CONV, "call_$earlier"),
                    "round $earlier vanished at t=$now while the conversation was still active",
                )
            }
            c.put(CONV, listOf("call_$round"), listOf("e$round"))
        }
        // t=540, far beyond the 100ms TTL: every round is still resolvable, so the input array is
        // byte-identical to the previous turn's up to the append point.
        for (round in 1..10) assertEquals(listOf("e$round"), c.lookup(CONV, "call_$round"))
    }

    @Test
    fun `a compacted conversation ends WHOLESALE, never half, and spares its neighbor`() {
        // Was "an idle conversation expires WHOLESALE" — the idle exit is gone (V4-334); the
        // compaction exit keeps the same law: half a conversation is exactly the prefix-shifting
        // state the cache must never serve.
        val c = ReasoningCache(clock = { 0L })
        c.put(CONV, listOf("call_1"), listOf("e1"))
        c.put(CONV, listOf("call_2"), listOf("e2"))
        c.put("conv-other", listOf("call_3"), listOf("e3"))
        c.dropConversation(CONV)
        assertNull(c.lookup(CONV, "call_1"))
        assertNull(c.lookup(CONV, "call_2"), "the younger round goes with its conversation")
        assertEquals(listOf("e3"), c.lookup("conv-other", "call_3"))
        c.dropConversation(null) // the null-key class has no conversation to end: a no-op
    }

    @Test
    fun `entry-count bound evicts the oldest CONVERSATION, sparing newer ones`() {
        // Was "evicts the oldest turn first" (review of #71): trimming one ROUND off a live
        // conversation leaves it half-cached, which shifts the input array mid-prefix. The unit of
        // eviction is now the conversation.
        val c = ReasoningCache(maxEntries = 2, clock = { 0L })
        c.put("conv-old", listOf("call_1"), listOf("e1"))
        c.put("conv-mid", listOf("call_2"), listOf("e2"))
        c.put("conv-new", listOf("call_3"), listOf("e3"))
        assertNull(c.lookup("conv-old", "call_1"), "oldest conversation evicted")
        assertEquals(listOf("e2"), c.lookup("conv-mid", "call_2"))
        assertEquals(listOf("e3"), c.lookup("conv-new", "call_3"))
    }

    @Test
    fun `byte ceiling evicts whole conversations until under bound`() {
        val c = ReasoningCache(maxTotalBytes = 10, clock = { 0L })
        c.put("conv-old", listOf("call_1"), listOf("aaaaa"))
        c.put("conv-mid", listOf("call_2"), listOf("bbbbb"))
        c.put("conv-new", listOf("call_3"), listOf("ccccc"))
        assertNull(c.lookup("conv-old", "call_1"))
        assertEquals(listOf("bbbbb"), c.lookup("conv-mid", "call_2"))
    }

    @Test
    fun `one oversized put evicts as many oldest conversations as the bound requires`() {
        // review 2026-07-24: the single-eviction case left the while-loop's 2nd+ iteration untested
        val c = ReasoningCache(maxTotalBytes = 12, clock = { 0L })
        c.put("conv-a", listOf("call_1"), listOf("aaaaa"))
        c.put("conv-b", listOf("call_2"), listOf("bbbbb"))
        c.put("conv-c", listOf("call_3"), listOf("cccccccccc"))
        assertNull(c.lookup("conv-a", "call_1"))
        assertNull(c.lookup("conv-b", "call_2"), "the second-oldest must go too - one eviction is not enough")
        assertEquals(listOf("cccccccccc"), c.lookup("conv-c", "call_3"))
    }

    // ── review of #71 round 2: the conversation is the unit of EVERY policy ─────────────────
    // The wipe+disable design had four confirmed holes: the disable trigger tested "writer owns
    // the globally-oldest entry" (neighbor pressure disabled innocent conversations); touch-
    // immortality made the 256-round cap the guaranteed end state of every long session (wipe +
    // permanent disable at round ~257); a cross-evicted conversation re-cached into a partial
    // group with no marker; and evictByToolId still punched per-round holes. These tests pin the
    // replacement semantics: freeze-admission for self-overflow (old rounds keep serving — zero
    // prefix busts), least-recently-touched NEIGHBOR eviction for cross pressure, and wholesale
    // stale eviction.

    @Test
    fun `bound pressure evicts the LRU NEIGHBOR wholesale - the writer is never the victim`() {
        val c = ReasoningCache(maxTotalBytes = 12, clock = { 0L })
        c.put("conv-a", listOf("call_1"), listOf("aaaaa"))
        c.put("conv-b", listOf("call_2"), listOf("bbbbb"))
        c.put("conv-a", listOf("call_3"), listOf("ccc")) // 13 > 12, conv-a is writing
        assertEquals(listOf("aaaaa"), c.lookup("conv-a", "call_1"), "the writer keeps its rounds")
        assertEquals(listOf("ccc"), c.lookup("conv-a", "call_3"))
        assertNull(c.lookup("conv-b", "call_2"), "the least-recently-touched neighbor went, whole")
        c.put("conv-a", listOf("call_4"), listOf("dd"))
        assertEquals(
            listOf("dd"),
            c.lookup("conv-a", "call_4"),
            "neighbor pressure must never freeze/disable the writer (review finding 1: the old " +
                "trigger tested oldest-entry ownership, not self-overflow)",
        )
    }

    @Test
    fun `a conversation that ALONE exceeds the bound freezes admission - old rounds keep serving`() {
        val c = ReasoningCache(maxTotalBytes = 12, clock = { 0L })
        c.put(CONV, listOf("call_1"), listOf("aaaaa"))
        c.put(CONV, listOf("call_2"), listOf("bbbbb"))
        c.put(CONV, listOf("call_3"), listOf("ccccc")) // would be 15 > 12, nobody else to evict
        assertEquals(
            listOf("aaaaa"),
            c.lookup(CONV, "call_1"),
            "admitted rounds keep serving — freezing admission costs only the tail, a wipe would " +
                "bust the whole prefix once and then every remaining round (review finding 2)",
        )
        assertEquals(listOf("bbbbb"), c.lookup(CONV, "call_2"))
        assertNull(
            c.lookup(CONV, "call_3"),
            "the overflowing round is rejected: never injected, so rejecting shifts nothing",
        )
        c.put(CONV, listOf("call_4"), listOf("d"))
        assertNull(c.lookup(CONV, "call_4"), "admission stays frozen for the conversation's life")
        // Frozen is admission-only and per-conversation: a small neighbor still caches.
        c.put("conv-other", listOf("call_9"), listOf("e"))
        assertEquals(listOf("e"), c.lookup("conv-other", "call_9"))
    }

    @Test
    fun `entry-count self-overflow freezes too`() {
        val c = ReasoningCache(maxEntries = 2, clock = { 0L })
        c.put(CONV, listOf("call_1"), listOf("e1"))
        c.put(CONV, listOf("call_2"), listOf("e2"))
        c.put(CONV, listOf("call_3"), listOf("e3"))
        assertEquals(listOf("e1"), c.lookup(CONV, "call_1"), "a 257th-round session must not lose rounds 1..256")
        assertEquals(listOf("e2"), c.lookup(CONV, "call_2"))
        assertNull(c.lookup(CONV, "call_3"))
    }

    @Test
    fun `stale eviction drops the WHOLE conversation - no partial hole survives a 400`() {
        // review finding 4: per-round eviction left rounds 2..n injecting while round 1's hole
        // shifted the array — permanent now that active conversations no longer age out.
        val c = ReasoningCache(clock = { 0L })
        c.put(CONV, listOf("call_1"), listOf("e1"))
        c.put(CONV, listOf("call_2"), listOf("e2"))
        c.evictByToolId("call_1")
        assertNull(c.lookup(CONV, "call_1"))
        assertNull(c.lookup(CONV, "call_2"), "a mid-array hole would shift the prefix on every later build")
    }

    @Test
    fun `a client-retry re-put of the same round is grace, not growth`() {
        // review finding 2 accelerator: duplicate puts orphaned the old entry, which still
        // counted against the bound and dragged the conversation toward the cliff.
        val c = ReasoningCache(maxEntries = 2, clock = { 0L })
        c.put(CONV, listOf("call_1"), listOf("e1"))
        c.put(CONV, listOf("call_1"), listOf("e1")) // retried request re-captures the same round
        c.put(CONV, listOf("call_2"), listOf("e2")) // 2 real rounds — must NOT trip the bound
        assertEquals(listOf("e1"), c.lookup(CONV, "call_1"))
        assertEquals(listOf("e2"), c.lookup(CONV, "call_2"))
    }

    @Test
    fun `snapshot returns every round in one atomic read and counts as ONE touch`() {
        // The builder consumes the cache through snapshot() (review finding 14: N per-block
        // lookups could tear across a concurrent eviction; finding 10: they re-touched N times).
        // The touch is recency now (V4-334 retired the idle clock): the snapshot makes CONV the most
        // recently touched, so bound pressure takes the neighbor written after it instead.
        val c = ReasoningCache(maxTotalBytes = 6, clock = { 0L })
        c.put(CONV, listOf("call_1"), listOf("e1"))
        c.put(CONV, listOf("call_2"), listOf("e2"))
        c.put("conv-b", listOf("call_3"), listOf("e3"))
        val snap = c.snapshot(CONV)
        assertEquals(listOf("e1"), snap["call_1"])
        assertEquals(listOf("e2"), snap["call_2"])
        assertNull(snap["call_9"], "absent ids are plain map misses")
        c.put("conv-c", listOf("call_4"), listOf("e4")) // 8 > 6: one conversation must go
        assertEquals(listOf("e1"), c.lookup(CONV, "call_1"), "the snapshot counted as a touch")
        assertNull(c.lookup("conv-b", "call_3"), "the least recently touched went instead")
    }

    @Test
    fun `null-key rounds keep the flat insertion TTL - the pre-rework status quo`() {
        // A first user message with no text to hash has no conversation identity; that class
        // keeps the original behavior (documented limitation, spike doc "not fixed").
        var now = 0L
        val c = ReasoningCache(ttlMs = 100, clock = { now })
        c.put(null, listOf("call_1"), listOf("e1"))
        now = 60
        assertEquals(listOf("e1"), c.lookup(null, "call_1"))
        now = 161 // 101ms past INSERTION — lookups do not refresh this class
        assertNull(c.lookup(null, "call_1"))
    }

    @Test
    fun `stale eviction drops the whole turn by any of its ids`() {
        val c = ReasoningCache(clock = { 0L })
        c.put(CONV, listOf("call_a", "call_b"), listOf("e1"))
        c.evictByToolId("call_b")
        assertNull(c.lookup(CONV, "call_a"))
    }

    @Test
    fun `empty toolIds are ignored and never occupy an eviction slot`() {
        // review 2026-07-24: an orphan entry has no key, so a lookup can't see it — the observable
        // effect of a dropped guard is the slot it steals from a real turn under bound pressure
        val c = ReasoningCache(maxEntries = 1, clock = { 0L })
        c.put(CONV, emptyList(), listOf("e1"))
        c.put(CONV, listOf("call_a"), listOf("e2"))
        assertEquals(listOf("e2"), c.lookup(CONV, "call_a"), "an orphan entry must not evict the real turn")
    }

    @Test
    fun `empty envelopes are ignored`() {
        val c = ReasoningCache(clock = { 0L })
        c.put(CONV, listOf("call_a"), emptyList())
        assertNull(c.lookup(CONV, "call_a"))
    }
}

// The response-side gate (capture, collect): a compaction's own reasoning is never stored. The
// request side (lookup, include) rides every turn since 2026-09-05 so a compaction's input matches
// the session's — see ReasoningCachePolicy.
class ReasoningCacheActiveTest {

    private val quirksOn = ResponsesQuirks(
        lite = ResponsesLiteQuirks(),
        providerTag = "t",
        roundTrip = ResponsesRoundTripQuirks(
            reasoningCache = true,
        ),
    )

    @Test
    fun `active only when the quirk is on AND the turn is not a compaction`() {
        assertTrue(cachePolicy.reasoningCacheActive(quirksOn, compact = false))
        assertFalse(
            cachePolicy.reasoningCacheActive(quirksOn, compact = true),
            "a compaction's own reasoning is never stored",
        )
        val quirksOff = quirksOn.copy(roundTrip = quirksOn.roundTrip.copy(reasoningCache = false))
        assertFalse(cachePolicy.reasoningCacheActive(quirksOff, compact = false))
        assertFalse(cachePolicy.reasoningCacheActive(quirksOff, compact = true))
    }
}

// RC-4 walls: the invalid_encrypted_content recovery strips ONLY reasoning items, keeps order,
// evicts ONLY the rounds those items belonged to (review 2026-07-24: whole-history eviction ended
// cache continuity for the conversation's life), and declines bodies that carry no reasoning.
class StripStaleReasoningTest {

    private val body =
        """{"model":"m","input":[""" +
            """{"role":"user","content":"go"},""" +
            """{"type":"reasoning","id":"rs_1","encrypted_content":"stale"},""" +
            """{"type":"function_call","call_id":"call_a","name":"run","arguments":"{}"},""" +
            """{"type":"function_call_output","call_id":"call_a","output":"ok"}],""" +
            """"store":false,"stream":true}"""

    @Test
    fun `strips reasoning items, keeps everything else structurally identical, evicts the turn`() {
        // review 2026-07-24 (PR #46 thread): substring checks let a faulty transform mutate the
        // instruction, arguments, or flags unseen — the wall is the executable delta: the amended
        // request equals the original with ONLY the reasoning input items removed
        val cache = ReasoningCache(clock = { 0L })
        cache.put(CONV, listOf("call_a"), listOf("stale"))
        val amended = cachePolicy.stripStaleReasoning(body, cache)!!
        val original = Json.parseToJsonElement(body).jsonObject
        val expectedInput = original.getValue("input").jsonArray.filterNot {
            it.jsonObject["type"]?.jsonPrimitive?.content == "reasoning"
        }
        val expected = JsonObject(original + ("input" to JsonArray(expectedInput)))
        assertEquals(expected, Json.parseToJsonElement(amended).jsonObject)
        assertNull(cache.lookup(CONV, "call_a"), "stale turn evicted")
    }

    @Test
    fun `a stale 400 evicts the WHOLE conversation - the body amendment stays round-scoped`() {
        // Was "eviction is scoped to the dropped rounds" (review of #71 round 2, finding 4): the
        // per-round eviction it pinned left surviving rounds injecting around a permanent
        // mid-array hole — permanent, because active conversations no longer age out. The BODY
        // amendment is unchanged (only stale reasoning items are stripped from the request); the
        // CACHE consequence widens to the conversation: one clean transition to no-injection,
        // after which fresh rounds re-cache at the tail (prefix-stable). An unrelated
        // conversation is untouched — the widening is per-conversation, not the RC-4 bug of
        // wiping every conversation on one 400.
        val twoRounds =
            """{"model":"m","input":[""" +
                """{"role":"user","content":"go"},""" +
                """{"type":"reasoning","id":"rs_1","encrypted_content":"stale1"},""" +
                """{"type":"function_call","call_id":"call_a","name":"run","arguments":"{}"},""" +
                """{"type":"function_call_output","call_id":"call_a","output":"ok"},""" +
                """{"type":"function_call","call_id":"call_orphan","name":"run","arguments":"{}"},""" +
                """{"type":"function_call_output","call_id":"call_orphan","output":"ok"}],""" +
                """"store":false,"stream":true}"""
        val cache = ReasoningCache(clock = { 0L })
        cache.put(CONV, listOf("call_a"), listOf("stale1"))
        cache.put(CONV, listOf("call_orphan"), listOf("healthy"))
        cache.put("conv-bystander", listOf("call_z"), listOf("ez"))
        val amended = cachePolicy.stripStaleReasoning(twoRounds, cache)!!
        assertFalse(amended.contains("\"reasoning\""))
        assertNull(cache.lookup(CONV, "call_a"), "the round under the dropped reasoning is evicted")
        assertNull(
            cache.lookup(CONV, "call_orphan"),
            "its conversation goes with it — a surviving round would inject around a permanent hole",
        )
        assertEquals(listOf("ez"), cache.lookup("conv-bystander", "call_z"), "other conversations untouched")
    }

    @Test
    fun `a body with no reasoning items is not ours to amend`() {
        val plain =
            """{"model":"m","input":[{"role":"user","content":"go"}],"store":false,"stream":true}"""
        assertNull(cachePolicy.stripStaleReasoning(plain, ReasoningCache(clock = { 0L })))
    }
}
