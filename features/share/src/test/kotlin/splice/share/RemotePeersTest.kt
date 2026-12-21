// The sessions on the owner's other machines (docs/peers.md, "Sessions on your other machines"): which machines are
// asked (Tailscale's peers that are online, untagged and the same user's, never this machine), how their lists merge
// into one directory a lookup reads, and the names it shows them by: plain, or `<name>@<machine>` on a collision. A
// machine that does not answer adds nothing. No network: Tailscale and each machine's list are faked.
package splice.share

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import splice.core.util.ElapsedClock
import splice.share.client.ListedPeer
import splice.share.client.RemotePeer
import splice.share.client.RemotePeerDirectory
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
        directory.heard("build-box", "gary")
        assertEquals(listOf("gary@build-box"), runBlocking { directory.lookup("gary") }.map { it.address })
    }

    private fun machines(vararg names: String) =
        TailnetMachines { names.map { TailnetMachine(it, listOf(InetAddress.getByName("100.101.2.3"))) } }

    private fun directory(
        machines: TailnetMachines,
        reads: RemotePeerReads,
        clock: ElapsedClock = ElapsedClock { 0L },
    ) = RemotePeerDirectory(machines, reads, Dispatchers.IO, clock)
}
