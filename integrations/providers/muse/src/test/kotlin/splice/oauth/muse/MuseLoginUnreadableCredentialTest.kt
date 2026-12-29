// Goal: when the login file cannot be read right after a Muse sign-in, the terminal says what is wrong with it. It says
// "missing" only where the file is gone, and it never prints the file's contents. These run the real device login over
// HTTP against a local stand-in for Meta, and break the file in the moment between the sign-in and its key mint.
package splice.oauth.muse

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.terminal.TerminalOutput
import splice.oauth.BrowserOpener
import splice.oauth.DeviceLoginFinalizer
import splice.oauth.DeviceLoginFlow
import splice.upstream.Waiter
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions

private const val MISSING = "splice: muse key mint skipped: credential missing after login"

class MuseLoginUnreadableCredentialTest {

    @Test
    fun `a login file replaced by something that is no object is named as that, without its contents`(
        @TempDir tmp: Path,
    ) {
        val printed = signIn(tmp.resolve("muse.json")) { Files.writeString(it, """["private-value"]""") }

        assertTrue("muse key mint skipped: the login file is not a JSON object" in printed, printed)
        assertFalse(MISSING in printed, printed)
        assertFalse("private-value" in printed, printed)
    }

    @Test
    fun `a login file nobody may read is named as unreadable`(@TempDir tmp: Path) {
        val printed = signIn(tmp.resolve("muse.json")) {
            Files.setPosixFilePermissions(it, PosixFilePermissions.fromString("---------"))
        }

        assertTrue("muse key mint skipped: the login file could not be read" in printed, printed)
        assertTrue("AccessDenied" in printed, printed)
        assertFalse(MISSING in printed, printed)
    }

    @Test
    fun `a login file that is gone is named as missing`(@TempDir tmp: Path) {
        val printed = signIn(tmp.resolve("muse.json")) { Files.delete(it) }

        assertTrue(MISSING in printed, printed)
    }

    /** Signs in to [authPath] with [breaks] done to the file once it is written, and answers what the person saw. */
    private fun signIn(authPath: Path, breaks: (Path) -> Unit): String {
        val printed = StringBuilder()
        val output = TerminalOutput { printed.appendLine(it) }
        val meta = meta()
        val base = "http://127.0.0.1:${meta.address.port}"
        val real = LoginMuse(output) { _, _ -> error("a file that cannot be read has no token to mint with") }
            .spec("claude-muse", authPath)
        val spec = real.copy(
            deviceAuth = real.deviceAuth.copy(url = "$base/device"),
            tokenEndpoint = real.tokenEndpoint.copy(url = "$base/token"),
            afterPersist = DeviceLoginFinalizer { path, account ->
                breaks(path)
                real.afterPersist(path, account)
            },
        )
        try {
            assertTrue(
                runBlocking { DeviceLoginFlow(output, BrowserOpener { true }).run(spec, Waiter {}) },
                "the sign-in stands whatever its mint does: $printed",
            )
        } finally {
            meta.stop(0)
        }
        return printed.toString()
    }

    private fun meta(): HttpServer {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val answers = mapOf(
            "/device" to """{"user_code":"ABCD-1234","device_code":"dev-code","verification_uri":"http://127.0.0.1/",
                "verification_uri_complete":"","expires_in":30,"interval":1}""",
            "/token" to """{"access_token":"account-token"}""",
        )
        answers.forEach { (path, answer) ->
            server.createContext(path) { exchange ->
                val body = answer.toByteArray()
                exchange.sendResponseHeaders(200, body.size.toLong())
                exchange.responseBody.use { it.write(body) }
            }
        }
        server.start()
        return server
    }
}
