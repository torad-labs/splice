// NEW: a process killed after a statement is dispatched but before its first effect never reruns the source.
package splice.codemode.bridge

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import splice.codemode.bridge.history.CodeModeUpstreamHistory
import splice.codemode.bridge.state.CodeModeStateJournal
import splice.codemode.bridge.state.save.CodeModeStateWrite
import splice.codemode.bridge.stream.CodeModeRoundInterceptor
import splice.codemode.bridge.stream.CodeModeRuntimeRun
import splice.core.index.WireBlockIndex
import splice.core.turn.GatewayCustomCall
import splice.core.turn.RoundHandoffs
import splice.core.turn.TurnOutcome
import splice.core.turn.Usage
import splice.core.util.JsonScalars
import splice.upstream.RoundResult
import splice.upstream.codemode.CodeModeCell
import splice.upstream.codemode.CodeModeResult
import splice.upstream.codemode.CodeModeRuntime
import splice.upstream.codemode.CodeModeStep
import splice.upstream.sse.WireSink
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.APPEND
import java.nio.file.StandardOpenOption.CREATE
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlin.time.Duration.Companion.hours

@Timeout(30)
class CodeModeDispatchCrashTest {
    @TempDir
    lateinit var dir: Path

    private val location get() = CodeModeStateLocation(dir.resolve("state"), dir.resolve("legacy.json"))

    @Test
    fun `an abrupt process kill after dispatch but before the first effect never reruns source`() = runBlocking {
        val effect = dir.resolve("synthetic-effect.txt")
        val dispatched = awaitDispatch(effect)
        assertTrue(dispatched.startsWith("DISPATCHED:"))
        assertTrue(Files.notExists(effect), "the first dispatched statement has not performed its effect")
        val journal = Files.list(location.dir).use { paths ->
            paths.filter { it.fileName.toString().endsWith(".jsonl") }.toList().single()
        }.toAbsolutePath().normalize()
        val saved = CodeModeStateJournal.read(journal, Json)
        assertTrue(saved.records.single { it.outerCallId == "crash-outer" }.dispatchStarted)
        val forced = Json.parseToJsonElement(dispatched.removePrefix("DISPATCHED:")).jsonArray
            .map { it.jsonObject }.filter { it["dispatch"] == JsonPrimitive(true) }.map { entry ->
                Path.of(checkNotNull(JsonScalars.str(entry, "journal"))) to
                    Path.of(checkNotNull(JsonScalars.str(entry, "forced")))
            }.filter { it.first == journal }.map { it.second }
        val appended = journal in forced
        val checkpoint = forced.any {
            it.parent == journal.parent && it.fileName.toString().startsWith(".code-mode") &&
                it.fileName.toString().endsWith(".tmp")
        } && journal.parent in forced
        assertTrue(appended || checkpoint, "the dispatched journal was not forced before its first effect: $dispatched")
        var starts = 0
        val runtime = object : CodeModeRuntime {
            override suspend fun start(
                source: String,
                tools: Set<String>,
                descriptions: Map<String, String>,
            ): CodeModeCell {
                starts++
                Files.writeString(effect, "rerun effect", CREATE, APPEND)
                return object : CodeModeCell {
                    override suspend fun advance(results: List<CodeModeResult>) = CodeModeStep.Completed("done")
                    override fun close() = Unit
                }
            }
            override fun close() = Unit
        }
        val manager = CodexCodeModeBridge(CodeModeBridgeConfig({ runtime }, location))
        try {
            manager.interceptor(crashTurn(), crashOuter(), disableParallel = false)
                .intercept(CRASH_BODY, QuietSink()) { RoundResult.Outcome(crashOutcome()) }
            assertEquals(0, starts, "dispatch without a client callback must still be durably no-rerun")
            assertTrue(Files.notExists(effect))
        } finally {
            manager.onHeadStop()
        }
    }

    private fun awaitDispatch(effect: Path): String {
        val errors = dir.resolve("synthetic-child-errors.txt")
        val child = ProcessBuilder(
            "${System.getProperty("java.home")}/bin/java",
            "-Xmx64m",
            "-cp",
            checkNotNull(System.getProperty("codex.testClasspath")),
            DispatchCrashProbe::class.java.name,
            dir.toString(),
            effect.toString(),
        ).redirectError(errors.toFile()).start()
        var dispatchedLine: String? = null
        var dispatchFailure: Throwable? = null
        val lineReader = CompletableFuture.supplyAsync { child.inputStream.bufferedReader().readLine() }
        try {
            dispatchedLine = lineReader.get(10, TimeUnit.SECONDS)
        } catch (failure: TimeoutException) {
            dispatchFailure = failure
        } catch (failure: ExecutionException) {
            dispatchFailure = failure.cause ?: failure
        } finally {
            child.destroyForcibly()
            assertTrue(child.waitFor(5, TimeUnit.SECONDS), "the owned synthetic child was not reaped")
        }
        if (dispatchFailure != null) {
            lineReader.cancel(true)
            throw AssertionError(
                "the synthetic child did not reach dispatch; stderr: ${Files.readString(errors)}",
                dispatchFailure,
            )
        }
        return checkNotNull(dispatchedLine) {
            "the synthetic child exited before dispatch; stderr: ${Files.readString(errors)}"
        }
    }

    /** Uses the production interceptor, driver and machine with the existing registry writer seam. */
    private class MeasuredBridge(config: CodeModeBridgeConfig, writer: CodeModeStateWrite) {
        private val json = Json { encodeDefaults = true }
        private val wire = CodexCodeModeWire(json, config.log)
        private val run = CodeModeRuntimeRun(config.runtimes)
        private val registry = CodexCodeModeRegistry(config, json, 1.hours, writer)
        private val validation = CodexCodeModeValidation(config)
        private val machine = CodexCodeModeMachine(config, registry, validation)
        private val driver =
            CodexCodeModeDriver(config, run, registry, wire, validation, machine, CodeModeUpstreamHistory(Json))
        private val resume = CodexCodeModeResume(registry, wire, validation, machine, driver)
        private val controller = CodexCodeModeTurn(registry, wire, driver, resume, machine, validation, config)

        fun interceptor(turn: CodexCodeModeBridge.Turn) =
            CodeModeRoundInterceptor(turn, null, false, wire, controller, driver.streams)

        fun stop() {
            driver.streams.stop()
            registry.onHeadStop()
            run.end()
        }
    }

    /** The parent kills this daemon-shaped process while its first runtime dispatch waits before an effect. */
    object DispatchCrashProbe {
        @JvmStatic
        fun main(args: Array<String>) = runBlocking<Unit> {
            val root = Path.of(args[0])
            val effect = Path.of(args[1])
            val forcedWrites = mutableListOf<JsonElement>()
            val runtime = object : CodeModeRuntime {
                override suspend fun start(
                    source: String,
                    tools: Set<String>,
                    descriptions: Map<String, String>,
                ): CodeModeCell {
                    println("DISPATCHED:${JsonArray(forcedWrites)}")
                    System.out.flush()
                    System.`in`.read()
                    Files.writeString(effect, "first effect", CREATE, APPEND)
                    return object : CodeModeCell {
                        override suspend fun advance(results: List<CodeModeResult>) = CodeModeStep.Completed("done")
                        override fun close() = Unit
                    }
                }
                override fun close() = Unit
            }
            val config = CodeModeBridgeConfig(
                { runtime },
                CodeModeStateLocation(root.resolve("state"), root.resolve("legacy.json")),
            )
            val manager = MeasuredBridge(
                config,
                CodeModeStateWrite { path, text ->
                    CodeModeStateJournal.write(path, text) { forcedPath, channel ->
                        channel.force(true)
                        val saved = CodeModeStateJournal.read(
                            if (Files.isDirectory(forcedPath)) path else forcedPath,
                            Json,
                        )
                        forcedWrites += buildJsonObject {
                            put("journal", path.toAbsolutePath().normalize().toString())
                            put("forced", forcedPath.toAbsolutePath().normalize().toString())
                            put("dispatch", saved.records.any { it.outerCallId == "crash-outer" && it.dispatchStarted })
                        }
                    }
                },
            )
            manager.interceptor(crashTurn()).intercept(CRASH_BODY, QuietSink()) { RoundResult.Outcome(crashOutcome()) }
        }
    }

    private companion object {
        fun crashTurn() = CodexCodeModeBridge.Turn("crash-session", "crash-conversation", "synthetic", setOf("Read"))
        const val CRASH_BODY = """{"input":[{"role":"developer","content":"synthetic crash point"}]}"""
        fun crashOuter() = GatewayCustomCall(
            "crash-outer",
            CODE_MODE_TOOL_NAME,
            "text(await tools.Read({}));",
            buildJsonObject {
                put("type", "custom_tool_call")
                put("call_id", "crash-outer")
                put("name", CODE_MODE_TOOL_NAME)
                put("input", "text(await tools.Read({}));")
            },
        )
        fun crashOutcome() = TurnOutcome.Success(
            false,
            false,
            Usage(),
            handoffs = RoundHandoffs(customCalls = listOf(crashOuter())),
        )
    }

    private class QuietSink : WireSink {
        override suspend fun openThinking(): WireBlockIndex = WireBlockIndex(0)
        override suspend fun thinkingDelta(index: WireBlockIndex, thinking: String) = Unit
        override suspend fun signatureDelta(index: WireBlockIndex, signature: String) = Unit
        override suspend fun openText(): WireBlockIndex = WireBlockIndex(0)
        override suspend fun textDelta(index: WireBlockIndex, text: String) = Unit
        override suspend fun openTool(id: String, name: String): WireBlockIndex = WireBlockIndex(1)
        override suspend fun inputJsonDelta(index: WireBlockIndex, partialJson: String) = Unit
        override suspend fun closeBlock(index: WireBlockIndex) = Unit
        override suspend fun closeAll() = Unit
        override suspend fun addTextBlock(text: String) = Unit
        override suspend fun addRedactedThinking(data: String) = Unit
    }
}
