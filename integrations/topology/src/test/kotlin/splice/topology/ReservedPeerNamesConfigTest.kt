// `[daemon] reserved_peer_names` (docs/peers.md): the names an install reserves are peer names. An entry no peer could
// register under is warned of, since it leaves the name meant open to any peer, and every other name stays reserved.
package splice.topology

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path

class ReservedPeerNamesConfigTest {
    @TempDir lateinit var directory: Path

    @Test
    fun `peer names an install reserves boot`() {
        val read = ConfigFindings.read("[daemon]\nreserved_peer_names = [\"inbox\", \"pager-2\"]\n", directory)
        assertTrue(read is ConfigRead.Ready, read.toString())
    }

    @Test
    fun `an entry that is no peer name is warned of by its key, and the others stay reserved`() {
        val read = ConfigFindings.read("[daemon]\nreserved_peer_names = [\"inbox\", \"Private-Inbox\"]\n", directory)
        val ready = assertInstanceOf(ConfigRead.Ready::class.java, read)
        assertEquals(listOf("daemon.reserved_peer_names"), ready.warnings.map { it.path })
        assertFalse(ready.warnings.toString().contains("Private-Inbox"), "a warning never repeats a value")
        assertTrue("inbox" in ready.topology.daemon.reservedPeerNames.orEmpty())
    }
}
