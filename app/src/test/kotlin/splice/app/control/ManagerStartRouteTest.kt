package splice.app.control

import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import splice.app.control.api.HeadResolver
import splice.app.control.gateway.StubServedProvider
import splice.app.control.mount.ManagerMount
import splice.app.control.mount.SessionsWiring
import splice.app.desktop.DaemonDesktop
import splice.app.models.PoolCatalogRosters
import splice.app.provider.ModelRosters
import splice.app.provider.ServingProviders
import splice.auth.EndpointModels
import splice.client.desktop.DesktopAppConfig
import splice.core.config.UserHome
import splice.core.model.ModelEntry
import splice.core.session.SessionLines
import splice.core.topology.LaunchDoor
import splice.core.topology.Topology
import splice.core.util.EnvReader
import splice.core.util.LogSink
import splice.desktop.setup.DesktopAppLibrary
import splice.sessions.http.teams.SessionDriver
import splice.sessions.registry.SessionRegistry
import splice.sessions.registry.SessionRoute
import splice.storage.config.ConfigService
import splice.storage.config.MgmtKey
import splice.storage.config.StatePaths
import java.nio.file.Files

internal class ManagerStartRouteTest : SessionRelaunchRig() {
    @Test
    fun `a gateway manager keeps its model on adoption and resume`() = UserHome.within(home) {
        testApplication {
            val env = EnvReader { if (it == "HOME") home.toString() else null }
            val state = StatePaths(baseOverride = home.resolve("state"), envReader = env)
            val key = MgmtKey(state)
            val mount = manager(state, key)
            application { routing { mount.register(this) } }

            suspend fun startManager(body: String, expected: HttpStatusCode = HttpStatusCode.OK): String {
                val reply = client.post("/api/manager/start") {
                    header(HttpHeaders.Authorization, "Bearer ${key.get()}")
                    setBody(body)
                }
                val text = reply.bodyAsText()
                assertEquals(expected, reply.status, text)
                return text
            }

            val remembered = """{"head":"door"}"""
            startManager(remembered, HttpStatusCode.Conflict)
            val selector = "claude-work--shared"
            val fresh = startManager("""{"head":"door","model":"$selector"}""")
            val id = checkNotNull(said(fresh, "session_id"))
            assertEquals("door", said(fresh, "head"))
            val argv = terminal.opened.single()
            assertTrue("SPLICE_HEAD=claude-splice" in argv)
            assertEquals(listOf("--session-id", id, "--name", "splice-manager", "--model", selector), argv.takeLast(6))

            // A concurrent start finds that same manager; its choice must not replace the one the manager ran on.
            val live = startManager("""{"head":"door","model":"claude-home--shared"}""")
            assertEquals(id, said(live, "session_id"))
            val slug = checkNotNull(said(fresh, "folder")).replace(Regex("[^A-Za-z0-9]"), "-")
            val project = Files.createDirectories(state.claudeDir.resolve("projects").resolve(slug))
            Files.writeString(project.resolve("$id.jsonl"), "{}\n")
            terminal.send(checkNotNull(panes.paneFor(id)), "/exit")

            // The bare id is ambiguous. A rejected choice must leave the saved selector intact.
            startManager("""{"head":"door","model":"shared"}""", HttpStatusCode.Conflict)
            val waiting = client.get("/api/manager") { header(HttpHeaders.Authorization, "Bearer ${key.get()}") }
            val current = waiting.bodyAsText()
            assertEquals("resumable", said(current, "state"))
            assertEquals("door", said(current, "head"))
            val resumed = startManager(remembered)
            assertEquals(id, said(resumed, "session_id"))
            assertEquals(argv.dropLast(6) + listOf("-r", id, "--model", selector), terminal.opened.last())
        }
    }

    @Test
    fun `the manager's files stay in its folder when a folder inside it is linked elsewhere`() = UserHome.within(home) {
        testApplication {
            val env = EnvReader { if (it == "HOME") home.toString() else null }
            val state = StatePaths(baseOverride = home.resolve("state"), envReader = env)
            val key = MgmtKey(state)
            val mount = manager(state, key)
            application { routing { mount.register(this) } }
            val elsewhere = Files.createDirectories(home.resolve("elsewhere"))
            val folder = Files.createDirectories(home.resolve(".config/splice/manager"))
            Files.createSymbolicLink(folder.resolve(".claude"), elsewhere)

            val reply = client.post("/api/manager/start") {
                header(HttpHeaders.Authorization, "Bearer ${key.get()}")
                setBody("""{"head":"door","model":"claude-work--shared"}""")
            }

            assertEquals(HttpStatusCode.OK, reply.status, reply.bodyAsText())
            assertTrue(Files.isRegularFile(folder.resolve("CLAUDE.md")))
            assertEquals(emptyList<String>(), Files.list(elsewhere).use { all -> all.map { "$it" }.toList() })
        }
    }

    private suspend fun manager(state: StatePaths, key: MgmtKey): ManagerMount {
        val shim = Files.writeString(share.resolve("splice-launch"), "#!/bin/sh\n")
        check(shim.toFile().setExecutable(true))
        val door = LaunchDoor("claude-splice", "http://127.0.0.1:3096/door", null)
        val sessions = SessionRegistry(sessionsDir, { SessionRoute.Door(door) }, pidAlive = { true })
        val ports = FixturePorts()
        ports.sessionDriver = SessionDriver(terminal, panes)
        ports.desktop = servedGateway(state)
        val config = ConfigService(state, envReader = state.envReader)
        return ManagerMount(
            SessionsWiring(sessions, emptyMap(), config, ports, LogSink {}),
            sessions,
            emptyMap(),
            HeadResolver(emptyMap(), signalsFor(emptyMap())),
            config,
            ControlAuth(key, log = {}).guard(),
            SessionLines(),
        )
    }

    private suspend fun servedGateway(state: StatePaths): DaemonDesktop {
        val env = state.envReader
        val library = DesktopAppLibrary(DesktopAppConfig(env, osName = "Linux"), managedPaths = emptyList())
        val gateway = DaemonDesktop(Topology(), state, log = {}, library = library)
        val providers = listOf("home", "work").map { key ->
            StubServedProvider(key, "api-key", false, false, listOf(ModelEntry("shared", contextWindow = 200_000)))
        }
        gateway.open(
            providers = ServingProviders { providers },
            desktopOnly = ServingProviders { emptyList() },
            controlPort = 3096,
            rosters = ModelRosters(state, LogSink {}, EndpointModels(env)),
            poolRosters = PoolCatalogRosters(emptyMap()) { null },
        )
        return gateway
    }
}
