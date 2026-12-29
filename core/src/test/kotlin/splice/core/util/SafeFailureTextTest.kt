// DR-65 redo (codex probe, 2026-08-31): the sanitizer itself. render() must never execute a
// virtual method on a non-allowlisted throwable — toString() is overridable, and a colon-free
// override used to ride the class-name prefix trick into diagnostics verbatim. Non-allowlisted
// failures render as a FIXED literal; filesystem and network failures keep the JDK's name and words.
package splice.core.util

import kotlinx.serialization.SerializationException
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.EOFException
import java.io.InterruptedIOException
import java.net.BindException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.PortUnreachableException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.nio.file.AccessDeniedException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.DirectoryNotEmptyException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.FileSystemException
import java.nio.file.FileSystemLoopException
import java.nio.file.NoSuchFileException
import java.nio.file.NotDirectoryException
import java.nio.file.NotLinkException

private const val WITHHELD = "failure (message withheld: it may quote file bytes)"

class SafeFailureTextTest {

    @Test
    fun `an overridden toString never reaches diagnostics - DR-65`() {
        val hostile = mapOf(
            object : RuntimeException("boom") {
                override fun toString(): String = used()
            } to WITHHELD,
            object : NoSuchFileException("/state/auth.json") {
                override fun toString(): String = used()
            } to "java.nio.file.NoSuchFileException: /state/auth.json",
            object : ConnectException("Connection refused") {
                override fun toString(): String = used()
            } to "java.net.ConnectException: Connection refused",
            object : EOFException("SECRET tok_9f8e7d") {
                override fun toString(): String = used()
            } to "java.io.EOFException",
        )
        for ((failure, rendered) in hostile) assertEquals(rendered, SafeFailureText.render(failure))
    }

    private fun used(): Nothing = throw AssertionError("render called an overridable toString()")

    @Test
    fun `a parser message quoting file bytes is withheld - DR-65`() {
        val parse = SerializationException(
            """Unexpected JSON token at offset 17 — JSON input: {"access_token":"tok_LIVE_9x"}""",
        )
        assertEquals(WITHHELD, SafeFailureText.render(parse))
        assertEquals("java.io.EOFException", SafeFailureText.render(EOFException("""ended in "tok_LIVE_9x"""")))
        val url = "Connect timeout has expired [url=https://api.example/v1?key=tok_LIVE_9x, connect_timeout=5000 ms]"
        assertEquals("java.net.ConnectException", SafeFailureText.render(ConnectException(url)))
        assertEquals("java.net.SocketTimeoutException", SafeFailureText.render(SocketTimeoutException(url)))
        // The JDK's own failures read exactly as they print themselves.
        val genuine = listOf(
            NoSuchFileException("/state/auth.json"),
            AccessDeniedException("/state/auth.json"),
            FileAlreadyExistsException("/state/auth.json"),
            DirectoryNotEmptyException("/state"),
            NotDirectoryException("/state"),
            AtomicMoveNotSupportedException("/state/a", "/other/a", "Invalid cross-device link"),
            FileSystemLoopException("/state/loop"),
            NotLinkException("/state/link"),
            FileSystemException("/state/a=b", null, "Read-only file system"),
            ConnectException("Connection refused"),
            ConnectException(),
            NoRouteToHostException("No route to host"),
            BindException("Can't assign requested address"),
            PortUnreachableException("Connexion refusée"),
            SocketException("Connection reset"),
            UnknownHostException("api.example: Name or service not known"),
            SocketTimeoutException("Read timed out"),
            InterruptedIOException("timeout"),
            EOFException(),
        )
        for (failure in genuine) assertEquals(failure.toString(), SafeFailureText.render(failure))
    }

    @Test
    fun `a throw site names the splice source line and never the message`() {
        val thrown = checkNotNull(runCatching { check(false) { "PRIVATE_SCRIPT_BYTES" } }.exceptionOrNull())
        val site = SafeFailureText.site(thrown)
        assertTrue(site.matches(Regex(" at SafeFailureTextTest\\.kt:\\d+")), site)
        assertFalse(site.contains("PRIVATE_SCRIPT_BYTES"), site)
        val stackless = IllegalStateException("PRIVATE_SCRIPT_BYTES").apply { stackTrace = emptyArray() }
        assertEquals("", SafeFailureText.site(stackless))
    }
}
