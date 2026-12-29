// What a local ACP harness's session tells the daemon, and what `/login` in it says, over the daemon's own routes.
package splice.setup.acp

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.config.UserHome
import splice.core.util.EnvReader
import splice.core.util.LogSink
import splice.oauth.BrowserOpener
import splice.provider.antigravity.hooks.AcpSessionHooks
import splice.storage.config.MgmtKey
import splice.storage.config.StatePaths
import java.net.InetSocketAddress
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList

class AcpHooksDaemonTest(@param:TempDir private val home: Path) {
    private val started = CopyOnWriteArrayList<String>()

    @Test
    fun `login says the page opened, never that the browser signed in, and hands over the page when none opened`() {
        // the browser took the page and may close it before the one-use code is spent
        val opened = login { true }
        assertTrue("Opened Splice Console's Accounts page" in opened, opened)
        assertFalse("signed in" in opened, opened)
        val unopened = login { false }
        assertTrue("did not open" in unopened && "file:" in unopened, unopened)
    }

    @Test
    fun `a session names its provider only where splice has one for the harness`() {
        for (provider in listOf("antigravity", null)) {
            withHooks(provider, { true }) { it.sessionStart?.started("s-1", "/work/repo") }
            val sent = Json.parseToJsonElement(started.single()).jsonObject
            assertEquals(provider?.let { "\"$it\"" }, sent["provider"]?.toString())
            started.clear()
        }
    }

    private fun login(browser: BrowserOpener): String = withHooks(null, browser) { it.login.open() }

    /** [block] with the hooks of a session whose daemon answers here; every post it makes has arrived on return. */
    private fun <T> withHooks(provider: String?, browser: BrowserOpener, block: (AcpSessionHooks) -> T): T {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            val body = exchange.requestBody.readBytes().decodeToString()
            if (exchange.requestURI.path == "/hooks/resume/door") started += body
            val answer = """{"code":"one-use"}""".toByteArray()
            exchange.sendResponseHeaders(200, answer.size.toLong())
            exchange.responseBody.use { it.write(answer) }
        }
        server.start()
        try {
            val state = home.resolve("state")
            val vars = mapOf(
                "HOME" to home.toString(),
                "SPLICE_STATE_DIR" to state.toString(),
                "SPLICE_CONTROL_PORT" to server.address.port.toString(),
            )
            val env = EnvReader(vars::get)
            val _ = MgmtKey(StatePaths(baseOverride = state, envReader = env)).get()
            return UserHome.within(home) {
                runBlocking { block(DesktopAcpHooks(env, this, LogSink {}, provider, browser).build()) }
            }
        } finally {
            server.stop(0)
        }
    }
}
