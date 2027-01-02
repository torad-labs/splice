// The sessions on the owner's other machines (docs/peers.md, "Sessions on your other machines"): the names they are
// shown by, plain, or `<name>@<machine>` on a collision.
//
// Plain Claude Code sessions (Dec 21, 2026, door-network decision 8's addendum): a machine's list holds them by a
// free-text name and a session id; the name is shown, spaces and all, the id is what a message names, and a twin on one
// machine is listed by its short id.
//
// Jan 2, 2027: share mode is removed, and with it the directory that asked each machine Tailscale listed for its
// sessions. The cases that held it (which machines are asked, how their lists merge, a lookup that asks again, a sender
// heard from, a machine's list read) went with it.
package splice.share

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import splice.share.client.ListedPeer
import splice.share.client.RemotePeer
import splice.share.client.RemotePeerLabels

private const val STORAGE = "can we please check the storage"
private const val STORAGE_ID = "5b7e19c4-2d8a-4f61-a3e0-9c4d7b2e8f15"

internal class RemotePeersTest {
    @Test
    fun `a plain session is listed by its name, spaces and all, and beside a twin on its machine by its short id`() {
        val peers = listOf(
            RemotePeer(STORAGE, "laptop", sessionId = STORAGE_ID),
            RemotePeer("fix the build", "laptop", sessionId = "11112222-aaaa"),
            RemotePeer("fix the build", "laptop", sessionId = "33334444-bbbb"),
            RemotePeer("fix the build", "laptop", sessionId = "33334444-bccc"),
            RemotePeer("walk-a", "laptop", sessionId = "55556666-cccc"),
            RemotePeer(STORAGE, "laptop", sessionId = STORAGE_ID),
        )
        val listed = RemotePeerLabels(setOf("walk-a")).of(peers)
        assertEquals(
            listOf(STORAGE, "11112222@laptop", "33334444-bb@laptop", "33334444-bc@laptop", "walk-a@laptop"),
            listed.map(ListedPeer::label),
        )
        assertEquals(
            listOf(STORAGE_ID, "11112222-aaaa", "33334444-bbbb", "33334444-bccc", "55556666-cccc"),
            listed.map { it.peer.target },
            "a message names each one's session id",
        )
    }
}
