package splice.usage.quota

import io.ktor.client.plugins.HttpRequestTimeoutException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.SerializationException
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import splice.core.util.ElapsedClock
import splice.core.util.WallClock
import java.io.EOFException
import java.io.IOException
import java.net.ConnectException
import java.net.SocketException
import java.net.UnknownHostException
import java.net.http.HttpTimeoutException
import java.nio.file.FileSystemException
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.SSLHandshakeException
import kotlin.coroutines.cancellation.CancellationException

@OptIn(ExperimentalCoroutinesApi::class)
class QuotaPollerDiagnosticsTest {
    @Test
    fun `non-HTTP probe failures log actionable safe diagnostics without leaking secrets or payload bytes`() =
        runTest {
            val cases = listOf(
                HttpRequestTimeoutException("https://usage.example/v1?token=SECRET_URL_TOK", 1_000L) to "timeout",
                HttpTimeoutException("SECRET_JDK_TIMEOUT") to "timeout",
                IOException("wrapped SECRET_CERT_DETAIL", SSLHandshakeException("PKIX SECRET_TLS")) to "TLS error",
                ConnectException("Connection refused to SECRET_INTERNAL_HOST") to "connect failed",
                UnknownHostException("SECRET_DNS_HOST.internal") to "DNS lookup failed",
                SerializationException("""Unexpected token — JSON input: {"access_token":"SECRET_JSON_TOK"}""") to
                    "JSON parse error",
            )
            for ((failure, expectedLabel) in cases) {
                val logs = mutableListOf<String>()
                val poller = QuotaPoller(
                    backgroundScope,
                    "codex",
                    QuotaProbe { throw failure },
                    QuotaSnapshotSink { },
                    logs::add,
                    clocks = QuotaClocks(elapsed = ElapsedClock { testScheduler.currentTime }),
                )
                poller.pollOnce()
                val line = logs.single()
                assertTrue(expectedLabel in line, "expected '$expectedLabel' in: $line")
                assertFalse("SECRET_" in line, "raw secret leaked in: $line")
                assertFalse("message withheld" in line, "diagnostic collapsed unexpectedly in: $line")
            }
        }

    @Test
    fun `unclassified IO failures stay withheld even where the shared renderer prints their text`() = runTest {
        // SafeFailureText.render prints toString() for EOF, file-system and socket failures; a probe's
        // diagnostic must not, because their messages can quote the bytes or the path that produced them.
        val failures = listOf(
            EOFException("RAW_EOF_SECRET_1"),
            FileSystemException("/home/RAW_PATH_SECRET_2", null, "RAW_REASON_SECRET_3"),
            SocketException("RAW_SOCKET_SECRET_4"),
            IOException("RAW_BODY_SECRET_5"),
        )
        for (failure in failures) {
            val logs = mutableListOf<String>()
            val poller = QuotaPoller(
                backgroundScope,
                "codex",
                QuotaProbe { throw failure },
                QuotaSnapshotSink { },
                logs::add,
                clocks = QuotaClocks(elapsed = ElapsedClock { testScheduler.currentTime }),
            )
            poller.pollOnce()
            val line = logs.single()
            assertTrue("message withheld" in line, line)
            assertFalse("RAW_" in line, line)
            assertFalse("SECRET" in line, line)
        }
    }

    @Test
    fun `a timeout the probe raises itself logs as a timeout and the loop keeps polling`() = runTest {
        val calls = AtomicInteger(0)
        val logs = mutableListOf<String>()
        val scope = kotlinx.coroutines.CoroutineScope(
            StandardTestDispatcher(testScheduler) + SupervisorJob() + CoroutineExceptionHandler { _, _ -> },
        )
        val poller = QuotaPoller(
            scope = scope,
            head = "codex",
            probe = QuotaProbe {
                calls.incrementAndGet()
                withTimeout(100) { awaitCancellation() }
            },
            sink = QuotaSnapshotSink { },
            log = logs::add,
            cadence = QuotaCadence(intervalMs = { 1_000 }),
            clocks = QuotaClocks(wall = WallClock { 0L }, elapsed = ElapsedClock { testScheduler.currentTime }),
        )
        poller.start()
        advanceTimeBy(60_000)
        poller.stop()

        assertEquals(1, logs.count { it.contains("usage probe failed (timeout)") }, "$logs")
        assertTrue(logs.none { it.contains("loop died") }, "a probe timeout must not kill the loop: $logs")
        assertTrue(calls.get() >= 3, "the loop polls again after a timeout, saw ${calls.get()}")
    }

    @Test
    fun `stopping the poller cancels a probe in flight instead of logging it as a failure`() = runTest {
        val calls = AtomicInteger(0)
        val cancelledWith = CompletableDeferred<CancellationException>()
        val logs = mutableListOf<String>()
        val scope = kotlinx.coroutines.CoroutineScope(
            StandardTestDispatcher(testScheduler) + SupervisorJob() + CoroutineExceptionHandler { _, _ -> },
        )
        val poller = QuotaPoller(
            scope = scope,
            head = "codex",
            probe = QuotaProbe {
                calls.incrementAndGet()
                try {
                    awaitCancellation()
                } catch (e: CancellationException) {
                    cancelledWith.complete(e)
                    throw e
                }
            },
            sink = QuotaSnapshotSink { },
            log = logs::add,
            cadence = QuotaCadence(intervalMs = { 1_000 }),
            clocks = QuotaClocks(wall = WallClock { 0L }, elapsed = ElapsedClock { testScheduler.currentTime }),
        )
        val job = poller.start()
        runCurrent()
        assertEquals(1, calls.get())
        poller.stop()
        runCurrent()
        advanceTimeBy(60_000)

        assertTrue(cancelledWith.isCompleted, "the probe saw the cancellation")
        assertFalse(cancelledWith.await() is TimeoutCancellationException, "a real cancellation is not a timeout")
        assertTrue(job.isCancelled)
        assertEquals(1, calls.get(), "a stopped poller does not poll again")
        assertTrue(logs.none { it.contains("usage probe failed") || it.contains("loop died") }, "$logs")
    }

    @Test
    fun `a timeout that cancels the polling coroutine propagates instead of becoming a probe failure`() = runTest {
        val logs = mutableListOf<String>()
        val poller = QuotaPoller(
            backgroundScope,
            "codex",
            QuotaProbe { awaitCancellation() },
            QuotaSnapshotSink { },
            logs::add,
            clocks = QuotaClocks(elapsed = ElapsedClock { testScheduler.currentTime }),
        )
        val answered = withTimeoutOrNull(100) { poller.pollOnce() }

        assertNull(answered, "the caller's own timeout ends the poll")
        assertTrue(logs.isEmpty(), "a cancelled poll is not a failed probe: $logs")
    }

    @Test
    fun `unclassified throwable with hostile toString stays withheld and never leaks raw bytes`() = runTest {
        val hostile = object : RuntimeException("RAW_FILE_SECRET_123") {
            override fun toString(): String = "HOSTILE_TO_STRING_SECRET_456"
        }
        val logs = mutableListOf<String>()
        val poller = QuotaPoller(
            backgroundScope,
            "codex",
            QuotaProbe { throw hostile },
            QuotaSnapshotSink { },
            logs::add,
            clocks = QuotaClocks(elapsed = ElapsedClock { testScheduler.currentTime }),
        )
        poller.pollOnce()
        val line = logs.single()
        assertTrue("message withheld" in line, line)
        assertFalse("RAW_FILE_SECRET_123" in line, line)
        assertFalse("HOSTILE_TO_STRING_SECRET_456" in line, line)
    }
}
