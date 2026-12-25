// `splice desktop off` managed-settings revert integration: removes Splice's wrapper cleanly when writable and
// never blocks `desktop off` when sudo is unavailable or non-interactive.
package splice.setup.desktop

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.client.ManagedSettings
import splice.client.PlatformPolicy
import splice.core.config.UserHome
import splice.core.terminal.TerminalOutput
import splice.core.util.EnvReader
import splice.daemonclient.DaemonRestart
import splice.desktop.setup.DesktopPrograms
import splice.sessions.command.hook.StreamTerminal
import splice.setup.DaemonUp
import splice.setup.TestHost
import splice.setup.wizard.SetupAgyCheck
import splice.setup.wizard.SetupManagedPolicy
import splice.setup.wizard.SetupRecovery
import splice.storage.config.MgmtKey
import splice.storage.config.StatePaths
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path

class DesktopOffManagedRevertTest(@param:TempDir private val home: Path) {
    private val state = home.resolve("state")
    private val platformDir = home.resolve("etc/claude-code")
    private val managed = ManagedSettings("Linux", platformDir = platformDir, policy = PlatformPolicy("Linux"))
    private val env = EnvReader { key ->
        when (key) {
            "HOME" -> home.toString()
            "SPLICE_STATE_DIR" -> state.toString()
            else -> null
        }
    }
    private val noRestart = DaemonRestart { error("this test restarts no daemon") }

    @Test
    fun `desktop off removes Splice managed settings when directly writable`() = inHome {
        val launch = DesktopPrograms(state).launch
        val direct = policyInstaller(env, directWritable = true)
        assertTrue(direct.install(launch) is ManagedInstallResult.Installed)
        assertTrue(Files.exists(platformDir.resolve("managed-settings.json")))

        withMockOffServer { portEnv ->
            val out = mutableListOf<String>()
            val cmd = offCommand(portEnv, out, direct, isTerminal = false)
            assertEquals(0, cmd.run(listOf("off")), out.toString())
            assertFalse(Files.exists(platformDir.resolve("managed-settings.json")))
            assertTrue(out.any { "Removed managed settings" in it }, out.toString())
        }
    }

    @Test
    fun `desktop off stays exit 0 and prints manual revert instructions when sudo is unavailable`() = inHome {
        val launch = DesktopPrograms(state).launch
        assertTrue(policyInstaller(env, directWritable = true).install(launch) is ManagedInstallResult.Installed)

        withMockOffServer { portEnv ->
            val out = mutableListOf<String>()
            val locked = policyInstaller(portEnv, directWritable = false)
            val cmd = offCommand(portEnv, out, locked, isTerminal = false)
            assertEquals(0, cmd.run(listOf("off")), out.toString())
            assertTrue(Files.exists(platformDir.resolve("managed-settings.json")))
            assertTrue(out.any { "splice desktop wrapper --uninstall" in it }, out.toString())
        }
    }

    @Test
    fun `desktop off stays exit 0 and prints manual revert instructions when sudo fails on a terminal`() = inHome {
        val launch = DesktopPrograms(state).launch
        assertTrue(policyInstaller(env, directWritable = true).install(launch) is ManagedInstallResult.Installed)

        withMockOffServer { portEnv ->
            val out = mutableListOf<String>()
            val failing = policyInstaller(
                portEnv,
                directWritable = false,
                runner = PrivilegeRunner { PrivilegeExit(1, "sudo: denied") },
            )
            val cmd = offCommand(portEnv, out, failing, isTerminal = true)
            assertEquals(0, cmd.run(listOf("off")), out.toString())
            assertTrue(out.any { "Could not automatically revert managed settings" in it }, out.toString())
            assertTrue(out.any { "splice desktop wrapper --uninstall" in it }, out.toString())
        }
    }

    @Test
    fun `desktop off restores pre-existing admin processWrapper and org policy instead of stripping it`() = inHome {
        Files.createDirectories(platformDir)
        val managedFile = platformDir.resolve("managed-settings.json")
        Files.writeString(
            managedFile,
            """{"processWrapper":"/opt/corp/wrapper","parentSettingsBehavior":"first-wins","env":{"CORP":"1"}}""",
        )
        val launch = DesktopPrograms(state).launch
        val direct = policyInstaller(env, directWritable = true)
        assertTrue(direct.install(launch) is ManagedInstallResult.Installed)

        withMockOffServer { portEnv ->
            val out = mutableListOf<String>()
            val cmd = offCommand(portEnv, out, direct, isTerminal = false)
            assertEquals(0, cmd.run(listOf("off")), out.toString())
            assertTrue(Files.exists(managedFile))
            val restored = Json.parseToJsonElement(Files.readString(managedFile)).jsonObject
            assertEquals("/opt/corp/wrapper", restored.getValue("processWrapper").jsonPrimitive.content)
            assertEquals("first-wins", restored.getValue("parentSettingsBehavior").jsonPrimitive.content)
            assertEquals("1", restored.getValue("env").jsonObject.getValue("CORP").jsonPrimitive.content)
            assertTrue(out.any { "Restored previous managed settings" in it }, out.toString())
        }
    }

    private fun offCommand(
        portEnv: EnvReader,
        out: MutableList<String>,
        installer: ManagedSettingsInstaller,
        isTerminal: Boolean,
    ): DesktopCommand {
        val output = TerminalOutput { out += it }
        val recovery = SetupRecovery(output, StreamTerminal { isTerminal })
        return DesktopCommand(
            env = portEnv,
            host = TestHost.host.copy(
                out = output,
                err = output,
                daemon = DaemonUp { true },
                restart = noRestart,
            ),
            stdin = StreamTerminal { isTerminal },
            hooks = DesktopCommandHooks(
                recovery = recovery,
                managedPolicy = SetupManagedPolicy(portEnv, output, recovery, managed, installer),
                agyCheck = SetupAgyCheck(portEnv, output, recovery, managed = managed, restart = noRestart),
            ),
        )
    }

    private fun policyInstaller(
        reader: EnvReader,
        directWritable: Boolean,
        runner: PrivilegeRunner = PrivilegeRunner { error("unexpected sudo: $it") },
    ): ManagedSettingsInstaller = ManagedSettingsInstaller(
        env = reader,
        osName = "Linux",
        managed = managed,
        runner = runner,
        timestamp = BackupTimestamp { "20261129-050000" },
        directWritable = DirectWritableProbe { directWritable },
        stateDir = state,
    )

    private suspend fun withMockOffServer(block: suspend (EnvReader) -> Unit) {
        val body = """{"said":"Desktop is off: splice's configuration was taken out of Claude Desktop."}"""
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/api/desktop/off") { ex ->
            val bytes = body.toByteArray()
            ex.responseHeaders.add("Content-Type", "application/json")
            ex.sendResponseHeaders(200, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        }
        server.start()
        try {
            val portEnv = EnvReader { key ->
                if (key == "SPLICE_CONTROL_PORT") server.address.port.toString() else env(key)
            }
            MgmtKey(StatePaths(baseOverride = state, envReader = portEnv)).get()
            block(portEnv)
        } finally {
            server.stop(0)
        }
    }

    private fun inHome(block: suspend () -> Unit) = UserHome.within(home) { runTest { block() } }
}
