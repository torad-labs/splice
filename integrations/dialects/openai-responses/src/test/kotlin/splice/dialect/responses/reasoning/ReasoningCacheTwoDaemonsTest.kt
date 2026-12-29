// Two daemons keep one head's reasoning files at a hand-over: the retiring one finishes the answers it was giving
// beside the next one. The other daemon here is a real second process, so the file locks and the races between a look
// at a file and the write that follows it are the ones an installed Splice meets.
package splice.dialect.responses.reasoning

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.storage.io.JSONL_LOCK_SUFFIX
import java.io.File
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.io.path.readText
import kotlin.io.path.writeText

private fun round(name: String) = StoredRound(listOf("call_$name"), listOf("cipher-$name"))

private fun line(name: String) = """{"ids":["call_$name"],"envelopes":["cipher-$name"]}"""

/** The other daemon's process: each line it reads names a write to the shared directory, answered once it is done. */
internal object OtherDaemon {
    @JvmStatic
    fun main(args: Array<String>) {
        val dir = Path.of(args.single())
        val files = ReasoningCacheFiles(dir) { System.err.println(it) }
        generateSequence(::readlnOrNull).forEach { command ->
            val (verb, keys) = command.split(' ', limit = 2)
            keys.split(',').forEach { key ->
                when (verb) {
                    "append" -> check(files.append(key, round("theirs")))
                    "drop" -> files.drop(key)
                    "mend" -> mendStalling(dir.resolve("$key.jsonl"))
                }
            }
            println("done")
        }
    }

    /** Mends [file] as a daemon does, stalled between its read and its replacement until the next line comes in. */
    private fun mendStalling(file: Path) {
        val lock = file.resolveSibling("${file.fileName}$JSONL_LOCK_SUFFIX")
        FileChannel.open(lock, StandardOpenOption.CREATE, StandardOpenOption.WRITE).use { channel ->
            channel.lock().use {
                val mended = Files.writeString(file.resolveSibling("mended"), "${file.readText()}\n")
                println("stalled")
                val _ = readln()
                Files.move(mended, file, StandardCopyOption.ATOMIC_MOVE)
            }
        }
    }
}

class ReasoningCacheTwoDaemonsTest(@param:TempDir private val state: Path) {
    private val dir = state.resolve("reasoning")
    private val files = ReasoningCacheFiles(dir) {}.also { assertNotNull(it.restore()) }
    private val other = ProcessBuilder(
        "${System.getProperty("java.home")}${File.separator}bin${File.separator}java",
        "-cp",
        System.getProperty("java.class.path"),
        OtherDaemon::class.java.name,
        dir.toString(),
    ).redirectError(ProcessBuilder.Redirect.INHERIT).start()
    private val commands = other.outputStream.bufferedWriter()
    private val answers = other.inputStream.bufferedReader()

    @AfterEach
    fun stopOther() {
        commands.close()
        assertEquals(0, other.waitFor())
    }

    private fun tell(command: String) {
        commands.write("$command\n")
        commands.flush()
    }

    private fun awaitOther() = assertEquals("done", answers.readLine())

    /** What a daemon started now reads back, each conversation's envelopes in any order. */
    private fun restarted(): Map<String, Set<String>> = checkNotNull(ReasoningCacheFiles(dir) {}.restore())
        .associate { stored -> stored.key to stored.rounds.flatMap { it.envelopes }.toSet() }

    @Test
    fun `a conversation both daemons begin at once keeps the reasoning of both`() {
        val keys = List(RACES) { "conv-$it" }
        keys.forEach { key ->
            tell("append $key")
            assertTrue(files.append(key, round("ours")), key)
            awaitOther()
        }

        assertEquals(keys.associateWith { setOf("cipher-ours", "cipher-theirs") }, restarted())
        val modes = Files.list(dir).use { entries -> entries.toList() }
            .map { PosixFilePermissions.toString(Files.getPosixFilePermissions(it)) }
        assertEquals(setOf("rw-------"), modes.toSet())
    }

    @Test
    fun `a record the other daemon adds while an unfinished last line is mended is kept`() {
        val keys = List(RACES) { "conv-$it" }
        keys.forEach { key ->
            dir.resolve("$key.jsonl").writeText("${line("first")}\n${line("second")}")
            tell("append $key")
            assertNotNull(files.reread(key), key)
            awaitOther()
        }

        assertEquals(keys.associateWith { setOf("cipher-first", "cipher-second", "cipher-theirs") }, restarted())
    }

    /** The other daemon stalls until the record is in, or for longer than a telemetry line would wait for the lock. */
    @Test
    fun `a record added while the other daemon stalls in mending the file is kept`() {
        dir.resolve("conv-a.jsonl").writeText(line("first"))
        tell("mend conv-a")
        assertEquals("stalled", answers.readLine())
        val added = CountDownLatch(1)
        val adding = CompletableFuture.supplyAsync {
            files.append("conv-a", round("ours")).also { added.countDown() }
        }
        val _ = added.await(STALL_MS, TimeUnit.MILLISECONDS)
        tell("go on")
        awaitOther()

        assertTrue(adding.join())
        assertEquals(mapOf("conv-a" to setOf("cipher-first", "cipher-ours")), restarted())
    }

    @Test
    fun `conversations the other daemon ends during a restore cost the rest nothing`() {
        assertTrue(files.append("kept", round("ours")))
        repeat(RESTORES) {
            val ending = List(ENDED) { "ending-$it" }
            ending.forEach { dir.resolve("$it.jsonl").writeText("${line("ours")}\n") }
            tell("drop ${ending.joinToString(",")}")

            assertEquals(setOf("cipher-ours"), restarted()["kept"])
            awaitOther()
        }
        assertEquals(setOf("kept"), restarted().keys)
    }

    @Test
    fun `a compaction ends the conversation the other daemon wrote after this one started`() {
        val writes = ReasoningCacheWrites(files)
        val cache = ReasoningCache(writes = writes)
        assertEquals(null, cache.lookup("conv-a", "call_theirs"))
        tell("append conv-a,conv-b")
        awaitOther()

        cache.dropConversation("conv-a")

        assertTrue(writes.drain(DRAIN_MS))
        assertEquals(null, cache.lookup("conv-a", "call_theirs"), "the compacted conversation came back")
        assertEquals(listOf("cipher-theirs"), cache.lookup("conv-b", "call_theirs"))
        assertEquals(setOf("conv-b"), restarted().keys)
    }
}

// How many conversations race for one file each: the two writes overlap in many of them on any machine.
private const val RACES = 200
private const val RESTORES = 10
private const val ENDED = 300
private const val DRAIN_MS = 10_000L
private const val STALL_MS = 600L
