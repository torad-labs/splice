package splice.app.cli.session

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.accounts.availability.AccountCounts
import splice.accounts.availability.AvailabilityReport
import splice.accounts.availability.AvailabilityStatus
import splice.accounts.availability.ProviderAvailability
import splice.accounts.availability.ProviderModelAvailability
import splice.accounts.availability.ProviderTarget
import splice.accounts.availability.UnavailableProvider
import splice.app.cli.Command
import splice.app.cli.CommandParser
import splice.app.cli.accounts.AvailabilitySource
import splice.app.cli.accounts.NoAvailability
import splice.core.terminal.TerminalOutput
import splice.core.util.EnvReader
import splice.core.util.JsonScalars
import splice.core.util.LocalTimeText
import java.nio.file.Path
import java.time.ZoneOffset

class SessionCommandTest {

    @Test
    fun `CommandParser registers splice session and prints help cleanly`() {
        val parser = CommandParser()
        assertEquals(Command.Session(listOf("list", "--json")), parser.parse(arrayOf("session", "list", "--json")))
        assertEquals(Command.Session(listOf("read", "worker-1")), parser.parse(arrayOf("session", "read", "worker-1")))
        val help = parser.help(arrayOf("session", "--help"))
        assertTrue(help != null && help.startsWith("usage: splice session "))
        assertTrue(help!!.contains("list") && help.contains("read|screen") && help.contains("resume"))
    }

    @Test
    fun `session list formats plain table and json output`(@TempDir tmp: Path) {
        val listJson = """{"ok":true,"command":"list","result":{"seats":[""" +
            """{"seat":"worker-1","pid":101,"exited":false,"workDir":"/work/a","activity":"working","model":"m1"},""" +
            """{"seat":"worker-2","pid":202,"exited":true,"workDir":"/work/b","activity":"idle"}]}}"""
        val rig = rig(tmp) { invocation ->
            assertEquals(listOf("list", "--by", "none", "--json"), invocation.args)
            SeatdCommandResult(0, listJson, "")
        }

        assertEquals(0, rig.command.run(listOf("list")))
        assertEquals(3, rig.stdout.size)
        assertTrue(rig.stdout[0].startsWith("SEAT"))
        assertTrue(
            rig.stdout[1].contains("worker-1") &&
                rig.stdout[1].contains("working") &&
                rig.stdout[1].contains("m1"),
        )
        assertTrue(rig.stdout[2].contains("worker-2") && rig.stdout[2].contains("exited"))

        rig.stdout.clear()
        assertEquals(0, rig.command.run(listOf("list", "--json")))
        val doc = Json.parseToJsonElement(rig.stdout.single()).jsonObject
        assertTrue(doc["ok"]!!.jsonPrimitive.boolean)
        val sessions = doc["sessions"]!!.jsonArray
        assertEquals(2, sessions.size)
        assertEquals("worker-1", JsonScalars.str(sessions[0].jsonObject, "seat"))
        assertEquals("exited", JsonScalars.str(sessions[1].jsonObject, "status"))
    }

    @Test
    fun `session read and screen alias combine status with read-screen or capture`(@TempDir tmp: Path) {
        val statusJson = """{"ok":true,"command":"status","result":{"seat":"dev","process":{"pid":77,""" +
            """"hasExited":false},"screen":{"hash":"abc123"},"declaration":{"workDir":"/repo","model":"gpt-5.6"},""" +
            """"activity":{"state":"idle"}}}"""
        val readJson = """{"ok":true,"command":"readScreen","result":{"frame":"hello screen\n","hash":"abc123"}}"""
        val captureJson = """{"ok":true,"command":"capture","result":{"text":"scrollback line\n"}}"""
        val seen = mutableListOf<List<String>>()
        val rig = rig(tmp) { invocation ->
            seen += invocation.args
            when (invocation.args.first()) {
                "status" -> SeatdCommandResult(0, statusJson, "")
                "read-screen" -> SeatdCommandResult(0, readJson, "")
                "capture" -> SeatdCommandResult(0, captureJson, "")
                else -> error("unexpected ${invocation.args}")
            }
        }

        assertEquals(0, rig.command.run(listOf("read", "dev", "--since", "oldhash", "--json")))
        assertEquals(
            listOf(
                listOf("status", "dev", "--json"),
                listOf("read-screen", "dev", "--since", "oldhash", "--json"),
            ),
            seen,
        )
        val doc = Json.parseToJsonElement(rig.stdout.single()).jsonObject
        assertEquals("dev", JsonScalars.str(doc, "seat"))
        assertEquals("idle", JsonScalars.str(doc, "status"))
        assertEquals("abc123", JsonScalars.str(doc, "hash"))
        assertEquals("screen", JsonScalars.str(doc, "mode"))
        assertEquals("hello screen\n", JsonScalars.str(doc, "screen"))

        rig.stdout.clear()
        seen.clear()
        assertEquals(0, rig.command.run(listOf("screen", "dev", "--capture")))
        assertEquals(listOf("capture", "dev", "--json"), seen[1])
        assertTrue(rig.stdout[0].contains("seat=dev") && rig.stdout[0].contains("model=gpt-5.6"))
        assertEquals("scrollback line", rig.stdout[1])

        assertEquals(2, rig.command.run(listOf("read", "dev", "--since", "h1", "--capture")))
    }

    @Test
    fun `session stop kills seat and best-effort revokes matching peer`(@TempDir tmp: Path) {
        val rig = rig(tmp) { invocation ->
            assertEquals(listOf("stop", "worker-1", "--json"), invocation.args)
            SeatdCommandResult(0, """{"ok":true,"command":"stop","result":{"stopped":true}}""", "")
        }
        assertEquals(0, rig.command.run(listOf("stop", "worker-1")))
        assertEquals(listOf("worker-1"), rig.revokedPeers)
        assertEquals(listOf("stopped worker-1 (peer revoked)"), rig.stdout)

        rig.stdout.clear()
        assertEquals(0, rig.command.run(listOf("stop", "worker-1", "--json")))
        val doc = Json.parseToJsonElement(rig.stdout.single()).jsonObject
        assertTrue(doc["stopped"]!!.jsonPrimitive.boolean)
        assertTrue(doc["peerRevoked"]!!.jsonPrimitive.boolean)
    }

    @Test
    fun `session resume resumes seat, checks native peer attachment, and attaches when requested`(@TempDir tmp: Path) {
        val seen = mutableListOf<SeatdInvocation>()
        val rig = rig(tmp) { invocation ->
            seen += invocation
            when (invocation.args.first()) {
                "resume" -> SeatdCommandResult(
                    0,
                    """{"ok":true,"command":"resume","result":{"pid":900,"workDir":"/repo","sessionId":"s-1"}}""",
                    "",
                )
                "attach" -> SeatdCommandResult(0, "", "")
                else -> error("unexpected ${invocation.args}")
            }
        }

        assertEquals(0, rig.command.run(listOf("resume", "worker-1", "--session", "s-1", "--json")))
        assertEquals(listOf("resume", "worker-1", "--session", "s-1", "--json"), seen[0].args)
        assertEquals(listOf("worker-1"), rig.lookedUpPeers)
        val doc = Json.parseToJsonElement(rig.stdout.single()).jsonObject
        assertTrue(doc["resumed"]!!.jsonPrimitive.boolean)
        assertTrue(doc["peerAttached"]!!.jsonPrimitive.boolean)
        assertEquals("/tmp/cc-socks/900.sock", JsonScalars.str(doc, "peerSocket"))

        seen.clear()
        assertEquals(0, rig.command.run(listOf("resume", "worker-1", "--attach")))
        assertEquals(listOf("attach", "worker-1"), seen[1].args)
        assertEquals(true, seen[1].inheritIo)

        assertEquals(2, rig.command.run(listOf("resume", "worker-1", "--attach", "--json")))
    }

    @Test
    fun `session list surfaces live provider availability in text footer and json`(@TempDir tmp: Path) {
        val listJson = """{"ok":true,"command":"list","result":{"seats":[""" +
            """{"seat":"worker-1","pid":101,"exited":false,"workDir":"/work/a","activity":"working"}]}}"""
        val report = AvailabilityReport(
            providers = listOf(
                ProviderAvailability(
                    target = ProviderTarget("codex", "claudex"),
                    status = AvailabilityStatus.AVAILABLE,
                    counts = AccountCounts(1, 1),
                    models = ProviderModelAvailability(readyModels = listOf("claude-codex--gpt-6.2-sol")),
                    earliestResetEpochSeconds = null,
                    reason = "1 of 1 login open",
                ),
                ProviderAvailability(
                    target = ProviderTarget("claude", "claude-splice"),
                    status = AvailabilityStatus.EXHAUSTED,
                    counts = AccountCounts(0, 2),
                    models = ProviderModelAvailability(),
                    earliestResetEpochSeconds = 1_800_086_400L,
                    reason = "0 of 2 logins open · 7d at 100%",
                ),
            ),
            availableModels = listOf("claude-codex--gpt-6.2-sol"),
            unavailableProviders = listOf(
                UnavailableProvider("claude", "claude-splice", AvailabilityStatus.EXHAUSTED, 1_800_086_400L, "0 of 2"),
            ),
        )
        val rig = rig(
            tmp,
            availability = object : AvailabilitySource {
                override fun read(): AvailabilityReport = report
            },
        ) { SeatdCommandResult(0, listJson, "") }

        assertEquals(0, rig.command.run(listOf("list")))
        assertTrue(rig.stdout.last().startsWith("Providers: "), rig.stdout.toString())
        assertTrue(rig.stdout.last().contains("available: codex (claude-codex--gpt-6.2-sol)"), rig.stdout.last())
        assertTrue(rig.stdout.last().contains("exhausted: claude"), rig.stdout.last())

        rig.stdout.clear()
        assertEquals(0, rig.command.run(listOf("list", "--json")))
        val doc = Json.parseToJsonElement(rig.stdout.single()).jsonObject
        val avail = doc.getValue("availability").jsonObject
        assertEquals(1, JsonScalars.int(avail, "version"))
        assertEquals(
            listOf("claude-codex--gpt-6.2-sol"),
            avail.getValue("available_models").jsonArray.mapNotNull(JsonScalars::str),
        )
    }

    @Test
    fun `missing seatd binary prints actionable setup guidance`() {
        val out = mutableListOf<String>()
        val err = mutableListOf<String>()
        val command = SessionCommand(
            env = EnvReader { null },
            out = TerminalOutput(out::add),
            err = TerminalOutput(err::add),
            seatd = SeatdCli(fixedLocator(null), SeatdRunner { error("should not run") }),
            peers = FakePeers(),
            availability = NoAvailability,
        )
        assertEquals(1, command.run(listOf("list")))
        assertTrue(err.single().contains("splice setup --update"))
        assertTrue(err.single().contains("splice desktop on"))
    }

    private class FakePeers : SessionPeerBridge {
        val lookedUp = mutableListOf<String>()
        val revoked = mutableListOf<String>()

        override fun lookup(name: String): PeerLookupOutcome {
            lookedUp += name
            return PeerLookupOutcome.Attached("/tmp/cc-socks/900.sock")
        }

        override fun sendAsPeer(target: String, text: String): PeerSendOutcome = PeerSendOutcome.Sent("m-1")

        override fun revoke(name: String): PeerBridgeOutcome {
            revoked += name
            return PeerBridgeOutcome.Ok
        }
    }

    private data class Rig(
        val command: SessionCommand,
        val stdout: MutableList<String>,
        val stderr: MutableList<String>,
        private val peers: FakePeers,
    ) {
        val lookedUpPeers: List<String> get() = peers.lookedUp
        val revokedPeers: List<String> get() = peers.revoked
    }

    private fun rig(
        tmp: Path,
        availability: AvailabilitySource = NoAvailability,
        runner: SeatdRunner,
    ): Rig {
        val stdout = mutableListOf<String>()
        val stderr = mutableListOf<String>()
        val peers = FakePeers()
        val command = SessionCommand(
            env = EnvReader { null },
            out = TerminalOutput(stdout::add),
            err = TerminalOutput(stderr::add),
            seatd = SeatdCli(fixedLocator(tmp.resolve("seatd")), runner),
            peers = peers,
            availability = availability,
            times = LocalTimeText(ZoneOffset.UTC),
        )
        return Rig(command, stdout, stderr, peers)
    }

    private fun fixedLocator(path: Path?): SeatdLocator = object : SeatdLocator {
        override fun find(): Path? = path
    }
}
