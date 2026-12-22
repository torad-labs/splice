// NEW: starts the candidate daemon for the install canary in its scratch directory, with a clean environment, waits
// for its own /health to become ready, and stops it on every exit path.
package splice.app.cli

import splice.core.GATEWAY_VERSION
import splice.core.terminal.TerminalOutput
import splice.core.util.Cancellables
import splice.core.util.EnvReader
import splice.core.util.HandledFailures
import splice.core.util.SafeFailureText
import splice.daemonclient.DaemonProbe
import splice.daemonclient.HealthView
import splice.storage.process.ProcessContext
import splice.storage.process.ProcessRunner
import splice.storage.process.SpawnRequest
import java.io.IOException
import java.util.concurrent.TimeUnit

// why: poll the isolated daemon every 150 ms while waiting for health.
private const val CANARY_POLL_MS = 150L

// why: wait up to 5 seconds for the canary child to stop cleanly.
private const val STOP_WAIT_SECONDS = 5L

// why: a child asked for its class archive writes it as it exits, 0.6 s when idle and 3.6 s under load 27.
private const val ARCHIVE_WAIT_SECONDS = 60L
private const val DEFAULT_PATH = "/usr/bin:/bin"

// why: cap a reported failure line at 240 characters.
private const val FAILURE_TEXT_CHARS = 240

internal class CanaryRunner(
    private val env: EnvReader,
    private val said: TerminalOutput,
    private val timeoutMs: Long,
    private val archive: BootArchive? = null,
) {
    private val log = CanaryBootLog(said)

    /** Runs [command] in [scratch] and returns 0 only when the child's /health answers ok for its pid and version. */
    fun run(command: List<String>, scratch: CanaryScratch): Int {
        val process = start(command, scratch) ?: return 1
        return try {
            closeInput(process)
            awaitAndReport(process, scratch)
        } finally {
            stop(process, scratch)
        }
    }

    private fun childEnvironment(scratch: CanaryScratch): Map<String, String> {
        val childEnv = LinkedHashMap<String, String>()
        childEnv["PATH"] = env("PATH")?.takeIf { it.isNotBlank() } ?: DEFAULT_PATH
        listOf("LANG", "LC_ALL", "LC_CTYPE", "TZ").forEach { name ->
            env(name)?.takeIf { it.isNotBlank() }?.let { childEnv[name] = it }
        }
        childEnv["HOME"] = scratch.home.toString()
        childEnv["TMPDIR"] = scratch.tmp.toString()
        childEnv["XDG_CONFIG_HOME"] = scratch.configDir.toString()
        childEnv["XDG_STATE_HOME"] = scratch.root.resolve("xdg-state").toString()
        childEnv["XDG_DATA_HOME"] = scratch.root.resolve("xdg-data").toString()
        childEnv["XDG_CACHE_HOME"] = scratch.root.resolve("xdg-cache").toString()
        childEnv["SPLICE_CONFIG"] = scratch.config.toString()
        childEnv["SPLICE_STATE_DIR"] = scratch.stateDir.toString()
        childEnv["CLAUDEX_STATE_DIR"] = scratch.stateDir.toString()
        childEnv["SPLICE_CONTROL_PORT"] = scratch.port.toString()
        childEnv["SPLICE_HANDOVER"] = "off"
        childEnv["NO_COLOR"] = "1"
        return childEnv
    }

    private fun start(command: List<String>, scratch: CanaryScratch): Process? = try {
        ProcessRunner().spawn(
            SpawnRequest(
                command,
                ProcessContext(scratch.root, childEnvironment(scratch), inherit = false),
                output = ProcessBuilder.Redirect.to(scratch.log.toFile()),
                error = null,
            ),
        )
    } catch (failure: IOException) {
        HandledFailures.record("cli.boot_canary.start", failure)
        said.line(
            "splice: could not start the candidate daemon for the isolated boot check: " +
                SafeFailureText.render(failure),
        )
        null
    }

    private fun closeInput(process: Process) {
        Cancellables.runCatchingBestEffort { process.outputStream.close() }
            .onFailure { HandledFailures.record("cli.boot_canary.close_input", it) }
    }

    private fun awaitAndReport(process: Process, scratch: CanaryScratch): Int {
        val awaited = await(process, scratch.port)
        if (awaited.healthy) return 0
        if (awaited.exit != null) {
            said.line(
                "splice: the candidate jar failed its isolated boot check: the test daemon exited with " +
                    "status ${awaited.exit} before becoming healthy",
            )
        } else {
            said.line("splice: the candidate jar failed its isolated boot check: ${unready(awaited, scratch.port)}")
            sayHealthFailures(awaited.view)
        }
        log.say(scratch.log)
        return 1
    }

    private fun await(process: Process, port: Int): AwaitResult {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        var last: HealthView? = null
        while (true) {
            val view = DaemonProbe.healthView(port)
            if (view != null) last = view
            val result = settled(process, view, last, deadline)
            if (result != null) return result
            if (!pause()) return AwaitResult(view = last, note = "interrupted")
        }
    }

    private fun settled(
        process: Process,
        view: HealthView?,
        last: HealthView?,
        deadline: Long,
    ): AwaitResult? = when {
        !process.isAlive -> AwaitResult(exit = process.exitValue(), view = last)
        view != null && healthy(view, process.pid()) -> AwaitResult(healthy = true, view = view)
        System.nanoTime() >= deadline -> AwaitResult(view = last)
        else -> null
    }

    private fun healthy(view: HealthView, pid: Long): Boolean =
        view.process.pid == pid && view.version == GATEWAY_VERSION && view.ok == true

    private fun pause(): Boolean = try {
        Thread.sleep(CANARY_POLL_MS)
        true
    } catch (failure: InterruptedException) {
        HandledFailures.record("cli.boot_canary.wait", failure)
        false
    }

    private fun unready(awaited: AwaitResult, port: Int): String {
        awaited.note?.let { return "the boot check was $it before /health became ready" }
        val view = awaited.view ?: return "the test daemon did not answer /health on 127.0.0.1:$port within " +
            "${timeoutMs / 1000L}s"
        val heads = view.heads
        return "health on 127.0.0.1:$port was not ready within ${timeoutMs / 1000L}s " +
            "(ready heads ${heads.ready ?: "?"}/${heads.total ?: "?"}, failed heads ${heads.failed ?: "?"})"
    }

    private fun sayHealthFailures(view: HealthView?) {
        if (view == null) return
        view.heads.failedReasons.forEach { (key, reason) ->
            said.line("splice:   head $key failed: ${reason.replace(Regex("\\s+"), " ").take(FAILURE_TEXT_CHARS)}")
        }
        if (view.turnPathStalled.isNotEmpty()) {
            said.line("splice:   stalled heads: ${view.turnPathStalled.joinToString()}")
        }
    }

    private fun stop(process: Process, scratch: CanaryScratch) {
        if (!process.isAlive) return
        process.destroy()
        val exited = try {
            process.waitFor(if (archive == null) STOP_WAIT_SECONDS else ARCHIVE_WAIT_SECONDS, TimeUnit.SECONDS)
        } catch (failure: InterruptedException) {
            HandledFailures.record("cli.boot_canary.stop_wait", failure)
            false
        }
        if (!exited || process.isAlive) {
            process.toHandle().descendants().forEach { it.destroyForcibly() }
            process.destroyForcibly()
            waitQuietly(process)
        } else {
            archive?.keep(scratch.archive)
        }
    }

    private fun waitQuietly(process: Process) {
        try {
            process.waitFor(STOP_WAIT_SECONDS, TimeUnit.SECONDS)
        } catch (failure: InterruptedException) {
            HandledFailures.record("cli.boot_canary.stop_wait", failure)
        }
    }

    private data class AwaitResult(
        val healthy: Boolean = false,
        val exit: Int? = null,
        val view: HealthView? = null,
        val note: String? = null,
    )
}
