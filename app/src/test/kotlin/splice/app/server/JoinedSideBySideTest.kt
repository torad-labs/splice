// A machine joined to two gateways asks both at once, so `splice status` away from them waits as long as for one. The
// two stand-in gateways here answer only once both were asked: asked in turn, the first would refuse.
package splice.app.server

import com.sun.net.httpserver.HttpServer
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.net.InetSocketAddress
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

private const val DEVICE_KEY = "spk_team0001_abcdefghijklmnopqrstuvwxyzABCDEF0123"
private const val OTHER_ASKED_SECONDS = 8L
private const val PROFILE =
    """{"key":{"person":"ola@example.com","prefix":"spk_team0001","expires_at":null},"commands":[],""" +
        """"signin":null,"telemetry":null,"client":{"minimum":null}}"""

class JoinedSideBySideTest {
    /** Opened once both gateways were asked; a join asks one alone, before this is set. */
    @Volatile private var both: CountDownLatch? = null
    private val desk = gateway()
    private val attic = gateway()

    @AfterEach
    fun tearDown() = listOf(desk, attic).forEach { it.stop(0) }

    @Test
    fun `status asks every joined gateway at once`(@TempDir home: Path) {
        val laptop = Laptop(home)
        mapOf("desk" to desk, "attic" to attic).forEach { (name, gateway) ->
            val joined = laptop.join(DEVICE_KEY, url(gateway), "--key-stdin", "--as", name)
            assertEquals(0, joined.exit, joined.said)
        }
        both = CountDownLatch(2)
        val said = laptop.status()
        assertTrue("${url(desk)} accepts this machine's key" in said, said)
        assertTrue("${url(attic)} accepts this machine's key" in said, said)
    }

    private fun url(gateway: HttpServer): String = "http://127.0.0.1:${gateway.address.port}"

    private fun gateway(): HttpServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        createContext("/server/profile") { exchange ->
            val together = both?.let {
                it.countDown()
                it.await(OTHER_ASKED_SECONDS, TimeUnit.SECONDS)
            } ?: true
            val bytes = (if (together) PROFILE else "{}").toByteArray()
            exchange.sendResponseHeaders(if (together) 200 else 503, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        start()
    }
}
