// A capture head fails closed when the daemon's hook exec reports a noexec mount, so a pasted credential
// can never reach the model through a capture hook that cannot run.
package splice.app.daemon

import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import splice.client.ClaudePolicy
import splice.client.MaterializeSignIn
import splice.client.MaterializeSpec
import splice.client.login.HookExec
import splice.client.login.TokenCaptureSpec
import splice.client.resume.ResumeHookTarget
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path

class DaemonMaterializerTest {

    private val capture = TokenCaptureSpec(
        envVar = "OPENROUTER_API_KEY",
        tokenPattern = "sk-or-[A-Za-z0-9_-]{20,}",
        providerLabel = "OpenRouter",
    )

    private fun captureSpec(configDir: Path) = MaterializeSpec(
        configDir = configDir,
        policy = ClaudePolicy(emptySet(), emptySet()),
        statuslineCommand = "",
        signIn = MaterializeSignIn(
            loginCommand = "openrouter login",
            tokenCapture = capture,
        ),
    )

    @Test
    fun `a capture head fails closed when the wired exec reports noexec`(@TempDir tmp: Path) {
        val failing = HookExec { _, _ -> IOException("Cannot run program: error=13, Permission denied") }

        val refused = assertThrows<IOException> {
            materializer(tmp, failing).materialize(captureSpec(tmp.resolve(".claude-head")))
        }

        val why = refused.message.orEmpty()
        assertTrue("cannot execute a staged hook" in why, "it is refused for the hook, not for its setup: $why")
    }

    @Test
    fun `the same head is written where the wired exec can run its hooks`(@TempDir tmp: Path) {
        val head = tmp.resolve(".claude-head")

        materializer(tmp, HookExec { _, _ -> null }).materialize(captureSpec(head))

        val settings = Files.readString(head.resolve("settings.json"))
        assertTrue("UserPromptSubmit" in settings, "the hook that catches a pasted credential is registered: $settings")
    }

    private fun materializer(tmp: Path, exec: HookExec) = DaemonMaterializer.build(
        tmp,
        rewrite = null,
        hookExec = exec,
        resumeHook = ResumeHookTarget(3096) { tmp.resolve("turn-auth-header") },
    )
}
