// The share listener's peer routes (docs/specs/door-network.md, "7. Peers on the tailnet"), over real HTTP against a
// listener on loopback: a caller the owner check admits reaches the daemon's peer routes, named by the machine
// Tailscale gives it and never by its body; a refused caller, a web page, a body that is not JSON or is too large,
// and a path the routes do not have are answered in the peer routes' own `{"error"}` shape.
package splice.share

import kotlinx.coroutines.Dispatchers
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.testing.TestPorts
import splice.core.topology.ShareConfig
import splice.core.util.EnvReader
import splice.share.server.AttachedPrefixes
import splice.share.server.LanAdmission
import splice.share.server.PeerCaller
import splice.share.server.PeerCallers
import splice.share.server.ShareListener
import splice.share.server.SharePeerAnswer
import splice.share.server.SharePeers
import splice.share.server.SharePrefix
import splice.share.server.TailnetIdentity
import splice.share.server.TailnetOwnerCheck
import splice.share.server.TailscaleCli
import java.net.InetAddress
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.ConcurrentLinkedQueue

// Long enough for a CLI that answers at once, however busy the machine is.
private const val CLI_ANSWER_MS = 30_000L

internal class SharePeersListenerTest {
    private val sharePort = TestPorts.reserve()
    private val http = HttpClient.newHttpClient()
    private var listener: ShareListener? = null

    /** The daemon's peer routes: each message they were handed, with the machine it was said to come from. */
    private val received = ConcurrentLinkedQueue<Pair<String, JsonObject?>>()
    private val peers = object : SharePeers {
        override suspend fun send(machine: String, body: JsonObject?): SharePeerAnswer {
            received += machine to body
            return SharePeerAnswer(202, buildJsonObject { put("msgId", "m-1") }, retryAfter = null)
        }

        override suspend fun list(machine: String): SharePeerAnswer =
            SharePeerAnswer(200, buildJsonObject { put("asked", machine) })
    }

    private fun listening(callers: PeerCallers, withPeers: Boolean = true) {
        listener = ShareListener(
            ShareConfig(enabled = true, port = sharePort),
            machine = "laptop",
            io = Dispatchers.IO,
            log = {},
            peers = peers.takeIf { withPeers },
            peerCallers = callers,
        ).also { it.start() }
    }

    private val owner = PeerCallers { PeerCaller.Owner("build-box") }

    @AfterEach
    fun stop() {
        listener?.stop()
        listener = null
    }

    private fun request(
        path: String,
        body: String? = null,
        headers: Map<String, String> = mapOf("Content-Type" to "application/json"),
    ): Pair<Int, JsonObject> {
        val builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:$sharePort$path"))
        headers.forEach { (name, value) -> builder.header(name, value) }
        val sent = if (body == null) builder.GET() else builder.POST(HttpRequest.BodyPublishers.ofString(body))
        val response = http.send(sent.build(), HttpResponse.BodyHandlers.ofString())
        return response.statusCode() to Json.parseToJsonElement(response.body()).jsonObject
    }

    private fun error(body: JsonObject): String = body.getValue("error").jsonPrimitive.content

    @Test
    fun `an admitted caller's message reaches the peer routes from the machine Tailscale names`() {
        listening(owner)
        val (status, body) = request("/peers/send", """{"from":"harbor","to":"walk-a","text":"hi","machine":"evil"}""")
        assertEquals(202, status, "$body")
        assertEquals("m-1", body.getValue("msgId").jsonPrimitive.content)
        val (machine, sent) = received.single()
        assertEquals("build-box", machine)
        assertEquals("walk-a", sent?.getValue("to")?.jsonPrimitive?.content)
    }

    @Test
    fun `an admitted caller reads the list as the peer routes answer it`() {
        listening(owner)
        val (status, body) = request("/peers")
        assertEquals(200, status, "$body")
        assertEquals("build-box", body.getValue("asked").jsonPrimitive.content)
    }

    @Test
    fun `a refused caller is told why, and nothing reaches the peer routes`() {
        listening(PeerCallers { PeerCaller.Refused("friends-box belongs to another Tailscale user") })
        val (status, body) = request("/peers/send", """{"to":"walk-a","text":"hi"}""")
        assertEquals(403, status, "$body")
        assertEquals("friends-box belongs to another Tailscale user", error(body))
        assertTrue(received.isEmpty())
    }

    @Test
    fun `a Tailscale CLI cut off in the middle of an endless answer is said to have answered too much`(
        @TempDir dir: Path,
    ) {
        val endless = dir.resolve("tailscale")
        Files.writeString(endless, "#!/bin/sh\nhead -c 4000000 /dev/zero || exit 3\n")
        Files.setPosixFilePermissions(endless, PosixFilePermissions.fromString("rwx------"))
        val tailnet = AttachedPrefixes { listOf(SharePrefix(InetAddress.getByName("100.101.102.103"), 32, "utun4")) }
        val cli = TailscaleCli(EnvReader { null }, timeoutMs = CLI_ANSWER_MS, places = listOf(endless.toString()))
        val check = TailnetOwnerCheck(LanAdmission("laptop", emptyList(), tailnet), TailnetIdentity(cli))
        listening(PeerCallers { check.caller("100.101.7.8") })

        val (status, body) = request("/peers")

        assertEquals(403, status, "$body")
        assertTrue(error(body).contains("tailscale status answered too much to read"), error(body))
    }

    @Test
    fun `a web page is refused before the owner check, in the peer shape`() {
        listening(owner)
        val headers = mapOf("Content-Type" to "application/json", "Origin" to "http://page.example")
        val (status, body) = request("/peers/send", """{"to":"walk-a","text":"hi"}""", headers)
        assertEquals(403, status, "$body")
        assertTrue(error(body).contains("web page"), error(body))
        assertTrue(received.isEmpty())
    }

    @Test
    fun `a body that is not JSON is refused`() {
        listening(owner)
        val (status, body) = request("/peers/send", "to=walk-a", mapOf("Content-Type" to "text/plain"))
        assertEquals(400, status, "$body")
        assertTrue(error(body).contains("application/json"), error(body))
    }

    @Test
    fun `a body past any message's size is refused unread`() {
        listening(owner)
        val text = "x".repeat(300_000)
        val (status, body) = request("/peers/send", """{"to":"walk-a","text":"$text"}""")
        assertEquals(413, status, "$body")
        assertTrue(received.isEmpty())
    }

    @Test
    fun `a path the peer routes do not have is a 404`() {
        listening(owner)
        val (status, body) = request("/peers/inbox")
        assertEquals(404, status, "$body")
        assertTrue(error(body).contains("no such path"), error(body))
    }

    @Test
    fun `a daemon with no peer routes says this machine takes no peer messages`() {
        listening(owner, withPeers = false)
        val (status, body) = request("/peers")
        assertEquals(404, status, "$body")
        assertTrue(error(body).contains("laptop takes no peer messages"), error(body))
    }
}
