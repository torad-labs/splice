// How a peer address is read on the sending side (docs/peers.md, "Message a session on another machine"):
// `<peer>@<machine>` names a session on another machine; a target with no `@`, or whose machine is this one by its OS
// name, stays local; anything else is refused in words that say what an address looks like.
//
// Jan 2, 2027: share mode is removed, and with it the Tailscale CLI that gave this machine a second name and the
// client that posted to another machine's share listener at a tailnet address. The cases that held those (this
// machine by its Tailscale name, a name that resolves off the tailnet, a peer found by the name Tailscale lists)
// went with them.
package splice.share

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import splice.share.client.PeerDestination
import splice.share.client.PeerDestinations

internal class PeerDestinationsTest {
    /** This machine's OS calls it `laptop-os.local`. */
    private val destinations = PeerDestinations("laptop-os.local")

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
    }

    @Test
    fun `peer at this machine is a local send to the peer`() {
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
}
