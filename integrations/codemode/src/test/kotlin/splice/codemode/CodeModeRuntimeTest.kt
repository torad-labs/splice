package splice.codemode

import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.future.await
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import splice.codemode.host.HostLaunch
import splice.core.util.Cancellables
import splice.upstream.codemode.CodeModeCall
import splice.upstream.codemode.CodeModeLimits
import splice.upstream.codemode.CodeModeProtocol
import splice.upstream.codemode.CodeModeResult
import splice.upstream.codemode.CodeModeStep
import java.io.FilterOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

class CodeModeRuntimeTest {
    private val testClasspath: String = checkNotNull(System.getProperty("codeMode.testClasspath"))

    @Test
    fun `dependent await yields a second batch without restarting source`() = runBlocking {
        runtime().use { runtime ->
            val cell = runtime.start(
                source = """
                    const first = await tools.call("Read", {file: "first"});
                    const second = await tools.call("Read", {file: first});
                    return second;
                """.trimIndent(),
                tools = setOf("Read"),
            )
            assertEquals("1", calls(cell.advance()).single().id)
            val second = calls(cell.advance(listOf(CodeModeResult("1", "next")))).single()
            assertEquals("2", second.id)
            assertEquals("next", second.arguments["file"]?.toString()?.trim('"'))
            assertEquals("done", completed(cell.advance(listOf(CodeModeResult("2", "done")))).output)
        }
    }

    /** Oct 1: nine reads under Promise.allSettled and then a Bash poisoned the cell with "invalid call id".
     *  The old eight-call cap split the settled read group and made the script cross two tool barriers. */
    @Test
    fun `calls past one batch wait for the next batch and keep their ids in step`() = runBlocking {
        runtime().use { runtime ->
            val cell = runtime.start(
                source = """
                    const reads = await Promise.allSettled(
                      Array.from({length: 9}, (_, i) => tools.call("Read", {file: "f" + i})));
                    const shell = await tools.call("Bash", {command: "ls"});
                    return reads.map(r => r.status + ":" + r.value).join(",") + "|" + shell;
                """.trimIndent(),
                tools = setOf("Read", "Bash"),
            )
            val first = calls(cell.advance())
            assertEquals((1..9).map(Int::toString), first.map(CodeModeCall::id))
            assertTrue(first.all { it.name == "Read" })
            val second = calls(cell.advance(first.map { CodeModeResult(it.id, "r" + it.id) }))
            assertEquals(listOf("10" to "Bash"), second.map { it.id to it.name })
            val completed = completed(cell.advance(listOf(CodeModeResult("10", "listed"))))
            assertEquals((1..9).joinToString(",") { "fulfilled:r$it" } + "|listed", completed.output)
        }
    }

    @Test
    fun `new calls carry completed script output while sibling callback remains outstanding`() = runBlocking {
        runtime().use { runtime ->
            val cell = runtime.start(
                source = """
                    const winner = await Promise.race([
                      tools.call("Read", {file: "fast"}), tools.call("Read", {file: "slow"})
                    ]);
                    void tools.call("Read", {file: "side-effect"});
                    return winner;
                """.trimIndent(),
                tools = setOf("Read"),
            )
            assertEquals(listOf("1", "2"), calls(cell.advance()).map(CodeModeCall::id))

            val next = cell.advance(listOf(CodeModeResult("1", "winner")))
            assertTrue(next is CodeModeStep.Calls)
            assertEquals(listOf("3"), (next as CodeModeStep.Calls).calls.map(CodeModeCall::id))
            val waiting = cell.advance(listOf(CodeModeResult("3", "side")))
            assertEquals(CodeModeStep.WaitingForResults("winner"), waiting)
            assertEquals(CodeModeStep.Completed("winner"), cell.advance(listOf(CodeModeResult("2", "slow"))))
        }
    }

    @Test
    @Timeout(30)
    fun `a long resumed step survives the former advance deadline`() = runBlocking {
        JvmCodeModeRuntime(launch = HostLaunch(classpath = testClasspath), advanceTimeoutMs = 1).use { runtime ->
            val cell = runtime.start(
                "await tools.call('Read', {}); const until = Date.now() + 100; " +
                    "while (Date.now() < until) {} return 'done';",
                setOf("Read"),
            )
            calls(cell.advance())
            assertEquals("done", completed(cell.advance(listOf(CodeModeResult("1", "")))).output)
        }
    }

    @Test
    @Timeout(60)
    fun `cancelling startup closes only its context and reuses the same host`() = runBlocking {
        val spawn = HeldExitSpawn()
        JvmCodeModeRuntime(launch = HostLaunch(classpath = testClasspath, spawn = spawn)).use { runtime ->
            try {
                val startup = async { runtime.start("while (true) {}", emptySet()) }
                val worker = spawn.first.await()
                worker.frameSent.await()
                startup.cancelAndJoin()
                assertTrue(worker.isAlive, "a cancelled script must not destroy the shared host")
                val replacement = withTimeout(5_000) { runtime.start("return 'alive';", emptySet()) }
                assertEquals("alive", completed(replacement.advance()).output)
            } finally {
                spawn.releaseExits()
            }
        }
    }

    @Test
    @Timeout(60)
    fun `calls that fill a frame to its last byte arrive in two batches`() = runBlocking {
        val bare = CodeModeWire.callsFrame(
            listOf("1", "2").map { CodeModeCall(it, "Read", buildJsonObject { put("pad", "") }) },
        )
        val room = CodeModeLimits.MAX_FRAME_BYTES - CodeModeProtocol.encodeFrame(bare).size
        runtime().use { runtime ->
            val cell = runtime.start(
                source = """
                    const pads = [${room / 2}, ${room - room / 2}];
                    const read = await Promise.all(pads.map(size => tools.call("Read", {pad: "x".repeat(size)})));
                    return read.join(",");
                """.trimIndent(),
                tools = setOf("Read"),
            )
            assertEquals(listOf("1"), calls(cell.advance()).map(CodeModeCall::id))
            assertEquals(listOf("2"), calls(cell.advance(listOf(CodeModeResult("1", "a")))).map(CodeModeCall::id))
            assertEquals("a,b", completed(cell.advance(listOf(CodeModeResult("2", "b")))).output)
        }
    }

    @Test
    @Timeout(60)
    fun `a script with tool names that cannot be sent is refused before a host starts`() = runBlocking {
        val spawn = HeldExitSpawn()
        JvmCodeModeRuntime(launch = HostLaunch(classpath = testClasspath, spawn = spawn)).use { runtime ->
            val tooLong = (1..9).map { "$it".padEnd(CodeModeLimits.MAX_TEXT_BYTES, 'x') }.toSet()
            for (tools in listOf(setOf(" "), tooLong)) {
                val refused = Cancellables.runCatchingBestEffort { runtime.start("return 1;", tools) }
                assertTrue(refused.exceptionOrNull() is IllegalArgumentException, "$refused")
            }
            assertFalse(spawn.first.isDone, "a refused script started a host")
        }
    }

    private fun runtime(): JvmCodeModeRuntime =
        JvmCodeModeRuntime(launch = HostLaunch(classpath = testClasspath), advanceTimeoutMs = SCRIPT_DEADLINE_MS)

    private fun calls(step: CodeModeStep): List<CodeModeCall> {
        assertTrue(step is CodeModeStep.Calls)
        return (step as CodeModeStep.Calls).calls
    }

    private fun completed(step: CodeModeStep): CodeModeStep.Completed {
        assertTrue(step is CodeModeStep.Completed)
        return step as CodeModeStep.Completed
    }

    /** Spawns the real worker, but holds every async exit observer (each onExit() future the runtime
     *  chains a callback on) until [releaseExits] — the JDK's reaper running as late as it likes. */
    private class HeldExitSpawn : WorkerSpawn {
        val first = CompletableFuture<HeldExitProcess>()
        private val exits = CompletableFuture<Unit>()

        override fun invoke(builder: ProcessBuilder): Process =
            HeldExitProcess(builder.start(), exits).also { first.complete(it) }

        fun releaseExits() {
            exits.complete(Unit)
        }
    }

    /** A real worker whose onExit() completes only once [exits] does, and which reports [frameSent]
     *  when the runtime first flushes a frame to its stdin: start() is then waiting in exchange. */
    private class HeldExitProcess(
        private val real: Process,
        private val exits: CompletableFuture<Unit>,
    ) : Process() {
        val frameSent = CompletableFuture<Unit>()
        private val stdin = object : FilterOutputStream(real.outputStream) {
            override fun write(bytes: ByteArray, offset: Int, length: Int) {
                out.write(bytes, offset, length)
            }

            override fun flush() {
                out.flush()
                frameSent.complete(Unit)
            }
        }

        override fun onExit(): CompletableFuture<Process> = real.onExit().thenCombine(exits) { _, _ -> this }

        override fun getOutputStream(): OutputStream = stdin

        override fun getInputStream(): InputStream = real.inputStream

        override fun getErrorStream(): InputStream = real.errorStream

        override fun waitFor(): Int = real.waitFor()

        override fun waitFor(timeout: Long, unit: TimeUnit): Boolean = real.waitFor(timeout, unit)

        override fun exitValue(): Int = real.exitValue()

        override fun destroy() {
            real.destroy()
        }

        override fun destroyForcibly(): Process {
            real.destroyForcibly()
            return this
        }

        override fun isAlive(): Boolean = real.isAlive

        override fun pid(): Long = real.pid()

        override fun toHandle(): ProcessHandle = real.toHandle()
    }
}
