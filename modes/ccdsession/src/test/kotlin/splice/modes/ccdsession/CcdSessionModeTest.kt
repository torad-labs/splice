// Unit and catalog tests for modes/ccdsession (ccd-session feature).
package splice.modes.ccdsession

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.util.JsonScalars
import splice.core.wire.HttpStatus
import splice.modes.api.ModeAnswer
import splice.modes.api.ModeCall
import splice.modes.api.ModeCaller
import splice.modes.api.ModeCatalogReader
import splice.modes.api.ModeRequest
import splice.modes.api.ModeSession
import splice.modes.api.ModeStore
import java.nio.file.Path
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset

internal class CcdSessionModeTest {
    /** Keeps each session under the name the daemon's store gives its file. */
    private class MemoryStore : ModeStore {
        private val data = mutableMapOf<String, String>()
        override fun read(session: String): String? = data[file(session)]
        override fun write(session: String, text: String) {
            data[file(session)] = text
        }
        private fun file(session: String) = session.replace(Regex("[^A-Za-z0-9_-]"), "_")
    }

    private fun session(id: String = "sess-1") = ModeSession(
        id = id,
        folder = "/tmp",
        head = "codex",
        model = "gpt-5.3-codex",
        caller = ModeCaller.DOOR,
    )

    private fun spawn(mode: CcdSessionMode, store: ModeStore, sid: String, title: String, cwd: String? = null): String {
        val input = buildJsonObject {
            put("title", title)
            put("tldr", "Summary for $title")
            put("prompt", "Prompt for $title")
            cwd?.let { put("cwd", it) }
        }
        val ans = mode.answer(ModeCall("spawn_task", input, session(sid), store)) as ModeAnswer.Text
        return Regex("task_[0-9a-f]{8}").find(ans.text)?.value ?: error("missing task id: ${ans.text}")
    }

    @Test
    fun `catalog loads ccdsession whole with Desktop caller off and exact tool names`() {
        val catalog = ModeCatalogReader(CcdSessionModeTest::class.java.classLoader).read()
        assertEquals(emptyList<String>(), catalog.findings, "findings: ${catalog.findings}")
        val mode = catalog.mode("ccdsession")
        assertTrue(mode != null, "ccdsession mode must be discovered")
        assertEquals("ccd_session", mode!!.manifest.server)
        assertTrue(mode.manifest.offer.on)
        assertEquals(listOf(ModeCaller.DESKTOP), mode.manifest.offer.callersOff)
        assertEquals(
            listOf(
                "mcp__ccd_session__spawn_task",
                "mcp__ccd_session__dismiss_task",
                "mcp__ccd_session__mark_chapter",
            ),
            mode.tools.map { it.offeredAs },
        )
    }

    @Test
    fun `spawned tasks persist across restart and reject duplicate claims`(@TempDir tmp: Path) {
        val store = MemoryStore()
        val taskId = spawn(CcdSessionMode(), store, "sess-a", "Fix stale docs", tmp.toAbsolutePath().toString())
        val restarted = CcdSessionMode()

        val listRoute = restarted.routes.first { it.method == "GET" && it.path == "/api/suggested-tasks" }
        val listed = listRoute.handler.handle(ModeRequest("GET", "/api/suggested-tasks", emptyMap(), null, store))
        assertEquals(HttpStatus.OK, listed.status)
        val tasks = (listed.body.jsonObject["tasks"] as JsonArray).map { it.jsonObject }
        assertEquals(listOf(taskId), tasks.map { JsonScalars.str(it, "task_id") })

        val claimRoute = restarted.routes.first { it.path.endsWith("/claim") }
        val claimPath = "/api/suggested-tasks/$taskId/claim"
        val c1 = post(claimRoute, claimPath, buildJsonObject { put("surface", "console") }, store)
        assertEquals(HttpStatus.OK, c1.status)
        val c2 = post(claimRoute, claimPath, buildJsonObject { put("surface", "phone") }, store)
        assertEquals(HttpStatus.CONFLICT, c2.status)
        assertEquals("in_flight", JsonScalars.str(c2.body.jsonObject, "error"))

        // Neither session's tasks may share a file with the mode's own index.
        for (sid in listOf("_index", ".index")) {
            val id = spawn(restarted, store, sid, "Work in $sid")
            val taken = post(
                claimRoute,
                "/api/suggested-tasks/$id/claim",
                buildJsonObject { put("surface", "console") },
                store,
            )
            assertEquals(HttpStatus.OK, taken.status, sid)
        }

        val badFolder = buildJsonObject {
            put("prompt", "x")
            put("cwd", "/a\u0000b")
        }
        val refused = restarted.answer(ModeCall("spawn_task", badFolder, session("sess-a"), store))
        assertTrue(refused is ModeAnswer.Error && "not a valid path" in refused.text, "$refused")
    }

    private fun post(
        route: splice.modes.api.ModeRoute,
        path: String,
        body: JsonObject,
        store: ModeStore,
    ) = route.handler.handle(ModeRequest("POST", path, emptyMap(), body, store))

    @Test
    fun `dismiss survives restart and release without cancelling an accepted start`() {
        val store = MemoryStore()
        val mode = CcdSessionMode()
        val taskId = spawn(mode, store, "sess-b", "Add unit tests")
        val claim = mode.routes.first { it.path.endsWith("/claim") }
        val resolve = mode.routes.first { it.path.endsWith("/resolve") }

        post(claim, "/api/suggested-tasks/$taskId/claim", buildJsonObject { put("surface", "console") }, store)
        val dismissAns = mode.answer(
            ModeCall("dismiss_task", buildJsonObject { put("task_id", taskId) }, session("sess-b"), store),
        ) as ModeAnswer.Text
        assertTrue("Dismissal saved" in dismissAns.text, dismissAns.text)

        val other = spawn(mode, store, "sess-b", "Fix the second test")
        val url = "/api/suggested-tasks/$other"
        val held = post(claim, "$url/claim", buildJsonObject { put("surface", "console") }, store)
        post(resolve, "$url/resolve", buildJsonObject { put("outcome", "withdraw") }, store)
        // A release names the claim it gives back, which only the claim's answer tells.
        val rel = post(
            CcdSessionMode().routes.first { it.path.endsWith("/resolve") },
            "$url/resolve",
            buildJsonObject {
                put("outcome", "released")
                put("claim_id", JsonScalars.str(held.body.jsonObject, "claim_id"))
            },
            store,
        )
        assertEquals("dismissed", JsonScalars.str(rel.body.jsonObject["task"]!!.jsonObject, "state"))

        val started = post(
            resolve,
            "/api/suggested-tasks/$taskId/resolve",
            buildJsonObject {
                put("outcome", "started")
                put("session_id", "sess-child-1")
            },
            store,
        )
        val row = started.body.jsonObject["task"]!!.jsonObject
        assertEquals("started", JsonScalars.str(row, "state"))
        assertEquals("sess-child-1", JsonScalars.str(row, "started_session_id"))

        val late = post(
            claim,
            "/api/suggested-tasks/$taskId/claim",
            buildJsonObject { put("surface", "console") },
            store,
        )
        assertEquals(HttpStatus.CONFLICT, late.status)
        assertEquals("not_pending", JsonScalars.str(late.body.jsonObject, "error"))
    }

    @Test
    fun `queue evicts oldest pending past 20 and mark_chapter records chapters`() {
        val store = MemoryStore()
        val clock = HandClock()
        val mode = CcdSessionMode(clock)
        for (i in 1..22) {
            spawn(mode, store, "sess-cap", "Task $i")
        }
        val listRoute = mode.routes.first { it.path == "/api/suggested-tasks" }
        val listed = listRoute.handler.handle(
            ModeRequest("GET", "/api/suggested-tasks", mapOf("session" to "sess-cap"), null, store),
        )
        val tasks = (listed.body.jsonObject["tasks"] as JsonArray).map { it.jsonObject }
        assertEquals(20, tasks.count { JsonScalars.str(it, "state") == "pending" })
        val dismissed = tasks.filter { JsonScalars.str(it, "state") == "dismissed" }
        assertEquals(listOf("Task 1", "Task 2"), dismissed.map { JsonScalars.str(it, "title") })

        val claim = mode.routes.first { it.path.endsWith("/claim") }
        val console = buildJsonObject { put("surface", "console") }
        for (i in 1..MAX_PENDING_SUGGESTIONS + 1) {
            val id = spawn(mode, store, "sess-claims", "Task $i")
            assertEquals(HttpStatus.OK, post(claim, "/api/suggested-tasks/$id/claim", console, store).status)
        }
        val input = buildJsonObject {
            put("title", "Unclaimed")
            put("prompt", "x")
        }
        val queued = mode.answer(ModeCall("spawn_task", input, session("sess-claims"), store)) as ModeAnswer.Text
        assertTrue("at position 1." in queued.text && "Task " !in queued.text, queued.text)
        val claimed = rows(mode, store, "/api/suggested-tasks", "tasks", "sess-claims")
        assertEquals(MAX_PENDING_SUGGESTIONS + 1, claimed.count { JsonScalars.str(it, "state") == "in_flight" })

        clock.now = clock.now.plusSeconds(CLAIM_LEASE_SECONDS)
        val lapsed = rows(mode, store, "/api/suggested-tasks", "tasks", "sess-claims")
        assertEquals(MAX_PENDING_SUGGESTIONS, lapsed.count { JsonScalars.str(it, "state") == "pending" })
        assertEquals(2, lapsed.count { JsonScalars.str(it, "state") == "dismissed" })

        val chapAns = mode.answer(
            ModeCall(
                tool = "mark_chapter",
                input = buildJsonObject {
                    put("title", "Test verification")
                    put("summary", "Running integration tests")
                },
                session = session("sess-cap"),
                store = store,
            ),
        ) as ModeAnswer.Text
        assertTrue("Test verification" in chapAns.text, chapAns.text)

        val chapRoute = mode.routes.first { it.path == "/api/chapters" }
        val chapRes = chapRoute.handler.handle(
            ModeRequest("GET", "/api/chapters", mapOf("session" to "sess-cap"), null, store),
        )
        val chaps = (chapRes.body.jsonObject["chapters"] as JsonArray).map { it.jsonObject }
        assertEquals(1, chaps.size)
        assertEquals("Test verification", JsonScalars.str(chaps[0], "title"))
    }

    /** A clock the test moves by hand. */
    private class HandClock(var now: Instant = Instant.parse("2026-12-24T10:00:00Z")) : Clock() {
        override fun instant(): Instant = now
        override fun getZone(): ZoneId = ZoneOffset.UTC
        override fun withZone(zone: ZoneId): Clock = this
    }

    private fun rows(
        mode: CcdSessionMode,
        store: ModeStore,
        path: String,
        key: String,
        session: String? = null,
    ): List<JsonObject> {
        val query = session?.let { mapOf("session" to it) }.orEmpty()
        val listed = mode.routes.first { it.path == path }.handler.handle(ModeRequest("GET", path, query, null, store))
        return (listed.body.jsonObject[key] as JsonArray).map { it.jsonObject }
    }

    private fun chapter(mode: CcdSessionMode, store: ModeStore, sid: String, title: String) =
        mode.answer(ModeCall("mark_chapter", buildJsonObject { put("title", title) }, session(sid), store))

    @Test
    fun `a claim nobody resolved lapses, so the task is offered, claimed and withdrawn again`() {
        val store = MemoryStore()
        val clock = HandClock()
        val mode = CcdSessionMode(clock)
        val taskId = spawn(mode, store, "sess-lost", "Fix the flaky test")
        val claim = mode.routes.first { it.path.endsWith("/claim") }
        val path = "/api/suggested-tasks/$taskId/claim"
        val console = buildJsonObject { put("surface", "console") }
        fun state() = JsonScalars.str(rows(mode, store, "/api/suggested-tasks", "tasks", "sess-lost").single(), "state")

        assertEquals(HttpStatus.OK, post(claim, path, console, store).status)
        clock.now = clock.now.plusSeconds(CLAIM_LEASE_SECONDS - 1)
        assertEquals("in_flight", state())
        assertEquals(HttpStatus.CONFLICT, post(claim, path, console, store).status)

        clock.now = clock.now.plusSeconds(1)
        assertEquals("pending", state())
        assertEquals(HttpStatus.OK, post(claim, path, console, store).status)

        clock.now = clock.now.plusSeconds(CLAIM_LEASE_SECONDS)
        val dismissed = mode.answer(
            ModeCall("dismiss_task", buildJsonObject { put("task_id", taskId) }, session("sess-lost"), store),
        ) as ModeAnswer.Text
        assertTrue("Withdrew" in dismissed.text, dismissed.text)

        val other = spawn(mode, store, "sess-lost", "Stale suggestion")
        post(claim, "/api/suggested-tasks/$other/claim", console, store)
        mode.answer(
            ModeCall("dismiss_task", buildJsonObject { put("task_id", other) }, session("sess-lost"), store),
        )
        clock.now = clock.now.plusSeconds(CLAIM_LEASE_SECONDS)
        val tasks = rows(CcdSessionMode(clock), store, "/api/suggested-tasks", "tasks", "sess-lost")
        assertEquals("dismissed", JsonScalars.str(tasks.single { JsonScalars.str(it, "task_id") == other }, "state"))
    }

    @Test
    fun `a claim an earlier build kept without its time is offered again`() {
        val store = MemoryStore()
        val mode = CcdSessionMode()
        val taskId = spawn(mode, store, "sess-old", "Fix the docs")
        val claim = mode.routes.first { it.path.endsWith("/claim") }
        post(claim, "/api/suggested-tasks/$taskId/claim", buildJsonObject { put("surface", "console") }, store)
        val kept = store.read("sess-old")!!
        for (time in listOf("", ""","claimed_at":"bad"""")) {
            store.write("sess-old", kept.replace(Regex(""","claimed_at":"[^"]*""""), time))

            val task = rows(mode, store, "/api/suggested-tasks", "tasks", "sess-old").single()
            assertEquals("pending", JsonScalars.str(task, "state"), time)
        }
    }

    @Test
    fun `the store keeps a bounded number of chapters and sessions, and names no task it no longer holds`() {
        val store = MemoryStore()
        val mode = CcdSessionMode()
        for (i in 0..MAX_CHAPTERS) chapter(mode, store, "sess-long", "Chapter $i")
        val chapters = rows(mode, store, "/api/chapters", "chapters", "sess-long")
        assertEquals(MAX_CHAPTERS, chapters.size)
        assertEquals("Chapter 1", JsonScalars.str(chapters.first(), "title"))

        val first = spawn(mode, store, "sess-long", "The first task")
        repeat(MAX_PENDING_SUGGESTIONS + MAX_RESOLVED_TASKS) { spawn(mode, store, "sess-long", "Task $it") }
        assertTrue(first !in store.read("_index")!!, "a task past the kept ones leaves the index")

        for (i in 1..MAX_KEPT_SESSIONS) chapter(mode, store, "sess-$i", "Work")
        assertTrue("sess-long" !in store.read("_index")!!, "the session written to longest ago is forgotten")
        assertEquals(0, rows(mode, store, "/api/suggested-tasks", "tasks", "sess-long").size)
        assertEquals(MAX_KEPT_SESSIONS, rows(mode, store, "/api/chapters", "chapters").size)
    }
}
