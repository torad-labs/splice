package splice.codemode

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.yield
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import splice.codemode.host.PoolLimits
import splice.upstream.codemode.CodeModeResult
import splice.upstream.codemode.CodeModeStep
import splice.upstream.codemode.NativeCodeModeCell
import splice.upstream.codemode.NativeCodeModeOptions
import splice.upstream.failure.CodeModeCapacityException
import kotlin.coroutines.CoroutineContext

class NativeCodeModeRuntimeTest {
    @Test
    fun `stored values survive cells and remain isolated between sessions`() = nativeProcessTest {
        NativeCodeModeRuntime().use { runtime ->
            runtime.startSession("a", "store('value', {count: 7});", emptySet()).advance()
            val retained = runtime.startSession("a", "text(load('value'));", emptySet()).advance()
            assertEquals("{\"count\":7}", (retained as CodeModeStep.Completed).output)
            val isolated = runtime.startSession("b", "text(load('value'));", emptySet()).advance()
            assertEquals("undefined", (isolated as CodeModeStep.Completed).output)
        }
    }

    @Test
    fun `simultaneous session callbacks retain separate results when returned in reverse order`() = nativeProcessTest {
        NativeCodeModeRuntime().use { runtime ->
            val (alpha, beta) = listOf("alpha", "beta").map { key ->
                val source = "text(await tools.Read({key:'$key'}));"
                runtime.startNativeSession(key, source, setOf("Read"), emptyMap(), NativeCodeModeOptions())
            }
            // The host counts cells per session, so only the session tells these two callbacks apart.
            assertEquals(
                runtime.logicalSession("alpha").current().remoteCellId(alpha.cellId),
                runtime.logicalSession("beta").current().remoteCellId(beta.cellId),
            )
            val alphaCall = async { (alpha.advance() as CodeModeStep.Calls).calls.single() }
            val betaCall = async { (beta.advance() as CodeModeStep.Calls).calls.single() }
            val a = alphaCall.await()
            val b = betaCall.await()
            assertEquals("{\"key\":\"alpha\"}", a.arguments.toString())
            assertEquals("{\"key\":\"beta\"}", b.arguments.toString())
            val betaResult = beta.advance(
                listOf(
                    CodeModeResult(b.id, "", payload = buildJsonObject { put("delegate", "beta"); put("value", 202) }),
                ),
            ) as CodeModeStep.Completed
            val alphaResult = alpha.advance(
                listOf(
                    CodeModeResult(a.id, "", payload = buildJsonObject { put("delegate", "alpha"); put("value", 101) }),
                ),
            ) as CodeModeStep.Completed
            assertEquals("{\"delegate\":\"beta\",\"value\":202}", betaResult.output)
            assertEquals("{\"delegate\":\"alpha\",\"value\":101}", alphaResult.output)
        }
    }

    @Test
    fun `parallel callbacks retain independent promises and fast dependent branch advances`() = nativeProcessTest {
        NativeCodeModeRuntime().use { runtime ->
            val source = """
                const fast = tools.Read({key: 'fast'}).then(value => tools.Read({key: value}));
                const slow = tools.Read({key: 'slow'});
                text(await fast); text(await slow);
            """.trimIndent()
            val cell = runtime.startSession("callbacks", source, setOf("Read"))
            val issued = (cell.advance() as CodeModeStep.Calls).calls.toMutableList()
            if (issued.size == 1) issued.addAll((cell.advance() as CodeModeStep.Calls).calls)
            val fast = issued.single { it.arguments.toString().contains("fast") }
            val slow = issued.single { it.id != fast.id }
            val dependent = cell.advance(listOf(CodeModeResult(fast.id, "next"))) as CodeModeStep.Calls
            assertEquals("{\"key\":\"next\"}", dependent.calls.single().arguments.toString())
            val done = cell.advance(
                listOf(
                    CodeModeResult(dependent.calls.single().id, "fast-finished"),
                    CodeModeResult(slow.id, "slow-finished"),
                ),
            ) as CodeModeStep.Completed
            assertEquals("fast-finished\nslow-finished", done.output)
        }
    }

    @Test
    fun `notification arrives while the native cell remains available for completion`() = nativeProcessTest {
        NativeCodeModeRuntime().use { runtime ->
            val cell = runtime.startSession("notify", "notify('working'); text('done');", emptySet())
            assertEquals("working", (cell.advance() as CodeModeStep.Notified).text)
            assertEquals("done", (cell.advance() as CodeModeStep.Completed).output)
        }
    }

    @Test
    fun `invalid module source causes no prefix effects`() = nativeProcessTest {
        NativeCodeModeRuntime().use { runtime ->
            val failed = runtime.startSession("parse", "store('bad', true); const = ;", emptySet()).advance()
            assertNotNull((failed as CodeModeStep.Completed).error)
            val observed = runtime.startSession("parse", "text(load('bad'));", emptySet()).advance()
            assertEquals("undefined", (observed as CodeModeStep.Completed).output)
        }
    }

    @Test
    fun `timed yield and termination address only their own running cell`() = nativeProcessTest {
        NativeCodeModeRuntime().use { runtime ->
            val question = "text(await tools.Read({key:'sibling'}));"
            val sibling = runtime.startSession("terminate", question, setOf("Read"))
            val waiting = (sibling.advance() as CodeModeStep.Calls).calls.single()
            val cell = runtime.startNativeSession(
                "terminate",
                "text('started'); yield_control(); await new Promise(() => {});",
                emptySet(),
                emptyMap(),
                NativeCodeModeOptions(),
            )
            val started = cell.advance() as CodeModeStep.Yielded
            assertEquals("started", started.output)
            assertEquals(cell.cellId, started.cellId)
            val timed = cell.observe(1) as CodeModeStep.Yielded
            assertEquals(cell.cellId, timed.cellId)
            assertEquals("", timed.output)
            assertTrue((cell.terminate() as CodeModeStep.Completed).terminated)
            val resumed = sibling.advance(listOf(CodeModeResult(waiting.id, "still running")))
            assertEquals("still running", (resumed as CodeModeStep.Completed).output)
        }
    }

    @Test
    fun `preemption during wait dispatch yields without taking the next result`() = nativeProcessTest {
        val waiting = CoroutineName("preempted wait")
        val dispatch = CompletableDeferred<Runnable>()
        val io = object : CoroutineDispatcher() {
            override fun dispatch(context: CoroutineContext, block: Runnable) {
                if (context[CoroutineName] == waiting && dispatch.complete(block)) return
                Dispatchers.IO.dispatch(context, block)
            }
        }
        NativeCodeModeRuntime(ioDispatcher = io, spawn = WorkerSpawn(ProcessBuilder::start)).use { runtime ->
            val cell = runtime.startNativeSession(
                "preempt-wait",
                "text('before'); yield_control(); await new Promise(r=>setTimeout(r,100)); text('after');",
                emptySet(),
                emptyMap(),
                NativeCodeModeOptions(),
            )
            assertEquals("before", (cell.advance() as CodeModeStep.Yielded).output)
            val first = async(waiting) { cell.observe(NATIVE_TEST_WAIT_MS) }
            val pending = dispatch.await()
            try {
                cell.yieldObservation()
            } finally {
                pending.run()
            }
            val yielded = first.await() as CodeModeStep.Yielded
            assertEquals(cell.cellId, yielded.cellId)
            assertEquals("", yielded.output)
            assertEquals("after", (cell.observe(NATIVE_TEST_WAIT_MS) as CodeModeStep.Completed).output)
        }
    }

    @Test
    fun `media content stays typed through native completion`() = nativeProcessTest {
        NativeCodeModeRuntime().use { runtime ->
            val source = "audio('data:audio/wav;base64,AAAA'); image('data:image/png;base64,YQ==');"
            val completed = runtime.startSession("media", source, emptySet()).advance() as CodeModeStep.Completed
            assertEquals("", completed.output)
            assertEquals(
                listOf(
                    buildJsonObject {
                        put("type", "input_audio")
                        put("audio_url", "data:audio/wav;base64,AAAA")
                    },
                    buildJsonObject {
                        put("type", "input_image")
                        put("image_url", "data:image/png;base64,YQ==")
                        put("detail", "high")
                    },
                ),
                completed.content,
            )
        }
    }

    @Test
    fun `callback results can arrive while a separate observation is pending`() = nativeProcessTest {
        NativeCodeModeRuntime().use { runtime ->
            val cell = runtime.startNativeSession(
                "independent",
                "text(await tools.Read({key:'a'}));",
                setOf("Read"),
                emptyMap(),
                NativeCodeModeOptions(),
            )
            val call = (cell.advance() as CodeModeStep.Calls).calls.single()
            val observation = async { cell.observe(NATIVE_TEST_WAIT_MS) }
            yield()
            cell.submitResults(listOf(CodeModeResult(call.id, "accepted")))
            assertEquals("accepted", (observation.await() as CodeModeStep.Completed).output)
        }
    }

    @Test
    fun `client text results retain JSON-looking text as strings`() = nativeProcessTest {
        NativeCodeModeRuntime().use { runtime ->
            val cell = runtime.startSession(
                "text-result",
                "text(await tools.Read({})); " +
                    "const result = await tools.Read({}); text(typeof result); text(JSON.parse(result).count);",
                setOf("Read"),
            )
            val call = (cell.advance() as CodeModeStep.Calls).calls.single()
            val next = cell.advance(listOf(CodeModeResult(call.id, "accepted"))) as CodeModeStep.Calls
            val result = cell.advance(
                listOf(CodeModeResult(next.calls.single().id, "{\"count\":7}")),
            ) as CodeModeStep.Completed
            assertEquals(null, result.error)
            assertEquals("accepted\nstring\n7", result.output)
        }
    }

    @Test
    fun `an explicitly typed delegate value reaches the native promise as an object`() = nativeProcessTest {
        NativeCodeModeRuntime().use { runtime ->
            val cell = runtime.startSession("typed-result", "text((await tools.Read({})).count);", setOf("Read"))
            val call = (cell.advance() as CodeModeStep.Calls).calls.single()
            val result = cell.advance(
                listOf(CodeModeResult(call.id, "legacy text", payload = buildJsonObject { put("count", 7) })),
            ) as CodeModeStep.Completed
            assertEquals(null, result.error)
            assertEquals("7", result.output)
        }
    }

    @Test
    fun `malformed client function input rejects its promise without issuing a callback`() = nativeProcessTest {
        NativeCodeModeRuntime().use { runtime ->
            val source = "try { await tools.Read('wrong'); } catch(e) { text(String(e)); }"
            val result = runtime.startSession("invalid-input", source, setOf("Read")).advance()
            assertEquals(
                "tool `Read` expects a JSON object for arguments",
                (result as CodeModeStep.Completed).output,
            )
        }
    }

    @Test
    fun `yielded cells retain configured capacity until their termination is acknowledged`() = nativeProcessTest {
        NativeCodeModeRuntime(
            limits = PoolLimits(memoryBudgetMb = NATIVE_TEST_MEMORY_MB),
            cellHeapMb = NATIVE_TEST_HEAP_MB,
        ).use { runtime ->
            val cell = runtime.startNativeSession(
                "capacity",
                "yield_control(); await new Promise(()=>{});",
                emptySet(),
                emptyMap(),
                NativeCodeModeOptions(),
            )
            assertTrue(cell.advance() is CodeModeStep.Yielded)
            val refused = try {
                runtime.startSession("capacity", "text('must not start');", emptySet())
                null
            } catch (failure: CodeModeCapacityException) {
                failure
            }
            assertNotNull(refused)
            assertTrue("1/1 live cells" in refused?.message.orEmpty())
            cell.terminate()
            val resumed = runtime.startSession("capacity", "text('after release');", emptySet()).advance()
            assertEquals("after release", (resumed as CodeModeStep.Completed).output)
        }
    }

    // GOOD TEST: it caught a real mistake (Nov 28 to Dec 28, 2026).
    @Test
    fun `a stale yield while a client tool runs is absorbed and preserves prefix output`() = nativeProcessTest {
        answeredAfterStaleYield("stale-yield-complete") { cell ->
            val completed = cell.observe(1) as CodeModeStep.Completed
            assertEquals(null, completed.error)
            assertEquals("before-tool\nafter-tool:tool-value", completed.output)
        }
    }

    @Test
    fun `a genuine post-callback timeout still yields with preserved prefix output`() = nativeProcessTest {
        answeredAfterStaleYield("stale-yield-still-running", " await new Promise(() => {});") { cell ->
            val running = cell.observe(1) as CodeModeStep.Yielded
            assertEquals(cell.cellId, running.cellId)
            assertEquals("before-tool\nafter-tool:tool-value", running.output)
            assertTrue((cell.terminate() as CodeModeStep.Completed).terminated)
        }
    }

    // GOOD TEST: it caught a real mistake (Nov 28 to Dec 28, 2026).
    @Test
    fun `an explicit yield after the callback is not mistaken for an expired observation`() = nativeProcessTest {
        NativeCodeModeRuntime().use { runtime ->
            val cell = runtime.startSession(
                "explicit-after-tool",
                "text(await tools.Read({})); yield_control(); text('after-yield');",
                setOf("Read"),
            )
            val call = (cell.advance() as CodeModeStep.Calls).calls.single()
            val yielded = cell.advance(listOf(CodeModeResult(call.id, "before-yield"))) as CodeModeStep.Yielded
            assertEquals("before-yield", yielded.output)
            assertEquals("after-yield", (cell.advance() as CodeModeStep.Completed).output)
        }
    }

    @Test
    fun `an expired observation preserves typed output through a second callback`() = nativeProcessTest {
        val finished = ExecutionFinished()
        NativeCodeModeRuntime(traceExporter = finished).use { runtime ->
            val cell = runtime.startNativeSession(
                "stale-yield-chain",
                "image('data:image/png;base64,YQ=='); text(await tools.Read({})); text(await tools.Edit({}));",
                setOf("Read", "Edit"),
                emptyMap(),
                NativeCodeModeOptions(),
            )
            val read = (cell.advance() as CodeModeStep.Calls).calls.single()
            finished.whileCallbackPending(cell)
            cell.submitResults(listOf(CodeModeResult(read.id, "one")))
            val edit = (cell.observe(1) as CodeModeStep.Calls).calls.single()
            assertEquals("Edit", edit.name)
            cell.submitResults(listOf(CodeModeResult(edit.id, "two")))
            val done = cell.observe(NATIVE_TEST_WAIT_MS) as CodeModeStep.Completed
            assertEquals("one\ntwo", done.output)
            assertEquals("data:image/png;base64,YQ==", done.content.first()["image_url"]?.toString()?.trim('"'))
            assertEquals(3, done.content.size)
        }
    }

    /** A script whose first observation expired while its Read was pending, and which then got "tool-value". */
    private suspend fun answeredAfterStaleYield(
        sessionKey: String,
        afterAnswer: String = "",
        check: suspend (NativeCodeModeCell) -> Unit,
    ) {
        val finished = ExecutionFinished()
        NativeCodeModeRuntime(traceExporter = finished).use { runtime ->
            val cell = runtime.startNativeSession(
                sessionKey,
                "text('before-tool'); const answer = await tools.Read({key:'slow'}); " +
                    "text('after-tool:' + answer);$afterAnswer",
                setOf("Read"),
                emptyMap(),
                NativeCodeModeOptions(),
            )
            val call = (cell.advance() as CodeModeStep.Calls).calls.single()
            finished.whileCallbackPending(cell)
            cell.submitResults(listOf(CodeModeResult(call.id, "tool-value")))
            check(cell)
        }
    }

    // Force the real host response after the tool is issued, not a race with first dispatch on a busy JVM.
    private suspend fun ExecutionFinished.whileCallbackPending(cell: NativeCodeModeCell) {
        cell.yieldObservation()
        ready.await()
    }
}

private const val NATIVE_TEST_WAIT_MS: Long = 1_000
private const val NATIVE_TEST_MEMORY_MB: Long = 224
private const val NATIVE_TEST_HEAP_MB: Int = 16
