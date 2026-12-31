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
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption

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

/** Two independent writers wait behind the parent's exclusive start lock. Shared locks let both proceed. */
internal object SteerClaimWriter {
    @JvmStatic
    fun main(args: Array<String>) = runBlocking {
        val store = mailbox(Path.of(args[0]))
        val poll = async(start = CoroutineStart.UNDISPATCHED) { store.takeNext(TARGET) }
        check(store.isListening(TARGET))
        FileChannel.open(Path.of(args[1]), StandardOpenOption.READ).use { gate ->
            println("poll-armed")
            System.out.flush()
            gate.lock(0L, Long.MAX_VALUE, true).release()
        }
        val result = store.submitPeer(TARGET, FIRST, "correct $FIRST")
        store.markIdle(TARGET)
        val message = poll.await()
        if (result is SteerSubmission.Handed) {
            check(message == DeliveredSteer(FIRST, "correct $FIRST", asUser = false))
            println("claim=delivered")
        } else {
            check(result == SteerSubmission.Duplicate(FIRST, TARGET, SteerDelivery.HANDED)) {
                "unexpected claim: $result"
            }
            check(message == null)
            println("claim=duplicate")
        }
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
    fun `simultaneous writers in separate JVMs deliver one copy across handover`() = runBlocking {
        val gate = directory.resolve("start.lock")
        val writers = mutableListOf<Process>()
        try {
            val readers = FileChannel.open(
                gate,
                StandardOpenOption.CREATE_NEW,
                StandardOpenOption.WRITE,
            ).use { channel ->
                channel.lock().use {
                    repeat(2) {
                        writers += ProcessBuilder(
                            Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                            "-cp",
                            System.getProperty("java.class.path"),
                            SteerClaimWriter::class.java.name,
                            file.toString(),
                            gate.toString(),
                        ).redirectError(ProcessBuilder.Redirect.INHERIT).start()
                    }
                    writers.map { writer ->
                        val reader = writer.inputStream.bufferedReader()
                        assertEquals("poll-armed", reader.readLine())
                        reader
                    }
                }
            }
            val outcomes = readers.mapIndexed { index, reader ->
                val output = reader.use { it.readText() }
                assertEquals(0, writers[index].waitFor(), output)
                output.trim()
            }
            assertEquals(listOf("claim=delivered", "claim=duplicate"), outcomes.sorted())
            assertPersisted(FIRST, SteerDelivery.HANDED)
            retry(mailbox(file), FIRST, SteerDelivery.HANDED)
        } finally {
            writers.forEach { writer ->
                if (writer.isAlive) writer.destroyForcibly()
                writer.waitFor()
            }
        }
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

        assertReplayBlocked()
        assertEquals(broken, Files.readString(file))
        Files.writeString(file, saved)
        retry(mailbox(file), FIRST, SteerDelivery.ENTERED)
    }

    @Test
    fun `a symbolic link at the receipt path cannot be replaced by a fresh claim`() = runBlocking {
        val retiring = mailbox(file)
        handOff(retiring, FIRST)
        assertTrue(retiring.recordReceipt(FIRST, SteerDelivery.ENTERED))
        val saved = Files.move(file, directory.resolve("saved.json"))
        val original = Files.readString(saved)
        Files.createSymbolicLink(file, saved.fileName)

        assertReplayBlocked()
        assertEquals(saved.fileName, Files.readSymbolicLink(file))
        assertEquals(original, Files.readString(saved))
        Files.delete(file)
        Files.move(saved, file)
        retry(mailbox(file), FIRST, SteerDelivery.ENTERED)
    }

    private suspend fun assertReplayBlocked() = coroutineScope {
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
    }
}
