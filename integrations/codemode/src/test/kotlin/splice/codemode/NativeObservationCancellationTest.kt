package splice.codemode

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import splice.upstream.codemode.CodeModeStep
import splice.upstream.codemode.NativeCodeModeNotification
import splice.upstream.codemode.NativeCodeModeNotificationDelivery
import splice.upstream.codemode.NativeCodeModeNotifications
import splice.upstream.codemode.NativeCodeModeOptions
import kotlin.coroutines.CoroutineContext

class NativeObservationCancellationTest {
    @Test
    fun `a shorter reader can yield a cancelled long wait and keep the script's next explicit yield`() =
        nativeProcessTest {
            val io = WaitReplyGate()
            NativeCodeModeRuntime(ioDispatcher = io, spawn = WorkerSpawn(ProcessBuilder::start)).use { runtime ->
                val cell = runtime.startNativeSession(
                    "short-reader",
                    "text(await tools.Read({})); yield_control(); text('after-yield');",
                    setOf("Read"),
                    emptyMap(),
                    NativeCodeModeOptions(),
                )
                val release = cell.pauseAtRead("")
                val reader = async(io, start = CoroutineStart.UNDISPATCHED) { cell.observe(OBSERVER_WAIT_MS) }
                reader.cancelAndJoin()
                // The Read is still blocked. The old wait would outlast the entire test.
                val short = cell.observe(1L) as CodeModeStep.Yielded
                assertEquals(cell.cellId, short.cellId)
                assertEquals("", short.output)
                // Dispatch the actual Wait before releasing Read. Cancel its reader with the script's
                // explicit yield in flight, so the next reader must still see it separately from completion.
                val next = io.immediately {
                    async(io, start = CoroutineStart.UNDISPATCHED) { cell.observe(OBSERVER_WAIT_MS) }
                }
                cell.submitResults(listOf(release))
                io.cancelAfterReply(next)
                val explicit = cell.observe(OBSERVER_WAIT_MS) as CodeModeStep.Yielded
                assertEquals("resume", explicit.output)
                assertEquals("after-yield", (cell.advance() as CodeModeStep.Completed).output)
            }
        }

    @Test
    fun `cancelling a reader after the native host answered keeps the only copy of the result`() = nativeProcessTest {
        val io = WaitReplyGate()
        NativeCodeModeRuntime(ioDispatcher = io, spawn = WorkerSpawn(ProcessBuilder::start)).use { runtime ->
            val notice = CompletableDeferred<NativeCodeModeNotification>()
            val cell = runtime.startNativeSession(
                "reply-in-flight",
                "await tools.Read({}); notify('done'); store('receipt','committed'); text('finished');",
                setOf("Read"),
                emptyMap(),
                NativeCodeModeOptions(
                    toolCallId = "owner",
                    notifications = NativeCodeModeNotifications {
                        notice.complete(it)
                        NativeCodeModeNotificationDelivery.Delivered
                    },
                ),
            )
            val release = cell.pauseAtRead("")
            val reader = io.immediately {
                async(io, start = CoroutineStart.UNDISPATCHED) { cell.observe(OBSERVER_WAIT_MS) }
            }
            cell.submitResults(listOf(release))
            io.cancelAfterReply(reader)
            assertTrue(reader.isCancelled)
            assertEquals(NativeCodeModeNotification("reply-in-flight", cell.cellId, "owner", "done"), notice.await())
            val done = cell.observe(OBSERVER_WAIT_MS) as CodeModeStep.Completed
            assertEquals("finished", done.output, done.error)
            val stored = runtime.startSession("reply-in-flight", "text(load('receipt'));", emptySet()).advance()
            assertEquals("committed", (stored as CodeModeStep.Completed).output)
        }
    }
}

// Run Wait registration and reader cancellation inline. Hold only the real host reply (the Wait job
// or its deadline child) between gRPC delivery and decoding. All other transport work stays on IO.
private class WaitReplyGate : CoroutineDispatcher() {
    private val inline = ThreadLocal<Boolean>()
    private val reply = CompletableDeferred<Runnable>()

    @Volatile private var waitJob: Job? = null

    override fun dispatch(context: CoroutineContext, block: Runnable) {
        val job = context[Job]
        if (inline.get() == true) {
            if (waitJob == null) waitJob = job
            block.run()
            return
        }
        val wait = waitJob
        val waitReply = wait != null && (job === wait || wait.children.any { it === job })
        if (waitReply && reply.complete(block)) return
        Dispatchers.IO.dispatch(context, block)
    }

    fun <T> immediately(action: () -> T): T {
        inline.set(true)
        return try {
            action()
        } finally {
            inline.remove()
        }
    }

    suspend fun cancelAfterReply(observer: Job) {
        val pending = reply.await()
        try {
            immediately { observer.cancel() }
        } finally {
            pending.run()
        }
        observer.join()
    }
}
