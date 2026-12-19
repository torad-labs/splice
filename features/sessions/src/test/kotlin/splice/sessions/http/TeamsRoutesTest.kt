// NEW: V4-131 — the team routes' payloads, asserted on TeamsRoutes directly (TeamsRoutesWiringTest
// proves the ControlServer lines that route to them). Every read joins on EVERY session a slot ever
// held, so each test carries a rebound slot whose old session still counts; every unwired port answers
// its named 503 rather than an empty payload; a create is idempotent by its key.
package splice.sessions.http

import io.ktor.http.HttpStatusCode
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.double
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.session.ActivityAction
import splice.core.session.transcript.SentTexts
import splice.core.util.WallClock
import splice.sessions.activity.MessageEdge
import splice.sessions.http.teams.SentTextSource
import splice.sessions.http.teams.TeamSource
import splice.sessions.http.teams.TeamsRoutes
import splice.sessions.projects.SessionAccountPlans
import splice.sessions.projects.SessionHead
import splice.storage.io.AsyncFileIo
import java.nio.file.Path

private const val DAY = 86_400_000L
private const val HOUR = 3_600_000L

/** A session outside the team and the registry. */

private const val B1 = """[{"id":"b1","role":"builder","head":"codex"}]"""

class TeamsRoutesTest {

    @TempDir
    lateinit var tmp: Path

    private val rig by lazy { TeamRig(tmp) }
    private val asked = mutableListOf<String>()

    /** Found texts for toolu_a only, and a record of each lookup's sender, head and ids. */
    private val texts = SentTextSource { session, head, ids ->
        asked += "$session $head ${ids.sorted()}"
        val found = mapOf("toolu_a" to "build row 7").filterKeys { it in ids }
        SentTexts("/t/$session.jsonl", found, ids - "toolu_a")
    }

    private fun routes(
        wired: Boolean = true,
        heads: Map<String, SessionHead> = emptyMap(),
        on: TeamRig = rig,
    ) = TeamsRoutes(
        teams = TeamSource { on.store.takeIf { wired } },
        heads = heads,
        registry = on.registry,
        activity = ActivitySource { on.stores.takeIf { wired } },
        texts = texts,
        clock = WallClock { AT },
    )

    /** V4-285: Sep 18 in Chicago (CDT) runs 05:00Z on the 18th to 05:00Z on the 19th. A viewer reads it at
     *  20:00 CDT, 01:00Z on the 19th, and its 10:00 CDT rows went into the 18th's UTC day file. */
    private val localFrom = DAY_START + 5 * HOUR
    private val morning = localFrom + 10 * HOUR
    private val evening = localFrom + 20 * HOUR

    /** [write] at 10:00 and at 20:00 CDT with [on]'s store clock at each, as a live daemon's would be. */
    private fun morningAndEvening(on: TeamRig, write: (Long) -> Unit) {
        for (at in listOf(morning, evening)) {
            on.now = at
            write(at)
            AsyncFileIo.drain()
        }
    }

    private fun idOf(body: String) = rig.json(body).getValue("id").jsonPrimitive.content

    @Test
    fun `a create is keyed, the same key answers the same team, and no key is refused`() {
        val routes = routes()
        val first = routes.create("""{"name":"atlas","slots":$B1}""", "k-1")
        assertEquals(HttpStatusCode.Created, first.status, first.body)
        val retried = routes.create("""{"name":"atlas","slots":$B1}""", "k-1")
        assertEquals(HttpStatusCode.OK, retried.status, "a retry is not a second create")
        assertEquals(idOf(first.body), idOf(retried.body))
        assertEquals(HttpStatusCode.Created, routes.create("""{"name":"atlas","slots":$B1}""", "k-2").status)
        assertEquals(2, rig.store.teams().size)
        val edited = routes.create("""{"name":"renamed","slots":$B1}""", "k-1")
        assertEquals(HttpStatusCode.Conflict, edited.status, "a reused key with an edited body is refused")
        val unkeyed = routes.create("""{"name":"atlas"}""", null)
        assertEquals(HttpStatusCode.BadRequest, unkeyed.status)
        val reason = "PUT /api/teams needs an Idempotency-Key header, so a retried create cannot make a second team"
        assertEquals("""{"error":"$reason"}""", unkeyed.body)
    }

    @Test
    fun `writes replace by path, bind, instruct and archive, refusing with the reason`() {
        val routes = routes()
        val id = idOf(routes.create("""{"name":"atlas","slots":$B1}""", "k").body)
        val carried = routes.create("""{"id":"$id","name":"x"}""", "k2")
        assertEquals(HttpStatusCode.BadRequest, carried.status)
        assertEquals("""{"error":"a new team takes no id; PUT /api/teams/$id replaces one"}""", carried.body)
        assertEquals(HttpStatusCode.BadRequest, routes.create("{ nope", "k3").status)
        assertEquals(HttpStatusCode.NotFound, routes.replace("team-gone", """{"name":"x"}""").status)
        val renamed = routes.replace(id, """{"id":"other","name":"renamed","slots":$B1}""")
        assertEquals(id, idOf(renamed.body), "the path names the team")
        assertEquals("k", rig.store.team(id)?.idempotencyKey, "a replace keeps the key the team was made under")
        assertEquals(HttpStatusCode.OK, routes.bind(id, """{"bindings":{"b1":"$BUILDER"}}""").status)
        val badSlot = routes.bind(id, """{"bindings":{"zz":"$BUILDER"}}""")
        assertEquals("""{"error":"no such slot in $id: zz"}""", badSlot.body)
        assertEquals(HttpStatusCode.NotFound, routes.bind("team-gone", """{"bindings":{}}""").status)
        val instructed = rig.json(routes.instruct(id, "b1", """{"instructions":"be terse"}""").body)
        assertEquals(listOf("be terse"), rig.column(instructed, "slots", "instructions"))
        assertEquals("true", rig.json(routes.archive(id).body).getValue("archived").jsonPrimitive.content)
        val listed = rig.json(routes.list().body).getValue("teams").jsonArray.single().jsonObject
        val b1 = listed.getValue("slots").jsonArray.single().jsonObject
        assertEquals(listOf(BUILDER), b1.getValue("sessions_history").jsonArray.map { it.jsonPrimitive.content })
    }

    @Test
    fun `create and replace refuse a repo that does not exist, and accept a real directory`() {
        val routes = routes()
        val badCreate = routes.create("""{"name":"walk","repo":"/no/such/repo","slots":$B1}""", "k-repo")
        assertEquals(HttpStatusCode.BadRequest, badCreate.status)
        assertEquals("""{"error":"repo '/no/such/repo' does not exist","code":"repo_missing"}""", badCreate.body)

        val created = routes.create("""{"name":"walk","repo":"${rig.repo}","slots":$B1}""", "k-repo-ok")
        assertEquals(HttpStatusCode.Created, created.status, created.body)
        val id = idOf(created.body)

        val badReplace = routes.replace(id, """{"name":"walk","repo":"/no/such/repo","slots":$B1}""")
        assertEquals(HttpStatusCode.BadRequest, badReplace.status)
        assertEquals("""{"error":"repo '/no/such/repo' does not exist","code":"repo_missing"}""", badReplace.body)
        assertEquals(rig.repo.toString(), rig.store.team(id)?.repo, "the refused replace never touched the team")
    }

    @Test
    fun `unwired ports answer their named 503 and an unknown team is a 404`() {
        val routes = routes(wired = false)
        val unwired = """{"error":"the team store is not wired into this control plane"}"""
        val replies =
            listOf(routes.list(), routes.create("{}", "k"), routes.economics("x"), routes.reads.chat("x", null))
        for (reply in replies) {
            assertEquals(HttpStatusCode.ServiceUnavailable, reply.status)
            assertEquals(unwired, reply.body)
        }
        assertEquals(HttpStatusCode.NotFound, routes().economics("team-gone").status)
    }

    @Test
    fun `chat is one UTC day of team edges with each text or the reason it has none`() {
        val id = rig.team().id
        rig.stores.edges.record(MessageEdge(LEAD, "uds:/run/2.sock", AT, "toolu_a"))
        rig.stores.edges.record(MessageEdge(LEAD, "uds:/run/2.sock", AT + 1, "toolu_b"))
        rig.stores.edges.record(MessageEdge(BUILDER, "lead", AT - DAY, "toolu_y", LEAD))
        AsyncFileIo.drain()
        val chat = rig.json(routes().reads.chat(id, null).body)
        val base = """"from":"$LEAD","from_slot":"lead",""" +
            """"to":"uds:/run/2.sock","to_slot":"b1""""
        assertEquals(
            listOf(
                rig.json("""{"at":$AT,$base,"text":"build row 7","missing_reason":null}"""),
                rig.json(
                    """{"at":${AT + 1},$base,"text":null,""" +
                        """"missing_reason":"The message is not in the sender transcript."}""",
                ),
            ),
            chat.getValue("messages").jsonArray.map { it.jsonObject },
        )
        assertEquals(listOf("$LEAD claude [toolu_a, toolu_b]"), asked, "one lookup per sender, only the day's ids")
        val yesterday = rig.json(routes().reads.chat(id, "2026-09-17").body)
        assertEquals(listOf(BUILDER), rig.column(yesterday, "messages", "from"), "only that day")
        val bad = routes().reads.chat(id, "yesterday")
        assertEquals(HttpStatusCode.BadRequest, bad.status)
        assertEquals("""{"error":"day is a UTC date, YYYY-MM-DD: yesterday"}""", bad.body)
    }

    /** V4-249: the console's local day. Sep 18 in Chicago (CDT) runs 05:00Z on the 18th to 05:00Z on
     *  the 19th, so its evening sits across UTC midnight; the window is half-open like a UTC day. */
    @Test
    fun `a from-to read is the caller's own day, both sides of UTC midnight, and a query naming no day is a 400`() {
        val id = rig.team().id
        val from = DAY_START + 5 * HOUR
        val to = from + DAY
        val inside = listOf(from, DAY_START + DAY - HOUR, DAY_START + DAY + HOUR)
        (inside + listOf(from - 1, to)).forEachIndexed { n, at ->
            rig.stores.edges.record(MessageEdge(LEAD, "uds:/run/2.sock", at, "toolu_$n"))
            rig.stores.activity.label(LEAD, "claude", ActivityAction("label $n"), at)
        }
        AsyncFileIo.drain()
        val chat = rig.json(routes().reads.chat(id, null, from.toString(), to.toString()).body)
        assertEquals(inside.map(Long::toString), rig.column(chat, "messages", "at"), "[from, to): both halves")
        val activity = rig.json(routes().reads.activity(id, null, from.toString(), to.toString()).body)
        assertEquals(inside.map(Long::toString), rig.column(activity, "entries", "at"))
        val utc = rig.json(routes().reads.chat(id, "2026-09-18").body)
        val utcDay = listOf(from - 1, from, DAY_START + DAY - HOUR).map(Long::toString).toSet()
        assertEquals(utcDay, rig.column(utc, "messages", "at").toSet(), "?day= is still the UTC date")
        listOf(
            Triple(null, from.toString(), null),
            Triple(null, to.toString(), from.toString()),
            Triple(null, from.toString(), (from + DAY + 2 * HOUR).toString()),
            Triple("2026-09-18", from.toString(), to.toString()),
            Triple(null, "dawn", to.toString()),
        ).forEach { (day, start, end) ->
            val bad = routes().reads.chat(id, day, start, end)
            assertEquals(HttpStatusCode.BadRequest, bad.status, "day=$day from=$start to=$end")
            assertEquals(
                """{"error":"from and to are one day's bounds in epoch milliseconds, from not negative and before """ +
                    """to and at most 25 hours apart, never beside day: from=$start to=$end day=$day"}""",
                bad.body,
            )
        }
    }

    @Test
    fun `a local day read after UTC midnight keeps the labels its morning wrote`() {
        val id = rig.team().id
        morningAndEvening(rig) { at -> rig.stores.activity.label(LEAD, "claude", ActivityAction("at $at"), at) }

        val read = routes().reads.activity(id, null, localFrom.toString(), (localFrom + DAY).toString())
        val entries = rig.column(rig.json(read.body), "entries", "at")
        assertEquals(listOf(morning, evening).map(Long::toString), entries, "the whole local day: ${read.body}")
    }

    @Test
    fun `a local day read after UTC midnight keeps its morning's edges at a one-day edge window`() {
        val oneDay = TeamRig(tmp.resolve("one-day"), retentionDays = 1)
        val id = oneDay.team().id
        morningAndEvening(oneDay) { at -> oneDay.stores.edges.record(MessageEdge(LEAD, "uds:/run/2.sock", at, "t$at")) }

        val read = routes(on = oneDay).reads.chat(id, null, localFrom.toString(), (localFrom + DAY).toString())
        val messages = oneDay.column(oneDay.json(read.body), "messages", "at")
        assertEquals(listOf(morning, evening).map(Long::toString), messages, "activityRetentionDays = 1: ${read.body}")
    }

    @Test
    fun `a range whose width overflows the 25-hour cap is refused, as any negative from is`() {
        val id = rig.team().id
        val (min, max) = Long.MIN_VALUE.toString() to Long.MAX_VALUE.toString()
        for (read in listOf(routes().reads.chat(id, null, min, max), routes().reads.activity(id, null, min, max))) {
            assertEquals(HttpStatusCode.BadRequest, read.status, "from=$min to=$max: ${read.body}")
        }
        val before = routes().reads.chat(id, null, "-1", (DAY - 1).toString())
        assertEquals(HttpStatusCode.BadRequest, before.status, "a negative from: ${before.body}")
    }

    @Test
    fun `activity is the members' labelled steps on the day with tool and object, upstream queries left out`() {
        val id = rig.team().id
        val running = ActivityAction("Running tests\nrow V4-131", "Bash", "npm test")
        rig.stores.activity.label(OLD_BUILDER, "codex", running, AT)
        rig.stores.activity.label(LEAD, "claude", ActivityAction("Reviewing"), AT + 1)
        rig.stores.activity.upstream(BUILDER, "codex", AT + 2)
        rig.stores.activity.label(OUTSIDER, "codex", ActivityAction("Elsewhere"), AT)
        rig.stores.activity.label(LEAD, "claude", ActivityAction("Yesterday"), AT - DAY)
        AsyncFileIo.drain()
        val first = """{"at":$AT,"slot":"b1","tool":"Bash","object":"npm test"}"""
        val second = """{"at":${AT + 1},"slot":"lead","tool":null,"object":null}"""
        assertEquals(
            rig.json(
                """{"state":"on","oldest_kept_epoch_millis":${DAY_START - DAY},""" +
                    """"entries":[$first,$second]}""",
            ),
            rig.json(routes().reads.activity(id, null).body),
        )
    }

    @Test
    fun `economics joins every held session's tag and prices only what has a card`() {
        val id = rig.team().id
        val codex = rig.head(
            "codex",
            listOf(
                // Before the team existed (rig.team() is created at AT): no team's turn, even a member's.
                rig.row(AT - 5 * DAY, BUILDER, input = 9),
                rig.row(AT, OLD_BUILDER, input = 1_000_000, cached = 400_000),
                rig.row(AT, BUILDER, input = 1_000_000, out = 1_000_000),
                rig.row(AT, null, input = 5),
                rig.row(AT, OUTSIDER, input = 7),
            ),
        )
        val claude = rig.head("claude", listOf(rig.row(AT, LEAD, input = 3)), rates = null)
        val body = rig.json(routes(heads = mapOf("codex" to codex, "claude" to claude)).economics(id).body)
        assertEquals(
            (AT - 5 * DAY).toString(),
            body.getValue("oldest_turn_epoch_millis").jsonPrimitive.content,
            "the files still reach back before the team, so its lifetime is whole; the row itself is not tallied",
        )
        val builder = rig.find(body, "slots", "slot", "b1")
        assertEquals(
            rig.json(
                """{"slot":"b1","plan_windows":[],"turns":2,""" +
                    """"tokens":{"input":1600000,"cache_read":400000,"cache_write":0,"output":1000010},""" +
                    """"plan_turns":0,"moved_turns":2,"priced_moved_turns":2}""",
            ),
            JsonObject(builder - "cost_usd" - "week"),
        )
        // 1.6M input at 1.0, 0.4M cache reads at 0.1, 1,000,010 output at 2.0, per million.
        assertEquals(3.64002, builder.getValue("cost_usd").jsonPrimitive.double, 1e-9)
        val lead = rig.find(body, "slots", "slot", "lead")
        assertEquals("null", lead.getValue("cost_usd").toString(), "a turn with no rate card leaves no dollar figure")
    }

    @Test
    fun `a member's week counts its last 7 days since joining, priced at API prices even where a plan paid`() {
        val id = rig.team().id
        val now = AT + 8 * DAY
        val codex = rig.head(
            "codex",
            listOf(rig.row(AT, BUILDER, input = 1_000_000), rig.row(now - DAY, BUILDER, input = 1_000_000, out = 0)),
        ).copy(plans = SessionAccountPlans { true })
        val routes = TeamsRoutes(
            teams = TeamSource { rig.store },
            heads = mapOf("codex" to codex),
            registry = rig.registry,
            activity = ActivitySource { rig.stores },
            texts = texts,
            clock = WallClock { now },
        )
        val builder = rig.find(rig.json(routes.economics(id).body), "slots", "slot", "b1")
        assertEquals(2, builder.getValue("turns").jsonPrimitive.content.toInt(), "the lifetime keeps both requests")
        assertEquals("null", builder.getValue("cost_usd").toString(), "a plan paid both, so the lifetime has no cost")
        val week = builder.getValue("week").jsonObject
        val weekTurns = week.getValue("turns").jsonPrimitive.content.toInt()
        assertEquals(1, weekTurns, "the request 8 days back is outside the week")
        // 1M input at 1.0 per million: what the week's request comes to at API prices
        assertEquals(1.0, week.getValue("cost_usd").jsonPrimitive.double, 1e-9)
    }
}
