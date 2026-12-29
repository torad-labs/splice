// NEW: Dec 29, 2026: DELETE /api/peers/{name} clears the helper.json a dead helper left, except while another helper
// holds helper.lock: that one writes a helper.json of its own.
package splice.sessions.peerhost

import io.ktor.client.request.delete
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.routing.delete
import io.ktor.server.routing.routing
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.util.EnvReader
import splice.core.util.LogSink
import splice.sessions.peer.helper.HelperFile
import splice.sessions.peer.helper.HelperFiles
import splice.sessions.peer.helper.PeerStateFiles
import splice.sessions.peer.store.PeerLimits
import splice.sessions.peer.store.PeerRequest
import splice.sessions.peer.store.PeerStore
import splice.sessions.peercontrol.PeerManagementRoutes
import splice.sessions.peercontrol.PeerParts
import splice.sessions.peercontrol.PeerSendRate
import splice.sessions.peercontrol.PeerServiceSource
import splice.sessions.peercontrol.PeerServices
import splice.sessions.peercontrol.ShareTailnetSends
import splice.sessions.peercontrol.TailnetPeerRows
import splice.sessions.registry.SessionListing
import splice.sessions.registry.SessionRecord
import splice.sessions.registry.SessionSource
import splice.upstream.codemode.ProcessDispatchers
import java.nio.file.Files
import java.nio.file.Path

private const val PEER = "research"

class PeerHelperRecordTest {
    @TempDir
    lateinit var dir: Path

    private val store by lazy { PeerStore(dir.resolve("settings")) }
    private val files by lazy { PeerStateFiles(dir.resolve("state"), PEER) }

    private fun ApplicationTestBuilder.serve() {
        val registry = object : SessionSource {
            override fun read(): List<SessionRecord> = emptyList()
            override fun list(): SessionListing = SessionListing(read())
        }
        val registryDir = Files.createDirectories(dir.resolve("registry"))
        val places = PeerPlaces(dir.resolve("settings"), dir.resolve("state"), listOf(registryDir), runtimeDir = null)
        val helpers = PeerSupervisor(store, places, EnvReader { null }, ProcessDispatchers().io(), LogSink {})
        val services = PeerServices(helpers)
        val parts = PeerParts(store, registry, null, PeerServiceSource { services }, LogSink {})
        val rows = TailnetPeerRows(parts, ShareTailnetSends(parts))
        val manage = PeerManagementRoutes(parts, PeerSendRate(), PeerLimits(store), rows)
        application { routing { delete("/api/peers/{name}") { manage.revoke(call) } } }
    }

    /** A registered peer whose helper died and left its helper.json; what that file says. */
    private suspend fun deadHelper(): HelperFile {
        store.register(PeerRequest(PEER, dir.toString(), listOf("*")), emptySet())
        val child = ProcessBuilder("/bin/sh", "-c", "read _").start()
        val self = HelperFiles().of(child.pid(), now = 1L)
        child.destroyForcibly().waitFor()
        val socket = dir.resolve("${self.pid}.sock").toString()
        val helper = HelperFile(self.pid, self.procStart, socket, self.startedAt, version = "older")
        Files.createDirectories(files.dir)
        HelperFiles().write(files, helper)
        return helper
    }

    @Test
    fun `a helper that holds the lock keeps helper json`() = testApplication {
        val helper = deadHelper()
        serve()
        val next = checkNotNull(files.tryLock())

        val revoked = client.delete("/api/peers/$PEER")
        val left = HelperFiles().read(files)
        next.release()

        assertEquals(HttpStatusCode.OK, revoked.status, revoked.bodyAsText())
        assertEquals(helper, left, "helper.json was deleted under the helper that holds its lock")
    }

    @Test
    fun `a dead helper's own helper json goes with the peer`() = testApplication {
        deadHelper()
        serve()

        val revoked = client.delete("/api/peers/$PEER")

        assertEquals(HttpStatusCode.OK, revoked.status, revoked.bodyAsText())
        assertFalse(Files.exists(files.helperJson))
    }
}
