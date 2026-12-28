package splice.setup.wizard

import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.config.UserHome
import splice.core.terminal.TerminalOutput
import splice.core.util.EnvReader
import splice.daemonclient.DaemonRestart
import splice.lifecycle.seatd.SeatdCompanion
import splice.lifecycle.seatd.SeatdInstaller
import splice.lifecycle.seatd.SeatdRehearsal
import splice.lifecycle.upgrade.UpgradeVerb
import splice.lifecycle.upgrade.VersionedRestart
import splice.sessions.command.hook.StreamTerminal
import splice.setup.DaemonUp
import splice.setup.TestHost
import splice.setup.capability.CapabilityAftercare
import splice.setup.desktop.DesktopCommand
import splice.setup.desktop.DesktopConfirm
import splice.storage.install.seatdPipeRepository
import splice.terminal.ChoicePrompt
import splice.terminal.ConfirmPrompt
import splice.terminal.MultiSelectOutcome
import splice.terminal.Spinner
import splice.terminal.WizardFrame
import java.nio.file.Files
import java.nio.file.Path

class SeatdTouchpointsTest(@param:TempDir private val home: Path) {
    private val share = home.resolve("share")
    private val state = home.resolve("state")
    private val toml = home.resolve("config/splice/splice.toml")
    private val target = share.resolve("seatd/0.1.0/seatd-pipe")
    private val env = EnvReader { key ->
        when (key) {
            "HOME" -> home.toString()
            "XDG_CONFIG_HOME" -> home.resolve("config").toString()
            "SPLICE_SHARE_DIR" -> share.toString()
            "SPLICE_STATE_DIR" -> state.toString()
            else -> null
        }
    }
    private val said = StringBuilder()

    @Test
    fun `fresh setup only installs or records consent after the plan is confirmed`() = inHome {
        Files.createDirectories(share)
        Files.writeString(share.resolve("splice-launch"), "#!/bin/sh\n")
        val installer = SeatdRehearsal(env).installer()
        assertTrue(fresh(installer, confirmPlan = false))
        assertTrue("not installing" in said, said.toString())
        assertOffer()
        assertFalse(Files.exists(target) || Files.exists(state.resolve("seatd.json")))
        said.clear()
        assertFalse(
            fresh(installer, confirmPlan = true) { assertTrue(Files.isExecutable(target)) },
            "a fresh setup that connects no provider reports failure",
        )
        assertTrue("opted_in" in Files.readString(state.resolve("seatd.json")))
    }

    @Test
    fun `setup update installs the approved archive before checkup and does not ask twice`() = inHome {
        seedToml()
        val installer = SeatdRehearsal(env).installer()
        val ok = update(installer, answer = true) {
            assertEquals("seatd\n", Files.readString(target))
        }
        assertTrue(ok)
        assertOffer()
        assertTrue("Installed seatd 0.1.0" in said, said.toString())
        said.clear()
        assertTrue(update(installer, answer = false))
        assertFalse("Install seatd?" in said, said.toString())
        assertTrue("opted_in" in Files.readString(state.resolve("seatd.json")))
    }

    @Test
    fun `an unattended update remembers a decline and an interactive update can change it`() = inHome {
        seedToml()
        val installer = SeatdRehearsal(env).installer()
        assertTrue(update(installer, answer = false))
        assertOffer()
        assertTrue("declined" in Files.readString(state.resolve("seatd.json")))
        said.clear()
        assertTrue(update(installer, answer = null))
        assertTrue("you said no earlier" in said, said.toString())
        assertFalse(Files.exists(target))
        assertTrue(update(installer, answer = true))
        assertTrue(Files.isExecutable(target))
    }

    @Test
    fun `desktop yes still offers a choice, and going without reaches the daemon`() = inHome {
        val installer = SeatdRehearsal(env).installer()
        assertEquals(1, desktop(installer, answer = false, flags = listOf("--yes")))
        assertOffer()
        assertTrue("daemon isn't running" in said, said.toString())
        assertFalse(Files.exists(target))
    }

    @Test
    fun `desktop installs with affirmative consent before attempting to enable`() = inHome {
        val installer = SeatdRehearsal(env).installer()
        assertEquals(1, desktop(installer, answer = true, flags = listOf("--yes")))
        assertEquals("seatd\n", Files.readString(target))
        assertTrue("Installed seatd 0.1.0" in said, said.toString())
        assertTrue("daemon isn't running" in said, said.toString())
    }

    @Test
    fun `unattended Desktop continues and offers a retry when the seatd download is unavailable`() = inHome {
        assertEquals(1, desktop(SeatdRehearsal(env).missingAsset(), answer = null))
        assertTrue("download is still pending" in said && "splice setup --update" in said, said.toString())
        assertTrue("daemon isn't running" in said, said.toString())
        assertFalse(Files.exists(target))
    }

    @Test
    fun `only a consented existing installation is refreshed by the new release and auto is quiet`() = inHome {
        seedToml()
        val fixture = SeatdRehearsal(env)
        val next = fixture.installer("0.2.0")
        assertTrue(aftercare(next, auto = false))
        assertTrue("What's new / action needed" in said, said.toString())
        assertTrue(seatdPipeRepository in said && "splice setup --update" in said, said.toString())
        assertTrue(fixture.installer().install() is SeatdInstaller.Result.Installed)
        said.clear()
        assertTrue(aftercare(next, auto = true))
        val newTarget = share.resolve("seatd/0.2.0/seatd-pipe")
        assertFalse(Files.exists(newTarget))
        assertFalse("seatd" in said || "What's new / action needed" in said, said.toString())
        assertTrue(update(next, answer = false))
        assertTrue(aftercare(next, auto = true))
        assertFalse(Files.exists(newTarget))
    }

    @Test
    fun `an automatic upgrade refreshes the pin for a consented installation without output`() = inHome {
        seedToml()
        val fixture = SeatdRehearsal(env)
        assertTrue(update(fixture.installer(), answer = true))
        said.clear()
        assertTrue(aftercare(fixture.installer("0.2.0"), auto = true))
        assertEquals("seatd\n", Files.readString(share.resolve("seatd/0.2.0/seatd-pipe")))
        assertEquals("seatd\n", Files.readString(target))
        assertFalse("seatd" in said || "What's new / action needed" in said, said.toString())
    }

    @Test
    fun `moving splice's copy past the database change says to back it up, even in an automatic upgrade`() = inHome {
        seedToml()
        val fixture = SeatdRehearsal(env)
        assertTrue(update(fixture.installer("0.2.0"), answer = true))
        assertFalse("database" in said, said.toString())
        said.clear()
        assertTrue(aftercare(fixture.installer("0.3.0"), auto = true))
        assertTrue("0.2.0 can no longer open it" in said && "back up its database" in said, said.toString())
        said.clear()
        assertTrue(aftercare(fixture.installer("0.3.1"), auto = true))
        assertFalse("database" in said, said.toString())
        assertTrue(Files.isExecutable(share.resolve("seatd/0.3.0/seatd-pipe")), "the version before stays runnable")
    }

    @Test
    fun `an automatic upgrade surfaces a seatd cleanup notice while omitting routine install output`() = inHome {
        seedToml()
        val fixture = SeatdRehearsal(env)
        assertTrue(update(fixture.installer(), answer = true))
        said.clear()
        val location = SeatdInstaller.Location(share.resolve("seatd/0.2.0/seatd"), "0.2.0")
        val notice = "seatd 0.2.0 is active, but could not remove staging directory /tmp/seatd/.stage-leftover"
        val withCleanupNotice = object : SeatdCompanion {
            override fun installed() = location
            override fun current() = false
            override fun hasInstallation() = true
            override fun install() = SeatdInstaller.Result.Installed(location, notice)
        }
        assertTrue(aftercare(withCleanupNotice, auto = true))
        assertTrue(notice in said, said.toString())
        assertFalse("Installed seatd 0.2.0." in said || "What's new / action needed" in said, said.toString())
    }

    private fun assertOffer() {
        listOf("Install seatd?", "open-source", seatdPipeRepository, "Go on without seatd", "Gemini").forEach {
            assertTrue(said.contains(it, ignoreCase = true), said.toString())
        }
    }

    private fun seedToml() {
        Files.createDirectories(toml.parent)
        Files.writeString(toml, "[daemon]\nstate_dir = \"$state\"\nauto_update = false\n")
    }

    private suspend fun fresh(installer: SeatdCompanion, confirmPlan: Boolean, checkup: () -> Unit = {}): Boolean {
        val prompts = prompts(answer = true, confirmPlan = confirmPlan)
        return SetupCommand(
            TestHost.host,
            loginHead = { error("no plans selected") },
            prompts = prompts,
            detect = { emptyFacts() },
            env = env,
            effects = effects(installer, checkup),
        ).setup()
    }

    private fun prompts(answer: Boolean?, confirmPlan: Boolean = false): SetupPrompts =
        SetupPrompts(
            TestHost.err,
            frame = WizardFrame(
                out = said,
                ask = ConfirmPrompt { question, _ ->
                    said.appendLine(question)
                    when (question) {
                        "Continue without connecting a local provider?" -> true
                        "Install now?" -> confirmPlan
                        else -> false
                    }
                },
            ),
            pickHeads = HeadPicker { _, _ -> MultiSelectOutcome.Chosen(emptyList()) },
            pickLaunchers = HeadPicker { _, _ -> MultiSelectOutcome.Chosen(emptyList()) },
            pickMcpHarnesses = HeadPicker { _, _ -> MultiSelectOutcome.Chosen(emptyList()) },
            spinner = Spinner(tty = false),
            hasConsole = { answer != null },
            readLine = { if (checkNotNull(answer)) "1" else "2" },
        )
    private fun effects(installer: SeatdCompanion, checkup: () -> Unit): SetupEffects = SetupEffects(
        TestHost.host,
        env,
        add = object : ProfileAdd {
            override suspend fun invoke(name: String): Boolean = error("no plans selected")

            override fun checkup(env: EnvReader) = checkup()
        },
        seatd = installer,
    )

    private fun emptyFacts(): SetupFacts = SetupFacts(emptySet(), emptySet(), openRouterKey = false, daemonUp = false)

    private suspend fun update(installer: SeatdCompanion, answer: Boolean?, checkup: () -> Unit = {}): Boolean {
        val prompts = prompts(answer)
        return SetupUpdate(
            prompts,
            env,
            effects(installer, checkup),
            detect = { emptyFacts() },
            modes = SetupModes(prompts, env, rows = ModeRows { emptyList() }),
        ).run()
    }

    private suspend fun desktop(installer: SeatdCompanion, answer: Boolean?, flags: List<String> = emptyList()): Int {
        val output = TerminalOutput { said.appendLine(it) }
        return DesktopCommand(
            env,
            TestHost.host.copy(
                out = output,
                err = output,
                daemon = DaemonUp { false },
                restart = DaemonRestart { error("this test restarts no daemon") },
            ),
            stdin = StreamTerminal { answer != null },
            confirm = DesktopConfirm { question ->
                said.appendLine(question)
                checkNotNull(answer)
            },
            seatd = installer,
            hooks = splice.setup.desktop.DefaultDesktopHooks.create(
                env,
                output,
                ChoicePrompt(output, { answer != null }) { if (checkNotNull(answer)) "1" else "2" },
                installer,
                TestHost.host.restart,
            ),
        ).run(listOf("on") + flags)
    }

    private fun aftercare(installer: SeatdCompanion, auto: Boolean): Boolean {
        val out = TerminalOutput { said.appendLine(it) }
        val verb = UpgradeVerb(
            out,
            out,
            env,
            VersionedRestart { error("aftercare must not restart Splice") },
            aftercare = CapabilityAftercare(env, hub = { emptyList() }, seatd = installer).aftercare(out),
        )
        return verb.upgrade(if (auto) listOf("--aftercare", "--auto") else listOf("--aftercare")) == 0
    }

    private fun inHome(block: suspend () -> Unit) = UserHome.within(home) { runTest { block() } }
}
