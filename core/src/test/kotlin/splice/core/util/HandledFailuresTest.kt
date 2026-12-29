package splice.core.util

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.nio.file.NoSuchFileException
import kotlin.coroutines.cancellation.CancellationException

private const val RING_CAPACITY = 256
private const val OVERFLOW_COUNT = 270

class HandledFailuresTest {

    @BeforeEach
    fun resetRecorder() {
        HandledFailures.clearForTests()
    }

    @Test
    fun `records handled failure, increments count, and emits safe log line`() {
        val lines = mutableListOf<String>()
        val failure = NoSuchFileException("/tmp/missing.json")

        val recorded = HandledFailures.record("storage.read", failure, LogSink(lines::add))

        assertEquals(1L, HandledFailures.totalCount())
        assertEquals(listOf(recorded), HandledFailures.recent())
        assertEquals("storage.read", recorded.operation)
        assertTrue(recorded.detail.contains("/tmp/missing.json"), "allowlisted fs failure keeps path: $recorded")
        assertTrue(recorded.site.contains("HandledFailuresTest.kt:"), "site locates splice frame: $recorded")
        assertTrue(recorded.timestampMs > 0L)
        assertEquals(1, lines.size)
        assertEquals("[handled-failure] storage.read: ${recorded.detail}${recorded.site}", lines.single())
    }

    @Test
    fun `redacts non-allowlisted exception messages through SafeFailureText`() {
        val lines = mutableListOf<String>()
        val secret = "sk-live-super-secret-bytes-999"
        val failure = IllegalArgumentException("JSON input: $secret")

        val recorded = HandledFailures.record("config.parse", failure, LogSink(lines::add))

        assertFalse(recorded.detail.contains(secret), "detail must redact secret bytes")
        assertFalse(lines.single().contains(secret), "log line must redact secret bytes")
        assertEquals("failure (message withheld: it may quote file bytes)", recorded.detail)
    }

    @Test
    fun `rethrows CancellationException without recording or logging`() {
        val lines = mutableListOf<String>()
        val cancel = CancellationException("turn cancelled")

        val thrown = assertThrows(CancellationException::class.java) {
            HandledFailures.record("turn.cleanup", cancel, LogSink(lines::add))
        }

        assertSame(cancel, thrown)
        assertEquals(0L, HandledFailures.totalCount())
        assertTrue(HandledFailures.recent().isEmpty())
        assertTrue(lines.isEmpty())
    }

    @Test
    fun `rethrows Error without recording or logging`() {
        val lines = mutableListOf<String>()
        val fatal = AssertionError("invariant broken")

        val thrown = assertThrows(AssertionError::class.java) {
            HandledFailures.record("invariant.check", fatal, LogSink(lines::add))
        }

        assertSame(fatal, thrown)
        assertEquals(0L, HandledFailures.totalCount())
        assertTrue(HandledFailures.recent().isEmpty())
        assertTrue(lines.isEmpty())
    }

    @Test
    fun `restores thread interrupt flag on InterruptedException`() {
        val lines = mutableListOf<String>()
        val interrupted = InterruptedException("wait interrupted")
        assertFalse(Thread.currentThread().isInterrupted)
        try {
            val recorded = HandledFailures.record("io.await", interrupted, LogSink(lines::add))
            assertTrue(Thread.currentThread().isInterrupted, "interrupt flag must be restored")
            assertEquals("io.await", recorded.operation)
            assertEquals(1L, HandledFailures.totalCount())
            assertEquals(1, lines.size)
        } finally {
            Thread.interrupted()
        }
    }

    @Test
    fun `a failure recorded by its type alone keeps its words out and lets control flow pass unread`() {
        val lines = mutableListOf<String>()
        val sink = LogSink(lines::add)
        val quoting = object : NoSuchFileException("plumcat9") {
            override val message: String get() = throw AssertionError("the message was read")
        }

        val recorded = HandledFailures.recordTypeOnly("mode.stream", NoSuchFileException("plumcat9"), sink)
        assertTrue(recorded.detail.startsWith("NoSuchFileException at HandledFailuresTest.kt:"), "$recorded")
        assertEquals("[handled-failure] mode.stream: ${recorded.detail}${recorded.site}", lines.single())
        val unread = HandledFailures.recordTypeOnly("mode.stream", quoting, sink)
        assertTrue(unread.detail.startsWith("an exception at "), "$unread")

        lines.clear()
        for (passing in listOf(CancellationException("plumcat9"), AssertionError("plumcat9"))) {
            val thrown = assertThrows(Throwable::class.java) {
                HandledFailures.recordTypeOnly("mode.stream", passing, sink)
            }
            assertSame(passing, thrown)
        }
        assertTrue(lines.isEmpty(), "$lines")
        try {
            HandledFailures.recordTypeOnly("mode.stream", InterruptedException("plumcat9"), sink)
            assertTrue(Thread.currentThread().isInterrupted, "interrupt flag must be restored")
        } finally {
            Thread.interrupted()
        }
    }

    @Test
    fun `recordResult ignores successes and delegates failures`() {
        val lines = mutableListOf<String>()
        val sink = LogSink(lines::add)

        HandledFailures.recordResult(Result.success("ok"), "noop.success", sink)
        assertEquals(0L, HandledFailures.totalCount())
        assertTrue(lines.isEmpty())

        HandledFailures.recordResult(
            Result.failure<String>(NoSuchFileException("/tmp/absent")),
            "cleanup.delete",
            sink,
        )
        assertEquals(1L, HandledFailures.totalCount())
        assertEquals(1, lines.size)
        assertTrue(lines.single().startsWith("[handled-failure] cleanup.delete: "))
    }

    @Test
    fun `ring buffer retains most recent 256 records while totalCount tracks all`() {
        val sink = LogSink {}
        repeat(OVERFLOW_COUNT) { index ->
            HandledFailures.record("op.$index", NoSuchFileException("/tmp/f$index"), sink)
        }

        val recent = HandledFailures.recent()
        assertEquals(OVERFLOW_COUNT.toLong(), HandledFailures.totalCount())
        assertEquals(RING_CAPACITY, recent.size)
        assertEquals("op.${OVERFLOW_COUNT - RING_CAPACITY}", recent.first().operation)
        assertEquals("op.${OVERFLOW_COUNT - 1}", recent.last().operation)
    }

    @Test
    fun `rejects blank operation name`() {
        assertThrows(IllegalArgumentException::class.java) {
            HandledFailures.record("   ", NoSuchFileException("/tmp/x"), LogSink {})
        }
        assertEquals(0L, HandledFailures.totalCount())
    }
}
