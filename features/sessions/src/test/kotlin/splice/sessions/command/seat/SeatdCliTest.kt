package splice.sessions.command.seat

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.terminal.TerminalOutput
import splice.core.util.EnvReader
import splice.core.util.JsonScalars
import splice.daemonclient.ControlReply
import splice.daemonclient.PostReading
import splice.sessions.command.launch.DefaultShimLocator
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions

class SeatdCliTest {

    @Test
    fun `locator runs the seatd on the PATH, and splice's own copy when the PATH has none`(@TempDir tmp: Path) {
        val shareDir = tmp.resolve("share/splice")
        val pathDir = tmp.resolve("usr-bin")
        val managed = seatdIn(shareDir.resolve("seatd/0.1.0"))

        val env = envOf(
            "HOME" to tmp.toString(),
            "SPLICE_SHARE_DIR" to shareDir.toString(),
            "PATH" to pathDir.toString(),
        )
        assertEquals(managed.toAbsolutePath().normalize(), DefaultSeatdLocator(env).find())

        // The person's own install is the one their daemon runs, so it is the one splice talks to.
        val theirs = seatdIn(pathDir)
        assertEquals(theirs, DefaultSeatdLocator(env).find())
    }

    @Test
    fun `locator falls back from seatdRoot to PATH and binDir and returns null when absent`(@TempDir tmp: Path) {
        val shareDir = tmp.resolve("share/splice")
        val pathDir = tmp.resolve("path-bin")
        val binDir = tmp.resolve("local-bin")
        val onPath = seatdIn(pathDir)

        val envWithPath = envOf(
            "HOME" to tmp.toString(),
            "SPLICE_SHARE_DIR" to shareDir.toString(),
            "SPLICE_BIN_DIR" to binDir.toString(),
            "PATH" to pathDir.toString(),
        )
        assertEquals(onPath, DefaultSeatdLocator(envWithPath).find())

        Files.delete(onPath)
        val inBinDir = seatdIn(binDir)
        assertEquals(inBinDir, DefaultSeatdLocator(envWithPath).find())

        Files.delete(inBinDir)
        assertNull(DefaultSeatdLocator(envWithPath).find())
    }

    @Test
    fun `shim locator detects whether claude on PATH links to splice-launch`(@TempDir tmp: Path) {
        val shareDir = tmp.resolve("share/splice")
        val binDir = Files.createDirectories(tmp.resolve("bin"))
        val shim = makeExecutable(shareDir.resolve("splice-launch"))
        val claudeLink = binDir.resolve("claude")
        Files.createSymbolicLink(claudeLink, shim)

        val env = envOf(
            "HOME" to tmp.toString(),
            "SPLICE_SHARE_DIR" to shareDir.toString(),
            "SPLICE_BIN_DIR" to binDir.toString(),
            "PATH" to binDir.toString(),
        )
        assertTrue(DefaultShimLocator(env).claudeOnPathIsSplice())

        Files.delete(claudeLink)
        makeExecutable(claudeLink)
        assertFalse(DefaultShimLocator(env).claudeOnPathIsSplice())
    }

    @Test
    fun `start builds exact seatd flags for detached invocation`(@TempDir tmp: Path) {
        val recorded = mutableListOf<SeatdInvocation>()
        val cli = SeatdCli(
            locator = fixedLocator(tmp.resolve("seatd")),
            runner = SeatdRunner { invocation ->
                recorded += invocation
                SeatdCommandResult(0, """{"ok":true,"command":"start","result":{"pid":4242}}""", "")
            },
        )

        val detached = cli.start(
            SeatStartRequest(
                name = "worker-a",
                provider = "claude",
                workDir = tmp.resolve("repo"),
                model = "gpt-5.6-sol",
                env = mapOf("SPLICE_PEER_NAME" to "worker-a", "SPLICE_HEAD" to "claude-splice"),
                mode = SeatStartMode.DETACHED_JSON,
                extraArgs = listOf("-p", "hi"),
            ),
        )
        assertTrue(detached is SeatdReply.Ok)
        assertEquals(
            listOf(
                "start", "worker-a",
                "--provider", "claude",
                "--work-dir", tmp.resolve("repo").toAbsolutePath().normalize().toString(),
                "--model", "gpt-5.6-sol",
                "--env", "SPLICE_HEAD=claude-splice",
                "--env", "SPLICE_PEER_NAME=worker-a",
                "--json",
                "--", "-p", "hi",
            ),
            recorded[0].args,
        )
        assertEquals(false, recorded[0].inheritIo)
    }

    @Test
    fun `start builds exact seatd flags for attached invocation`(@TempDir tmp: Path) {
        val recorded = mutableListOf<SeatdInvocation>()
        val cli = SeatdCli(
            locator = fixedLocator(tmp.resolve("seatd")),
            runner = SeatdRunner { invocation ->
                recorded += invocation
                SeatdCommandResult(0, "", "")
            },
        )
        val attached = cli.start(
            SeatStartRequest(
                name = "worker-b",
                provider = "claude",
                workDir = tmp.resolve("repo"),
                mode = SeatStartMode.ATTACH,
            ),
        )
        assertTrue(attached is SeatdReply.Ok)
        assertTrue("--attach" in recorded[0].args)
        assertTrue("--json" !in recorded[0].args)
        assertEquals(true, recorded[0].inheritIo)
    }

    @Test
    fun `peer bridge looks up attached native peer, sends via self-send, and revokes on stop`(@TempDir tmp: Path) {
        val stateDir = Files.createDirectories(tmp.resolve("state"))
        Files.writeString(stateDir.resolve("mgmt-key"), "mgmt-secret\n")
        val peerKeyFile = tmp.resolve("caller.key")
        Files.writeString(peerKeyFile, "caller-peer-secret\n")
        val env = envOf(
            "HOME" to tmp.toString(),
            "SPLICE_STATE_DIR" to stateDir.toString(),
            "SPLICE_CONTROL_PORT" to "3996",
            "SPLICE_PEER_KEY_FILE" to peerKeyFile.toString(),
        )
        val posted = mutableListOf<Pair<String, String>>()
        val transport = object : PeerControlTransport {
            override fun get(url: String, bearer: String): ControlReply {
                assertEquals("http://127.0.0.1:3996/api/peers", url)
                assertEquals("mgmt-secret", bearer)
                val alpha = """{"name":"alpha","alive":true,"socket":"/tmp/cc-socks/99.sock"}"""
                return ControlReply(200, """{"peers":[$alpha]}""")
            }

            override fun post(url: String, bearer: String, jsonBody: String): PostReading {
                assertEquals("http://127.0.0.1:3996/api/peers/self/send", url)
                assertEquals("caller-peer-secret", bearer)
                posted += url to jsonBody
                return PostReading.Answered(ControlReply(200, """{"msgId":"m-42"}"""))
            }

            override fun delete(url: String, bearer: String): ControlReply {
                assertEquals("http://127.0.0.1:3996/api/peers/alpha", url)
                return ControlReply(200, """{"revoked":"alpha"}""")
            }
        }

        val bridge = ControlPlanePeerBridge(env, TerminalOutput {}, transport)
        assertEquals(PeerLookupOutcome.Attached("/tmp/cc-socks/99.sock"), bridge.lookup("alpha"))
        assertEquals(PeerLookupOutcome.Pending, bridge.lookup("other"))
        assertEquals(PeerSendOutcome.Sent("m-42"), bridge.sendAsPeer("alpha", "hello peer"))
        val sentBody = Json.parseToJsonElement(posted.single().second).jsonObject
        assertEquals("alpha", JsonScalars.str(sentBody, "to"))
        assertEquals("hello peer", JsonScalars.str(sentBody, "text"))
        assertEquals(PeerBridgeOutcome.Ok, bridge.revoke("alpha"))
    }

    @Test
    fun `peer bridge classifies 404 and unavailable 409 as NotReady and 403 as Failed`(@TempDir tmp: Path) {
        val peerKeyFile = tmp.resolve("caller.key")
        Files.writeString(peerKeyFile, "caller-secret\n")
        val env = envOf("HOME" to tmp.toString(), "SPLICE_PEER_KEY_FILE" to peerKeyFile.toString())
        val replies = ArrayDeque(
            listOf(
                ControlReply(404, """{"status":"unavailable","reason":"unknown peer"}"""),
                ControlReply(409, """{"status":"unavailable","reason":"no socket yet"}"""),
                ControlReply(403, """{"error":"outside sendTo"}"""),
            ),
        )
        val transport = object : PeerControlTransport {
            override fun get(url: String, bearer: String): ControlReply? = null
            override fun post(url: String, bearer: String, jsonBody: String): PostReading =
                PostReading.Answered(replies.removeFirst())
            override fun delete(url: String, bearer: String): ControlReply = ControlReply(404, """{"error":"none"}""")
        }
        val bridge = ControlPlanePeerBridge(env, TerminalOutput {}, transport)
        assertTrue(bridge.sendAsPeer("beta", "hi") is PeerSendOutcome.NotReady)
        assertTrue(bridge.sendAsPeer("beta", "hi") is PeerSendOutcome.NotReady)
        assertTrue(bridge.sendAsPeer("beta", "hi") is PeerSendOutcome.Failed)
    }

    /** A seatd as its release lays it: the program with `seatd-pipe` beside it. */
    private fun seatdIn(dir: Path): Path {
        makeExecutable(dir.resolve("seatd-pipe"))
        return makeExecutable(dir.resolve("seatd"))
    }

    private fun makeExecutable(path: Path): Path {
        Files.createDirectories(path.parent)
        Files.writeString(path, "#!/bin/sh\nexit 0\n")
        Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rwxr-xr-x"))
        return path
    }

    private fun fixedLocator(path: Path?): SeatdLocator = object : SeatdLocator {
        override fun find(): Path? = path
    }

    private fun envOf(vararg entries: Pair<String, String>): EnvReader {
        val map = entries.toMap()
        return EnvReader { key -> map[key] }
    }
}
