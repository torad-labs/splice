package splice.sessions.peer.store

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.sessions.peer.PeerLabel
import splice.sessions.peer.owner.PeerOwnerProcesses
import java.nio.file.Files
import java.nio.file.Path

class PeerOwnerStoreTest {
    @Test
    fun `a registration keeps its actual owner across reload and rejects stale-owner retirement`(@TempDir dir: Path) =
        runBlocking {
            val owner = checkNotNull(PeerOwnerProcesses().capture(ProcessHandle.current().pid()))
            val store = PeerStore(dir)
            assertTrue(
                store.register(PeerRequest("owned-peer", dir.toString(), listOf("*"), owner), emptySet())
                    is PeerRegistration.Registered,
            )
            val reloaded = PeerStore(dir)
            assertEquals(owner, reloaded.nativeOwners["owned-peer"])
            assertFalse(reloaded.revoke("owned-peer", expectedOwner = owner.copy(procStart = owner.procStart + "0")))
            assertEquals(owner, reloaded.nativeOwners["owned-peer"])
            assertTrue(Files.exists(dir.resolve("peers/owned-peer/peer.key")))
            assertTrue(reloaded.revoke("owned-peer", expectedOwner = owner))
            assertFalse(Files.exists(dir.resolve("peers/owned-peer/peer.key")))
        }

    @Test
    fun `an ordinary persistent registration gains no guessed process owner on reload`(
        @TempDir dir: Path,
    ) = runBlocking {
        val store = PeerStore(dir)
        assertTrue(
            store.register(PeerRequest("persistent-peer", dir.toString(), listOf("*")), emptySet())
                is PeerRegistration.Registered,
        )
        assertNull(PeerStore(dir).nativeOwners["persistent-peer"])
    }

    @Test
    fun `displayName and seat persist across reload and match sendTo aliases`(@TempDir dir: Path) = runBlocking {
        val store = PeerStore(dir)
        val req = PeerRequest(
            name = "cc-4242",
            cwd = dir.toString(),
            sendTo = listOf("splice-lead", "local_abc-123"),
            label = PeerLabel(displayName = "splice-lead", seat = "splice-lead"),
        )
        assertTrue(store.register(req, emptySet()) is PeerRegistration.Registered)
        val reloaded = PeerStore(dir)
        assertEquals(PeerLabel("splice-lead", "splice-lead"), reloaded.labels["cc-4242"])
        val config = checkNotNull(reloaded.get("cc-4242"))
        assertTrue(reloaded.mayReach(config, "cc-9999", "uuid-1", listOf("splice-lead")))
        assertTrue(reloaded.mayReach(config, "other", "local_abc-123"))
        assertFalse(reloaded.mayReach(config, "unlisted", "uuid-2", listOf("other-seat")))
    }
}
