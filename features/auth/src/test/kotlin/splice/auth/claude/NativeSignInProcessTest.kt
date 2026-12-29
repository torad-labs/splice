// A Claude sign-in runs Claude Code as a child process, here a shell script. Whatever the child leaves behind, the
// sign-in ends when the child does, and closing it leaves nothing running. Each sign-in runs behind an HTTP
// route, as the console's does.
package splice.auth.claude

import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.client.wrap.ClaudeToRun
import splice.client.wrap.WrapStateRead
import splice.upstream.codemode.ProcessDispatchers
import java.nio.file.DirectoryNotEmptyException
import java.nio.file.Files
import java.nio.file.Path

private const val POLL_MS = 10L
private const val PROMPT_MS = 20_000L

class NativeSignInProcessTest {
    @TempDir
    lateinit var dir: Path

    private val pidFile: Path get() = dir.resolve("left.pid")
    private val scratchFile: Path get() = dir.resolve("scratch")

    /** The process the script named in [pidFile], once it has. */
    private fun left(): ProcessHandle? = pidFile.takeIf { Files.exists(it) }
        ?.let { Files.readString(it).trim().toLongOrNull() }
        ?.let { ProcessHandle.of(it).orElse(null) }

    private fun signIn(script: String): NativeClaudeAuthRun {
        val claude = dir.resolve("claude")
        Files.writeString(claude, "#!/bin/sh\n$script\n")
        assertTrue(claude.toFile().setExecutable(true))
        val wrap = WrapStateRead { ClaudeToRun.Wrapped(claude.toString()) }
        val auth = NativeClaudeAuth(wrap, emptyMap(), ProcessDispatchers().io())
        return (auth.begin(dir.resolve("pending")) as NativeSignIn.Running).run
    }

    @AfterEach
    fun stopLeft() {
        left()?.destroyForcibly()
        if (Files.exists(scratchFile)) {
            val scratch = Path.of(Files.readString(scratchFile).trim())
            assertTrue(scratch.toFile().deleteRecursively(), "$scratch")
        }
    }

    /** Serves [child]: `/finished` answers once it has, with whether it signed in, and `/closed` once it is closed,
     *  with what the close failed on. */
    private fun ApplicationTestBuilder.serve(child: NativeClaudeAuthRun) = application {
        routing {
            get("/finished") { call.respondText("${child.await { }}") }
            get("/closed") {
                val failed = try {
                    child.close()
                    "nothing"
                } catch (left: DirectoryNotEmptyException) {
                    "the folder ${left.file} is not empty"
                }
                call.respondText(failed)
            }
        }
    }

    @Test
    fun `a sign-in has finished while a helper Claude Code started still holds its output`() = testApplication {
        serve(signIn("sleep 60 & echo $! > '$pidFile'\nexit 0"))

        assertEquals("true", client.get("/finished").bodyAsText())

        assertTrue(requireNotNull(left()).isAlive, "the sign-in ended before the helper did")
        assertEquals("nothing", client.get("/closed").bodyAsText())
    }

    @Test
    fun `closing a sign-in stops Claude Code even when its scratch folder cannot be removed`() = testApplication {
        val script = """
            scratch=${'$'}(dirname "${'$'}BROWSER")
            echo "${'$'}scratch" > '$scratchFile'
            touch "${'$'}scratch/unexpected"
            echo ${'$'}${'$'} > '$pidFile'
            exec sleep 60
        """.trimIndent()
        serve(signIn(script))
        withTimeout(PROMPT_MS) { while (left() == null) delay(POLL_MS) }

        val closed = client.get("/closed").bodyAsText()

        assertEquals("the folder ${Files.readString(scratchFile).trim()} is not empty", closed)
        assertFalse(left()?.isAlive == true, "Claude Code outlived its sign-in")
    }
}
