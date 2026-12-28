package splice.app.control

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import splice.app.control.gateway.StubServedProvider
import splice.app.desktop.DaemonDesktop
import splice.app.models.PoolCatalogRosters
import splice.app.provider.ModelRosters
import splice.app.provider.ServingProviders
import splice.auth.EndpointModels
import splice.client.desktop.DesktopAppConfig
import splice.core.model.ModelEntry
import splice.core.topology.LaunchDoor
import splice.core.topology.Topology
import splice.core.util.EnvReader
import splice.core.util.LogSink
import splice.desktop.setup.DesktopAppLibrary
import splice.sessions.manager.ManagerPointer
import splice.sessions.manager.ManagerPointerStore
import splice.sessions.teams.Team
import splice.sessions.teams.TeamSlot
import java.nio.file.Files
import java.nio.file.Path

private const val SESSION = "ae100000-0000-4012-8000-000000000001"
private const val SELECTOR = "claude-work--shared"

/** No legacy heads, no wrapper around plain claude, and two providers selling the same upstream id. */
internal class GatewayContinuationRouteTest : SessionRelaunchRig() {
    override fun gateway(): DaemonDesktop {
        val env = EnvReader { if (it == "HOME") home.toString() else null }
        val library = DesktopAppLibrary(DesktopAppConfig(env, osName = "Linux"), managedPaths = emptyList())
        val gateway = DaemonDesktop(Topology(), paths, log = {}, library = library)
        val providers = mapOf(
            "home" to listOf("shared"),
            "work" to listOf("shared"),
            "claude" to listOf("claude-opus-5-5"),
            "relay" to listOf(SELECTOR),
            "wide" to listOf("k3", "k3[1m]"),
        ).map { (key, ids) ->
            val rows = ids.map { ModelEntry(it, contextWindow = if (it.endsWith("[1m]")) 1_000_000 else 200_000) }
            StubServedProvider(key, "api-key", false, false, rows)
        }
        runBlocking {
            gateway.open(
                providers = ServingProviders { providers },
                desktopOnly = ServingProviders { emptyList() },
                controlPort = 3096,
                rosters = ModelRosters(paths, LogSink {}, EndpointModels(env)),
                poolRosters = PoolCatalogRosters(emptyMap()) { null },
            )
        }
        check(share.resolve("splice-launch").toFile().setExecutable(true))
        return gateway
    }

    /** Read the exact target as a separate Console client would, including the provider prefix. */
    private suspend fun selector(daemon: Daemon, provider: String): String = HttpClient(CIO).use { browser ->
        val response = browser.get("http://127.0.0.1:${daemon.port}/api/gateway") {
            header("Authorization", "Bearer ${daemon.key}")
        }
        val rows = Json.parseToJsonElement(response.bodyAsText()).jsonObject.getValue("providers").jsonArray
        val row = rows.single { it.jsonObject.getValue("key").jsonPrimitive.content == provider }
        row.jsonObject.getValue("models").jsonArray.single().jsonObject.getValue("selector").jsonPrimitive.content
    }

    private fun existing(transcripts: Path = home.resolve(".claude"), model: String = "claude-opus-5-5") {
        doorOf[SESSION] = LaunchDoor("claude-splice", "http://127.0.0.1:3096/door", null)
        start(
            SESSION,
            5_000_111,
            listOf(realClaude.toString(), "--agent", "reviewer", "--model", model, "original prompt"),
            environ = listOf("SPLICE=1"),
            transcripts = transcripts,
            model = model,
        )
    }

    @Test
    fun `moving a door session keeps its agent and id without replaying the opening prompt`() {
        serve(wrapped = false) { daemon ->
            existing()
            val pointer = ManagerPointerStore(paths.stateDir)
            pointer.write(ManagerPointer(SESSION, "door", true, null, "claude--claude-opus-5-5"))
            val selected = selector(daemon, "work")
            val reply = daemon.move(SESSION, """{"head":"door","model":"$selected"}""")
            assertEquals(HttpStatusCode.OK, reply.first, reply.second)
            val argv = terminal.restarted.single().command
            assertEquals(
                listOf("--agent", "reviewer", "-r", SESSION, "--model", SELECTOR),
                argv.drop(argv.indexOf(share.resolve("splice-launch").toString()) + 1),
            )
            assertTrue("SPLICE_HEAD=claude-splice" in argv)
            assertEquals(cwd(SESSION).toString(), terminal.restarted.single().directory)
            assertEquals(SELECTOR, pointer.read()?.model, "a manager must resume where Continue on put it")
            val again = daemon.move(SESSION, """{"head":"door","model":"$selected"}""")
            assertEquals("true", said(again.second, "unchanged"), "no new reply has updated the transcript yet")
            assertEquals(1, terminal.restarted.size)
        }
    }

    @Test
    fun `a stale selector and an unchanged model both leave the warm session alone`() {
        serve(wrapped = false) { daemon ->
            existing()
            val stale = daemon.move(SESSION, """{"head":"door","model":"shared"}""")
            assertEquals(HttpStatusCode.Conflict, stale.first)
            val current = selector(daemon, "claude")
            val unchanged = daemon.move(SESSION, """{"head":"door","model":"$current"}""")
            assertEquals(HttpStatusCode.OK, unchanged.first, unchanged.second)
            assertEquals("true", said(unchanged.second, "unchanged"))
            assertTrue(terminal.sent.isEmpty() && terminal.held.isEmpty() && terminal.restarted.isEmpty())
        }
    }

    @Test
    fun `an exact selector wins over the same string used as a relay's upstream id`() {
        serve(wrapped = false) { daemon ->
            existing(model = SELECTOR)
            val relay = selector(daemon, "relay")
            val reply = daemon.move(SESSION, """{"head":"door","model":"$relay"}""")
            assertEquals(HttpStatusCode.OK, reply.first, reply.second)
            assertEquals(listOf("--model", relay), terminal.restarted.single().command.takeLast(2))
        }
    }

    @Test
    fun `a different window of the same model is an explicit change`() {
        serve(wrapped = false) { daemon ->
            val base = selector(daemon, "wide")
            existing(model = base)
            val large = "$base[1m]"
            val reply = daemon.move(SESSION, """{"head":"door","model":"$large"}""")
            assertEquals(HttpStatusCode.OK, reply.first, reply.second)
            assertEquals(listOf("--model", large), terminal.restarted.single().command.takeLast(2))
        }
    }

    @Test
    fun `a manager relaunch without a readable transcript keeps its saved selector`() {
        serve(wrapped = false) { daemon ->
            val saved = selector(daemon, "work")
            existing(home.resolve("elsewhere"), saved)
            val pointer = ManagerPointerStore(paths.stateDir)
            pointer.write(ManagerPointer(SESSION, "door", true, null, saved))
            val reply = daemon.relaunch(SESSION)
            assertEquals(HttpStatusCode.OK, reply.first, reply.second)
            assertEquals(saved, pointer.read()?.model)
            assertTrue(saved in terminal.restarted.single().command)
        }
    }

    @Test
    fun `resuming an ended session opens a new terminal only while it stays ended`() {
        serve(wrapped = false) { daemon ->
            existing()
            val selected = selector(daemon, "work")
            val resume = """{"head":"door","model":"$selected","owner":"ended"}"""
            alive.clear()
            terminal.running.clear()
            val reply = daemon.move(SESSION, resume)
            assertEquals(HttpStatusCode.OK, reply.first, reply.second)
            assertEquals(listOf("-r", SESSION, "--model", SELECTOR), terminal.opened.single().takeLast(4))

            val stale = daemon.move(SESSION, resume)
            assertEquals(HttpStatusCode.Conflict, stale.first, stale.second)
            assertEquals("pane_taken", said(stale.second, "reason"))
            assertTrue(terminal.sent.isEmpty() && terminal.restarted.isEmpty())
        }
    }

    @Test
    fun `a local session outside the console returns the same choice for its own terminal`() {
        serve(wrapped = false) { daemon ->
            existing()
            panes.forget(SESSION)
            val selected = selector(daemon, "work")
            val reply = daemon.move(SESSION, """{"head":"door","model":"$selected"}""")
            assertEquals(HttpStatusCode.Conflict, reply.first, reply.second)
            assertEquals("/model $SELECTOR", said(reply.second, "model_command"), reply.second)
            assertTrue(terminal.sent.isEmpty())
        }
    }

    @Test
    fun `starting a member uses the selected provider rather than the first provider of the same model`() {
        serve(wrapped = false) { daemon ->
            val slot = TeamSlot("review", "Reviewer", "door", selector(daemon, "work"))
            val team = teams.create(Team(name = "checks", slots = listOf(slot)), "start-review").first
            val reply = daemon.startMember(team.id, slot.id)
            assertEquals(HttpStatusCode.OK, reply.first, reply.second)
            val id = checkNotNull(teams.team(team.id)?.slots?.single()?.session)
            val argv = terminal.opened.single()
            assertEquals(listOf("--session-id", id, "--name", "review", "--model", SELECTOR), argv.takeLast(6))
            assertTrue("SPLICE_HEAD=claude-splice" in argv)
            assertTrue(Files.isSameFile(share.resolve("splice-launch"), java.nio.file.Path.of(argv[argv.size - 7])))
        }
    }
}
