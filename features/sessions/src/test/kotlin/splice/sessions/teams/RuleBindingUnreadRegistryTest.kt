// NEW: Dec 29, 2026 — a session's start, posted to the hook route its Claude Code calls, in the repo of a team with
// one rule slot. Whether the session that slot names still runs is the registry's to say, and a registry that could
// not be read says nothing.
package splice.sessions.teams

import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.launch.LaunchHead
import splice.launch.LaunchHeads
import splice.launch.resume.ResumeHookRoute
import splice.launch.resume.SessionStarts
import splice.sessions.registry.SessionRegistry
import splice.sessions.registry.SessionRoute
import java.nio.file.Files
import java.nio.file.Path

private const val MEMBER = "c9c9c9c9-0000-4000-8000-000000000009"
private const val STARTING = "d1d1d1d1-0000-4000-8000-000000000010"

class RuleBindingUnreadRegistryTest {
    @TempDir
    lateinit var tmp: Path

    private val registrations by lazy { tmp.resolve("sessions") }

    /** The session the slot holds once [STARTING] started in the repo, when it held [member] before. */
    private fun slotAfterStart(member: String?): String? {
        val repo = Files.createDirectories(tmp.resolve("repo"))
        val store = TeamStore(tmp.resolve("teams.json"))
        val slot = TeamSlot(id = "b1", role = "builder", head = "claude", session = member, bindByRule = true)
        val team = store.upsert(Team(name = "atlas", repo = repo.toString(), slots = listOf(slot)))
        val registry = SessionRegistry(registrations, routeOf = { SessionRoute.Unknown }, pidAlive = { true })
        val rule = TeamRuleBinding(store, registry)
        val noHeads = object : LaunchHeads {
            override fun all(): List<LaunchHead> = emptyList()

            override fun byKey(key: String): LaunchHead? = null

            override fun targets(name: String): List<LaunchHead> = emptyList()
        }
        val hook = ResumeHookRoute(noHeads, log = {}, starts = SessionStarts(rule::started))
        testApplication {
            application { routing { post("/hooks/resume/{head}") { hook.resume(call) } } }
            val reply = client.post("/hooks/resume/door") {
                setBody("""{"source":"startup","session_id":"$STARTING","cwd":"$repo"}""")
            }
            assertEquals(HttpStatusCode.OK, reply.status, reply.bodyAsText())
        }
        return store.team(team.id)?.slots?.single()?.session
    }

    @Test
    fun `a member keeps its slot while the registry cannot be read`() {
        Files.writeString(registrations, "a file where the folder should be")

        assertEquals(MEMBER, slotAfterStart(member = MEMBER))
    }

    @Test
    fun `a slot with no session is still taken while the registry cannot be read`() {
        Files.writeString(registrations, "a file where the folder should be")

        assertEquals(STARTING, slotAfterStart(member = null))
    }

    @Test
    fun `a slot whose session the registry no longer runs is taken`() {
        Files.createDirectories(registrations)

        assertEquals(STARTING, slotAfterStart(member = MEMBER))
    }
}
