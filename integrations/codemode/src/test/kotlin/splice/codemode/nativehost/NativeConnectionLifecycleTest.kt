// How a script, its session and its host end on purpose: whoever still reads the script gets an answer, and the
// operator's log keeps the word "lost" for a session or host that Splice did not close itself. Driven through the
// bundled host.
package splice.codemode.nativehost

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import splice.codemode.host.PoolLimits
import splice.codemode.nativeProcessTest
import splice.codemode.nativehost.grpc.NativeGrpcFrames
import splice.core.util.Cancellables
import splice.core.util.JsonScalars
import splice.core.util.LogSink
import splice.upstream.LifecycleScope
import splice.upstream.codemode.CodeModeStep
import splice.upstream.codemode.NativeCodeModeOptions
import splice.upstream.failure.CODE_MODE_SESSION_CLOSED_ERROR
import splice.upstream.failure.CodeModeToolException
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList

private const val SESSION: String = "session"
private const val HEAP_MB: Int = 16
private const val READ_MS: Long = 10_000

// why: long enough for the reader to have failed had the stop ended it; the reader itself never waits for this.
private const val STILL_READING_MS: Long = 250

class NativeConnectionLifecycleTest {
    private val lines = CopyOnWriteArrayList<String>()

    @Test
    fun `stopping a script leaves its reader to receive the host's answer`() = connected { host ->
        open(host)
        val started = host.operation(
            NativeRequests.execute(SESSION, "await new Promise(() => {});", emptyList(), NativeCodeModeOptions()),
            execute = true,
        )
        val wire = checkNotNull(JsonScalars.str(NativeFrames.value(started.response.await()), "cellId"))
        // The test answers this observation itself, so the stop always ends before the reader hears from the host.
        val reading = host.prepare(execute = true)
        val cell = cell(this, host, wire, reading)
        val reader = async(start = CoroutineStart.UNDISPATCHED) { cell.observe(READ_MS) }

        assertTrue((cell.terminate() as CodeModeStep.Completed).terminated)

        assertNull(withTimeoutOrNull(STILL_READING_MS) { reader.join() }, "the stop ended the reader")
        val terminated = buildJsonObject {
            put(
                "Terminated",
                buildJsonObject {
                    put("cell_id", wire)
                    put("content_items", buildJsonArray {})
                },
            )
        }
        host.receive(NativeGrpcFrames.response(reading.id, terminated, initial = true))
        assertTrue((reader.await() as CodeModeStep.Completed).terminated)
    }

    @Test
    fun `closing a script tells its reader the session closed`() = connected { host ->
        open(host)
        val cell = cell(this, host, "1", host.prepare(execute = true))
        val reader = async(start = CoroutineStart.UNDISPATCHED) {
            Cancellables.runCatchingBestEffort { cell.observe(READ_MS) }
        }

        cell.close()

        assertClosed(reader.await())
    }

    @Test
    fun `a script that attaches after its session closed is told so`() = connected { host ->
        open(host)
        shutdown(host)

        val late = cell(this, host, "1", host.prepare(execute = true))

        assertClosed(Cancellables.runCatchingBestEffort { late.observe(READ_MS) })
    }

    @Test
    fun `a session and a host closed on purpose are not reported as lost`() = connected { host ->
        open(host)
        shutdown(host)
        assertFalse(host.hasSession(SESSION))

        host.close()
        host.fail(IOException("a frame that arrived after the close"))
        host.sessionLost(SESSION, IOException("a tool call that arrived during the close"))

        assertEquals(emptyList<String>(), lines.toList())
    }

    @Test
    fun `a host that ends by itself is reported as lost once`() = connected { host ->
        host.fail(IOException("the host went away"))
        host.fail(IOException("and its streams ended after it"))

        assertTrue("native session lost connection=${host.generation}" in lines.single())
    }

    private fun connected(test: suspend CoroutineScope.(NativeConnection) -> Unit): Unit = nativeProcessTest {
        NativeHostArtifact().use { artifact ->
            val process = NativeHostLaunch.command(artifact.resolve()).start()
            val scope = LifecycleScope(Dispatchers.IO)
            val host = NativeConnection(
                process,
                scope,
                Dispatchers.IO,
                NativeConnectionClosed {},
                diagnostics = NativeSessionDiagnostics(LogSink(lines::add)),
            )
            try {
                host.handshake()
                coroutineScope { test(host) }
            } finally {
                host.close()
                scope.cancel()
                process.waitFor()
            }
        }
    }

    private suspend fun cell(
        scope: CoroutineScope,
        host: NativeConnection,
        wire: String,
        initial: NativeOperation,
    ): NativeCell {
        val lease = NativeCellAdmission(PoolLimits(), HEAP_MB).reserve()
        return NativeCell(wire, SESSION, host, scope, initial, NativeCallbacks(host, scope, emptyList()), lease)
    }

    private suspend fun open(host: NativeConnection) {
        NativeFrames.value(host.operation(NativeRequests.open(SESSION, HEAP_MB * 1_024L * 1_024)).response.await())
    }

    private suspend fun shutdown(host: NativeConnection) {
        NativeFrames.value(host.operation(NativeRequests.session("session/shutdown", SESSION)).response.await())
    }

    private fun assertClosed(step: Result<CodeModeStep>) {
        val failure = step.exceptionOrNull()
        assertTrue(failure is CodeModeToolException, "$failure")
        assertEquals(CODE_MODE_SESSION_CLOSED_ERROR, failure?.message)
    }
}
