// How a peer address is read on the sending side (docs/peers.md, "Message a session on another machine"):
// `<peer>@<machine>` goes to another machine of the tailnet; a target with no `@`, or whose machine is this one (by its
// OS name or its Tailscale name), stays local; anything else is refused in words that say what an address looks like.
// And a machine name that resolves off the tailnet is never sent to.
package splice.share

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import splice.share.client.PeerDestination
import splice.share.client.PeerDestinations
import splice.share.client.TailnetPeerClient
import splice.share.client.TailnetPeerReply
import splice.share.server.HostLookup
import splice.share.server.TailnetIdentity
import splice.share.server.TailnetNames
import splice.share.server.TailscaleCommand
import splice.share.server.TailscaleReply
import java.net.InetAddress

internal class PeerDestinationsTest {
    /** Tailscale calls this machine `laptop`; its OS calls it `laptop-os.local`. */
    private val tailscale = TailscaleCommand {
        val status = """{"BackendState":"Running","Self":{"UserID":7,"DNSName":"laptop.example-tailnet.ts.net."}}"""
        TailscaleReply.Answered(Json.parseToJsonElement(status).jsonObject)
    }
    private val destinations = PeerDestinations(TailnetIdentity(tailscale), "laptop-os.local")

    @Test
    fun `a target with no at sign stays local, whatever it names`() {
        for (to in listOf("harbor", "walk-a", "cc-4242", "0a8e7c2b-5d14-4f3a-9b61-2c7e8d9f0a1b")) {
            assertEquals(PeerDestination.Here(to), destinations.route(to))
        }
    }

    @Test
    fun `peer at another machine goes to that machine, by its lowercased name`() {
        assertEquals(PeerDestination.Machine("harbor", "build-box"), destinations.route("harbor@build-box"))
        assertEquals(PeerDestination.Machine("walk-a", "build-box"), destinations.route("walk-a@Build-Box"))
        assertEquals("harbor@build-box", PeerDestination.Machine("harbor", "build-box").address)
    }

    @Test
    fun `a session name with spaces goes before the at, and is what the message names until an id is known`() {
        for (name in listOf("can we please check the storage", "fix Bob's bug")) {
            val destination = destinations.route("$name@build-box")
            assertEquals(PeerDestination.Machine(name, "build-box"), destination, name)
            assertEquals(name, (destination as PeerDestination.Machine).to)
        }
        assertEquals("id-1", PeerDestination.Machine("fix Bob's bug", "build-box", to = "id-1").to)
    }

    @Test
    fun `peer at this machine is a local send to the peer`() {
        assertEquals(PeerDestination.Here("harbor"), destinations.route("harbor@laptop"), "Tailscale's name")
        assertEquals(PeerDestination.Here("harbor"), destinations.route("harbor@laptop-os"), "the OS's name")
        assertEquals(PeerDestination.Here("harbor"), destinations.route("harbor@localhost"))
    }

    @Test
    fun `an address of any other shape is refused, saying what one looks like`() {
        val shapes = mapOf(
            "@build-box" to "before the @",
            "harbor@" to "after the @",
            "a@b@c" to "with one @",
            "harbor@build-box.example.com" to "one label",
            "harbor@-box" to "one label",
            "har\"bor@build-box" to "before the @",
            "harbor@build box" to "one label",
        )
        for ((to, words) in shapes) {
            val malformed = assertInstanceOf(PeerDestination.Malformed::class.java, destinations.route(to), to)
            assertTrue(malformed.reason.contains(words), "$to: ${malformed.reason}")
        }
    }

    @Test
    fun `a machine name that resolves off the tailnet is never sent to`() = runBlocking {
        val lan = HostLookup { arrayOf(InetAddress.getByName("127.0.0.1"), InetAddress.getByName("192.168.1.9")) }
        val reply = TailnetPeerClient(Dispatchers.IO, lan).send("build-box", 1, buildJsonObject { put("to", "x") })
        val unavailable = assertInstanceOf(TailnetPeerReply.Unavailable::class.java, reply)
        assertEquals(503, unavailable.status)
        assertFalse(unavailable.sent, "nothing went out, so nothing can have arrived")
        assertTrue(unavailable.reason.contains("build-box resolves to no tailnet address here"), unavailable.reason)
    }

    @Test
    fun `a peer DNS does not know is found by the name Tailscale lists it under`() {
        val status = """{"BackendState":"Running","Self":{"UserID":7,"DNSName":"laptop.example-tailnet.ts.net."},
            "Peer":{"k1":{"DNSName":"build-box.example-tailnet.ts.net.","HostName":"Box","TailscaleIPs":
            ["100.101.7.8","fd7a:115c:a1e0::7"]},"k2":{"DNSName":"phone.example-tailnet.ts.net.","HostName":"build-box",
            "TailscaleIPs":["100.101.7.9"]}}}"""
        val identity =
            TailnetIdentity(TailscaleCommand { TailscaleReply.Answered(Json.parseToJsonElement(status).jsonObject) })
        assertEquals(
            listOf(InetAddress.getByName("100.101.7.8"), InetAddress.getByName("fd7a:115c:a1e0::7")),
            identity.addressesOf("build-box"),
            "matched by MagicDNS name, never by another peer's host name",
        )
        assertEquals(emptyList<InetAddress>(), identity.addressesOf("nowhere"))
        val absent = TailnetIdentity(TailscaleCommand { TailscaleReply.Failed("no Tailscale here") })
        assertEquals(emptyList<InetAddress>(), absent.addressesOf("build-box"))
    }

    @Test
    fun `an address Tailscale lists off the tailnet is never sent to either`() = runBlocking {
        val unknown = HostLookup { throw java.net.UnknownHostException("build-box") }
        val off = TailnetNames { listOf(InetAddress.getByName("192.168.1.9")) }
        val reply = TailnetPeerClient(
            Dispatchers.IO,
            unknown,
            off,
        ).send("build-box", 1, buildJsonObject { put("to", "x") })
        val unavailable = assertInstanceOf(TailnetPeerReply.Unavailable::class.java, reply)
        assertTrue(unavailable.reason.contains("Tailscale lists no peer by that name"), unavailable.reason)
    }
}
