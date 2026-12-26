// NEW: the ProcessBuilder half of the exec-probe (V4-103) — the one child-process step :core may not
// own, implemented here so HookScriptFiles.probeExecutability stays framework- and process-free.
package splice.app.launch

import splice.client.login.HookExec
import splice.storage.process.ProcessRequest
import splice.storage.process.ProcessRunner
import splice.storage.process.ProcessStdout
import java.io.IOException
import java.util.concurrent.TimeUnit

internal object HookProcessExec {
    /** The real [HookExec]: spawn the probe script and wait, bounded — null on a clean exit, or the
     *  failure naming why not (timeout, non-zero exit). Mirrors the DR-8 noexec contract. */
    internal val exec: HookExec = HookExec { script, timeoutSeconds ->
        val request = ProcessRequest(
            listOf(script.toString()),
            TimeUnit.SECONDS.toMillis(timeoutSeconds.toLong()),
            stdout = ProcessStdout.DISCARD,
            killProcessTree = true,
        )
        val result = ProcessRunner().run(request).exitOrThrow()
        when {
            result == null -> IOException("exec probe timed out after ${timeoutSeconds}s")
            result.code != 0 -> IOException("exec probe exited ${result.code}")
            else -> null
        }
    }
}
