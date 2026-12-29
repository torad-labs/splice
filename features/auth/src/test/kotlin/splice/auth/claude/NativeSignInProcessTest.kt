// A Claude sign-in runs Claude Code as a child process, here a shell script. Whatever the child leaves behind, the
// sign-in ends when the child does, and closing it leaves nothing running.
package splice.auth.claude

import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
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

    @Test
    fun `a sign-in has finished while a helper Claude Code started still holds its output`() = runBlocking {
        signIn("sleep 60 & echo $! > '$pidFile'\nexit 0").use { child ->
            assertTrue(child.await { })
            assertTrue(requireNotNull(left()).isAlive, "the sign-in ended before the helper did")
        }
    }

    @Test
    fun `closing a sign-in stops Claude Code even when its scratch folder cannot be removed`() = runBlocking {
        val script = """
            scratch=${'$'}(dirname "${'$'}BROWSER")
            echo "${'$'}scratch" > '$scratchFile'
            touch "${'$'}scratch/unexpected"
            echo ${'$'}${'$'} > '$pidFile'
            exec sleep 60
        """.trimIndent()
        val child = signIn(script)
        withTimeout(PROMPT_MS) { while (left() == null) delay(POLL_MS) }

        val _ = assertThrows(DirectoryNotEmptyException::class.java) { child.close() }

        assertFalse(left()?.isAlive == true, "Claude Code outlived its sign-in")
    }
}
