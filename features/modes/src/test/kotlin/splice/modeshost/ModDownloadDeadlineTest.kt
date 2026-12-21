package splice.modeshost

import com.sun.net.httpserver.HttpServer
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.net.InetSocketAddress
import java.net.URI
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class ModDownloadDeadlineTest {
    @Test
    fun `a server dripping bytes cannot keep a mod download alive past its deadline`() {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val drip = Executors.newSingleThreadScheduledExecutor()
        server.createContext("/slow.jar") { exchange ->
            exchange.sendResponseHeaders(200, 0)
            drip.scheduleAtFixedRate(
                {
                    exchange.responseBody.write(0)
                    exchange.responseBody.flush()
                },
                0,
                50,
                TimeUnit.MILLISECONDS,
            )
        }
        server.start()
        try {
            val url = URI("http://127.0.0.1:${server.address.port}/slow.jar")
            val error = assertThrows<ModFileFailure> { ModDownload.read(url, deadlineMs = 2_000) }
            assertEquals("download exceeded its deadline", error.reason)
        } finally {
            drip.shutdownNow()
            server.stop(0)
        }
    }
}
