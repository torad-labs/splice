package splice.desktop.steer

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.util.WallClock
import java.io.IOException
import java.io.UncheckedIOException
import java.nio.file.Files
import java.nio.file.Path

private const val TARGET = "handover-chat"
private const val FIRST = "correction-a"
private const val SECOND = "correction-b"

private fun mailbox(file: Path) = DesktopSteer(
    file,
    SignedSteerVerifier(emptyList()),
    clock = WallClock { 1_800_000_000_000L },
    waitForModMs = 0L,
)

/** Read through the product in a fresh JVM, with no shared locks, cache or live waiter. */
internal object SteerClaimReader {
    @JvmStatic
    fun main(args: Array<String>) {
        val status = mailbox(Path.of(args[0])).status(args[1])
        println("receipt=${status?.target}/${status?.delivery}")
    }
}

class DesktopSteerHandoverTest {
    @TempDir
    lateinit var directory: Path

    private val file get() = directory.resolve("steer.json")

    private fun assertPersisted(id: String, expected: SteerDelivery) {
        val reader = ProcessBuilder(
            Path.of(System.getProperty("java.home"), "bin", "java").toString(),
            "-cp",
            System.getProperty("java.class.path"),
            SteerClaimReader::class.java.name,
            file.toString(),
            id,
        ).redirectErrorStream(true).start()
        val output = reader.inputStream.bufferedReader().use { it.readText() }
        assertEquals(0, reader.waitFor(), output)
        assertEquals("receipt=$TARGET/$expected", output.lineSequence().singleOrNull { it.startsWith("receipt=") }, id)
    }

    private suspend fun handOff(store: DesktopSteer, id: String) = coroutineScope {
        // Resume inline on publication, before submitPeer can perform any post-offer write.
        val poll = async(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            val message = store.takeNext(TARGET)
            assertEquals(id, message?.id)
            assertPersisted(id, SteerDelivery.HANDED)
        }
        assertTrue(store.isListening(TARGET))
        assertTrue(store.submitPeer(TARGET, id, "correct $id") is SteerSubmission.Handed)
        poll.await()
    }

    private suspend fun retry(store: DesktopSteer, id: String, expected: SteerDelivery) = coroutineScope {
        val poll = async(start = CoroutineStart.UNDISPATCHED) { store.takeNext(TARGET) }
        assertTrue(store.isListening(TARGET))
        val result = store.submitPeer(TARGET, id, "correct $id")
        store.markIdle(TARGET)
        assertNull(poll.await(), "retry delivered $id a second time")
        assertEquals(SteerSubmission.Duplicate(id, TARGET, expected), result)
    }

    @Test
    fun `claim precedes publication and an uncertain handoff survives restart until late entry`() = runBlocking {
        val retiring = mailbox(file)
        handOff(retiring, FIRST)
        assertTrue(retiring.recordReceipt(FIRST, SteerDelivery.UNKNOWN))
        retry(mailbox(file), FIRST, SteerDelivery.UNKNOWN)
        assertTrue(retiring.recordReceipt(FIRST, SteerDelivery.ENTERED))
        retry(mailbox(file), FIRST, SteerDelivery.ENTERED)
    }

    @Test
    fun `late proof from retiring daemon preserves replacement claim after restart`() = runBlocking {
        val retiring = mailbox(file)
        handOff(retiring, FIRST)
        val replacement = mailbox(file)
        handOff(replacement, SECOND)
        assertTrue(retiring.recordReceipt(FIRST, SteerDelivery.ENTERED))

        val restarted = mailbox(file)
        retry(restarted, SECOND, SteerDelivery.HANDED)
        retry(restarted, FIRST, SteerDelivery.ENTERED)
    }

    @Test
    fun `replacement claim cannot roll back entry recorded after replacement opened`() = runBlocking {
        val retiring = mailbox(file)
        handOff(retiring, FIRST)
        val replacement = mailbox(file)
        assertTrue(retiring.recordReceipt(FIRST, SteerDelivery.ENTERED))
        handOff(replacement, SECOND)

        assertPersisted(FIRST, SteerDelivery.ENTERED)
        val restarted = mailbox(file)
        retry(restarted, FIRST, SteerDelivery.ENTERED)
        retry(restarted, SECOND, SteerDelivery.HANDED)
    }

    @Test
    fun `lost reply retried on an already open replacement cannot reach another waiter`() = runBlocking {
        val retiring = mailbox(file)
        val replacement = mailbox(file)
        handOff(retiring, FIRST)
        retry(replacement, FIRST, SteerDelivery.HANDED)
        assertTrue(retiring.recordReceipt(FIRST, SteerDelivery.ENTERED))
        retry(replacement, FIRST, SteerDelivery.ENTERED)
        retry(mailbox(file), FIRST, SteerDelivery.ENTERED)
    }

    @Test
    fun `truncated receipt store blocks replay until restored`() = runBlocking {
        val retiring = mailbox(file)
        handOff(retiring, FIRST)
        assertTrue(retiring.recordReceipt(FIRST, SteerDelivery.ENTERED))
        val saved = Files.readString(file)
        val broken = saved.trimEnd().dropLast(1)
        Files.writeString(file, broken)

        val result: Any = try {
            val replacement = mailbox(file)
            val poll = async(start = CoroutineStart.UNDISPATCHED) { replacement.takeNext(TARGET) }
            assertTrue(replacement.isListening(TARGET))
            try {
                replacement.submitPeer(TARGET, FIRST, "correct $FIRST")
            } finally {
                replacement.markIdle(TARGET)
                assertNull(poll.await(), "corrupt state allowed a second delivery")
            }
        } catch (failure: IOException) {
            failure
        } catch (failure: UncheckedIOException) {
            failure
        }
        assertTrue(
            result is IOException || result is UncheckedIOException ||
                result == SteerSubmission.Duplicate(FIRST, TARGET, SteerDelivery.UNKNOWN) ||
                result == SteerSubmission.Duplicate(FIRST, TARGET, SteerDelivery.ENTERED),
            "expected unavailable or existing claim, got $result",
        )
        assertEquals(broken, Files.readString(file))
        Files.writeString(file, saved)
        retry(mailbox(file), FIRST, SteerDelivery.ENTERED)
    }
}
