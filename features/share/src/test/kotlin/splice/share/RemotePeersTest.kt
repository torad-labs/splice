// The sessions on the owner's other machines (docs/peers.md, "Sessions on your other machines"): which machines are
// asked (Tailscale's peers that are online, untagged and the same user's, never this machine), how their lists merge
// into one directory a lookup reads, and the names it shows them by: plain, or `<name>@<machine>` on a collision. A
// machine that does not answer adds nothing. No network: Tailscale and each machine's list are faked.
//
// Plain Claude Code sessions (Dec 21, 2026, door-network decision 8's addendum): a machine's list holds them by a
// free-text name and a session id; the name is shown, spaces and all, the id is what a message names, a twin on one
// machine is listed by its short id, and an entry whose name an envelope cannot carry, or whose id is none, is skipped.
package splice.share

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import splice.core.util.ElapsedClock
import splice.share.client.ListedPeer
import splice.share.client.RemotePeer
import splice.share.client.RemotePeerDirectory
import splice.share.client.RemotePeerEntries
import splice.share.client.RemotePeerLabels
import splice.share.client.RemotePeerReads
import splice.share.client.TailnetMachine
import splice.share.client.TailnetMachines
import splice.share.client.TailscaleMachines
import splice.share.server.TailscaleCommand
import splice.share.server.TailscaleReply
import java.net.InetAddress
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicLong

private const val STORAGE = "can we please check the storage"
private const val STORAGE_ID = "5b7e19c4-2d8a-4f61-a3e0-9c4d7b2e8f15"

internal class RemotePeersTest {
    private fun status(
        text: String,
    ) = TailscaleCommand { TailscaleReply.Answered(Json.parseToJsonElement(text).jsonObject) }

    @Test
    fun `the machines asked are the owner's others that are online and untagged`() {
        val status = """
            {"BackendState":"Running","Self":{"UserID":7,"DNSName":"laptop.example-tailnet.ts.net."},
             "Peer":{
               "a":{"UserID":7,"Online":true,"DNSName":"build-box.example-tailnet.ts.net.","TailscaleIPs":["100.101.2.3","fd7a:115c:a1e0::3"]},
               "b":{"UserID":7,"Online":false,"DNSName":"old-desk.example-tailnet.ts.net.","TailscaleIPs":["100.101.2.4"]},
               "c":{"UserID":7,"Online":true,"Tags":["tag:server"],"DNSName":"ci.example-tailnet.ts.net.","TailscaleIPs":["100.101.2.5"]},
               "d":{"UserID":9,"Online":true,"DNSName":"friend.example-tailnet.ts.net.","TailscaleIPs":["100.101.2.6"]},
               "e":{"UserID":7,"Online":true,"DNSName":"Desk.example-tailnet.ts.net.","TailscaleIPs":["100.101.2.7"]}
             }}
        """.trimIndent()
        val machines = TailscaleMachines(status(status)).owned()
        assertEquals(listOf("build-box", "desk"), machines.map { it.name })
        assertEquals(
            listOf(InetAddress.getByName("100.101.2.3"), InetAddress.getByName("fd7a:115c:a1e0::3")),
            machines.first().addresses,
        )
    }

    @Test
    fun `no machine is asked when Tailscale is not running, logged out, or cannot be asked`() {
        val stopped = """{"BackendState":"Stopped","Self":{"UserID":7},"Peer":{"a":{"UserID":7,"Online":true,""" +
            """"DNSName":"build-box.ts.net.","TailscaleIPs":["100.101.2.3"]}}}"""
        val loggedOut = """{"BackendState":"Running","Self":{"UserID":0},"Peer":{}}"""
        assertTrue(TailscaleMachines(status(stopped)).owned().isEmpty())
        assertTrue(TailscaleMachines(status(loggedOut)).owned().isEmpty())
        assertTrue(TailscaleMachines { TailscaleReply.Failed("not installed") }.owned().isEmpty())
    }

    @Test
    fun `a remote session keeps its plain name unless one here or on another machine has it`() {
        val peers = listOf(
            RemotePeer("walk-b", "build-box"),
            RemotePeer("harbor", "build-box"),
            RemotePeer("gary", "build-box"),
            RemotePeer("gary", "desk"),
            RemotePeer("walk-b", "build-box"),
        )
        val listed = RemotePeerLabels(setOf("harbor", "walk-a")).of(peers)
        assertEquals(
            listOf("walk-b", "harbor@build-box", "gary@build-box", "gary@desk"),
            listed.map(ListedPeer::label),
        )
    }

    @Test
    fun `the directory merges every machine's list, and one that does not answer adds nothing`() {
        val directory = directory(
            machines("build-box", "desk", "quiet"),
            RemotePeerReads { machine ->
                when (machine.name) {
                    "build-box" -> listOf(RemotePeer("walk-b", "build-box", seat = "worker-api"))
                    "desk" -> listOf(RemotePeer("gary", "desk"))
                    else -> null
                }
            },
        )
        val peers = runBlocking { directory.peers() }
        assertEquals(listOf("walk-b@build-box", "gary@desk"), peers.map(RemotePeer::address))
        assertEquals(listOf("walk-b@build-box"), runBlocking { directory.lookup("worker-api") }.map { it.address })
    }

    @Test
    fun `a lookup that finds nothing asks the machines again, but not again at once`() {
        val clock = AtomicLong(0L)
        val running = ConcurrentLinkedQueue<RemotePeer>()
        val directory = directory(
            machines("build-box"),
            RemotePeerReads { running.toList() },
            ElapsedClock { clock.get() },
        )
        assertTrue(runBlocking { directory.lookup("walk-c") }.isEmpty())
        running += RemotePeer("walk-c", "build-box")
        assertTrue(runBlocking { directory.lookup("walk-c") }.isEmpty(), "asked again only after a moment")
        clock.set(2_500L)
        assertEquals(listOf("walk-c@build-box"), runBlocking { directory.lookup("walk-c") }.map { it.address })
    }

    @Test
    fun `a sender heard from is listed at once, so a reply by its name finds it`() {
        val directory = directory(machines("build-box"), RemotePeerReads { emptyList() })
        directory.heard(RemotePeer("gary", "build-box"))
        assertEquals(listOf("gary@build-box"), runBlocking { directory.lookup("gary") }.map { it.address })
    }

    @Test
    fun `a plain session is listed by its name, spaces and all, and beside a twin on its machine by its short id`() {
        val peers = listOf(
            RemotePeer(STORAGE, "laptop", sessionId = STORAGE_ID),
            RemotePeer("fix the build", "laptop", sessionId = "11112222-aaaa"),
            RemotePeer("fix the build", "laptop", sessionId = "33334444-bbbb"),
            RemotePeer("walk-a", "laptop", sessionId = "55556666-cccc"),
            RemotePeer(STORAGE, "laptop", sessionId = STORAGE_ID),
        )
        val listed = RemotePeerLabels(setOf("walk-a")).of(peers)
        assertEquals(
            listOf(STORAGE, "11112222@laptop", "33334444@laptop", "walk-a@laptop"),
            listed.map(ListedPeer::label),
        )
        assertEquals(
            listOf(STORAGE_ID, "11112222-aaaa", "33334444-bbbb", "55556666-cccc"),
            listed.map { it.peer.target },
            "a message names each one's session id",
        )
    }

    @Test
    fun `a machine's list is read with its plain sessions by name and id, and an unsafe name or a bad id is skipped`() {
        val text = """
            {"peers":[
              {"name":"harbor","displayName":"harbor","alive":true,"transport":"helper"},
              {"name":"$STORAGE","sessionId":"$STORAGE_ID","alive":true,"transport":"native","source":"session"},
              {"name":"a \"quoted\" name","sessionId":"6f708192-0001","source":"session"},
              {"name":"two\nlines","sessionId":"6f708192-0002","source":"session"},
              {"name":"<b>","sessionId":"6f708192-0003","source":"session"},
              {"name":"no id","source":"session"},
              {"name":"bad id","sessionId":"abc","source":"session"}
            ]}
        """.trimIndent()
        val peers = RemotePeerEntries().of("laptop", Json.parseToJsonElement(text).jsonObject)
        assertEquals(listOf("harbor@laptop", "$STORAGE@laptop"), peers.map(RemotePeer::address))
        val session = peers.last()
        assertEquals(STORAGE_ID, session.target)
        assertEquals("native", session.transport)
        assertEquals("harbor", peers.first().target)
        listOf(STORAGE, STORAGE_ID, STORAGE_ID.take(8)).forEach { assertTrue(session.answers(it), it) }
        assertFalse(session.answers(STORAGE_ID.take(6)), "a prefix that short names no one session")
    }

    @Test
    fun `a plain session heard from is listed once beside its machine's list, by its id`() {
        val desktop = RemotePeer(STORAGE, "laptop", sessionId = STORAGE_ID)
        val directory = directory(machines("laptop"), RemotePeerReads { listOf(desktop.copy(transport = "native")) })
        directory.heard(desktop)
        assertEquals(listOf(STORAGE_ID), runBlocking { directory.lookup(STORAGE) }.map(RemotePeer::target))
    }

    private fun machines(vararg names: String) =
        TailnetMachines { names.map { TailnetMachine(it, listOf(InetAddress.getByName("100.101.2.3"))) } }

    private fun directory(
        machines: TailnetMachines,
        reads: RemotePeerReads,
        clock: ElapsedClock = ElapsedClock { 0L },
    ) = RemotePeerDirectory(machines, reads, Dispatchers.IO, clock)
}
