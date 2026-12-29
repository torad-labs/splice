package splice.codemode.bridge.clientscripts

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import splice.codemode.bridge.CodeModeInterruptedCell
import splice.codemode.bridge.stream.CodeModeArgumentException
import splice.codemode.bridge.stream.CodeModeHeldNativeCell
import splice.codemode.bridge.stream.interrupt.CodeModeNativeInterrupts
import splice.core.util.ElapsedClock
import splice.core.util.LogSink
import splice.core.util.SafeFailureText
import splice.upstream.Waiter
import splice.upstream.codemode.CodeModeStep
import splice.upstream.codemode.NATIVE_POST_CALLBACK_MIN_OBSERVE_MS
import splice.upstream.codemode.NativeCodeModeCell
import splice.upstream.codemode.ProcessWaiter
import splice.upstream.failure.CodeModeCapacityException
import splice.upstream.failure.CodeModeStartException
import splice.upstream.failure.CodeModeToolException
import java.io.IOException
import kotlin.time.Duration.Companion.minutes

/** Moves one run along: starts its script, observes it up to its next tool calls or its end, and hands results in. */
internal class ClientScriptDriver(
    private val engine: ClientScriptEngine,
    private val answers: ClientScriptAnswers,
    private val clock: ElapsedClock,
    private val log: LogSink,
    private val waiter: Waiter = ProcessWaiter(),
) {
    suspend fun next(run: ClientScriptRun, have: List<String>): ClientScriptStep {
        run.done?.let { return ClientScriptStep(done = it) }
        val lost = run.undelivered(have)
        if (lost.isNotEmpty()) return ClientScriptStep(calls = lost)
        return advanceOrReport(run)
    }

    private suspend fun advanceOrReport(run: ClientScriptRun): ClientScriptStep {
        return try {
            advance(run)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: CodeModeToolException) {
            answers.say(run, error.diagnostic)
        } catch (error: CodeModeCapacityException) {
            if (run.cell != null) throw error
            // Admission failed before dispatch. Return a pending step to the same mod. A different
            // run can now release a slot and Stop stays independent of this reader.
            run.awaitingSlot = true
            waiter.wait(ADMISSION_RETRY_MS)
            ClientScriptStep(done = run.done)
        } catch (error: CodeModeStartException) {
            note(run, "did not start", error)
            answers.say(run, NOT_STARTED)
        } catch (error: IOException) {
            note(run, "ended", error)
            answers.say(run, ENGINE_STOPPED)
        } catch (error: CodeModeArgumentException) {
            // SAFE-RENDER-EXEMPT[2026-12-29]: it says what is wrong with the model's own call, to that model.
            answers.say(run, error.message.orEmpty())
        } catch (error: IllegalArgumentException) {
            note(run, "ended", error)
            answers.say(run, ENGINE_STOPPED)
        }
    }

    private suspend fun advance(run: ClientScriptRun): ClientScriptStep {
        // A client that leaves while its script starts must not lose the cell that did start.
        val cell = run.cell?.engine ?: withContext(NonCancellable) { start(run) }
        return if (cell == null) ClientScriptStep(done = run.done.orEmpty()) else observe(run, cell)
    }

    suspend fun submit(run: ClientScriptRun, given: List<ClientScriptResult>): ClientScriptStep {
        val ready = given.mapNotNull { result ->
            val answer = run.context.results.read(result, run.turn)
            answer.value.takeIf { run.answered(answer) }
        }
        val cell = run.cell?.engine?.takeIf { run.done == null }
        if (cell != null && ready.isNotEmpty()) {
            run.observeAgain(clock())
            try {
                cell.submitResults(ready)
            } catch (error: IOException) {
                // The client will not send these results again, so the script can never finish. Closing its cell ends
                // the reader of an open step; without one the model is told here.
                note(run, "took no result", error)
                run.close()
                run.observing.withLock { if (run.done == null) answers.say(run, ENGINE_STOPPED) }
            }
        }
        return ClientScriptStep()
    }

    /** The person stopped the call: the script ends here and the client's own words are what the model reads. */
    suspend fun stop(run: ClientScriptRun): ClientScriptStep {
        run.stopped = true
        val cell = run.cell?.engine
        if (cell == null && run.awaitingSlot) run.done = ""
        if (cell != null && run.done.isNullOrEmpty()) {
            run.done = ""
            try {
                cell.terminate()
            } catch (error: IOException) {
                note(run, "had already ended", error)
            } finally {
                cell.close()
            }
        }
        return ClientScriptStep(done = "")
    }

    /** An operator ends every script of the conversation [owner]: those [reading] observes, whose model reads that
     *  they were terminated, and those nobody reads. One the engine could not end stays, for the next request. */
    suspend fun interrupt(owner: String, reading: List<ClientScriptRun>): List<CodeModeInterruptedCell> {
        reading.filter { it.awaitingSlot }.forEach { stop(it) }
        val cells = (reading.mapNotNull { it.cell } + engine.unread.of(owner)).mapNotNull { cell ->
            cell.engine?.let { CodeModeHeldNativeCell(it, cell.callId) }
        }
        val asked = CodeModeNativeInterrupts().interrupt(cells)
        for ((held, _, ended) in asked) {
            if (ended == null) continue
            // The engine answers an open reader too. That one finishes first, with what the script had printed.
            reading.firstOrNull { it.cell?.engine === held.cell }?.let { run ->
                run.observing.withLock { if (run.done == null) answers.finish(run, ended) }
            }
            // Last, since that reader may have met a yield and held the ended cell for a later wait.
            engine.unread.take(owner, held.cell.cellId)
        }
        return asked.map { it.result }
    }

    /** Nobody reads this run any more. One that finished keeps its cell where a later wait can find it. */
    fun abandon(run: ClientScriptRun) {
        if (run.done != null) return
        run.stopped = true
        run.done = ""
        run.close()
    }

    /** The cell this run reads, or null when the run has already ended. */
    private suspend fun start(run: ClientScriptRun): NativeCodeModeCell? {
        if (run.stopped) {
            run.done = ""
            return null
        }
        run.startedMs = clock()
        val invocation = engine.read(run)
        run.invocation = invocation
        run.observeAgain(run.startedMs)
        val cell = engine.open(run, invocation)
        run.cell = cell
        run.awaitingSlot = false
        val native = cell?.engine
        when {
            native == null ->
                answers.finish(run, CodeModeStep.Completed("", error = "exec cell ${invocation.cellId} not found"))
            // The person stopped the call while its script was starting.
            run.stopped -> stop(run)
            invocation.terminate -> answers.finish(run, native.terminate())
            else -> return native
        }
        return null
    }

    /** Observes until the script asks for something or ends, or until the client should ask again. */
    private suspend fun observe(run: ClientScriptRun, cell: NativeCodeModeCell): ClientScriptStep {
        val until = clock() + POLL.inWholeMilliseconds
        while (true) {
            val left = until - clock()
            if (left <= 0) return ClientScriptStep()
            val answered = run.answerCount()
            // Once the script has called a tool, a yield time near zero must not poll the engine without pause.
            val least = if (run.isBusySince(0)) NATIVE_POST_CALLBACK_MIN_OBSERVE_MS else 0L
            val window = maxOf(run.yieldsAtMs - clock(), least)
            val step = cell.observe(minOf(window, left))
            if (step is CodeModeStep.Yielded) {
                if (run.isBusySince(answered)) {
                    // The model asked to hear back by now, but a call still runs or has only just answered.
                    run.observeAgain(clock())
                } else if (window <= left) {
                    return answers.finish(run, step)
                }
                run.keep(step)
            } else {
                given(run, step)?.let { return it }
            }
        }
    }

    /** What [step] tells the client, or null when it tells it nothing yet. */
    private fun given(run: ClientScriptRun, step: CodeModeStep): ClientScriptStep? = when (step) {
        is CodeModeStep.Calls -> {
            val calls = step.calls.map { ClientScriptCall(it.id, it.name, it.arguments) }
            run.issued(calls)
            ClientScriptStep(calls = calls)
        }
        is CodeModeStep.Notified -> {
            run.notified(step.text)
            null
        }
        is CodeModeStep.WaitingForResults -> ClientScriptStep()
        is CodeModeStep.Completed, is CodeModeStep.Yielded -> answers.finish(run, step)
    }

    private fun note(run: ClientScriptRun, what: String, error: Exception) {
        log("[code-mode] client script ${run.call.callId} $what: ${SafeFailureText.render(error)}\n")
    }
}

// why: under the ten minutes Claude Code lets a mod's request take, with room for a loaded machine; the mod asks again.
private val POLL = 4.minutes

// Bound retry traffic while the native pool is full without tying up the client's long poll.
private const val ADMISSION_RETRY_MS = 250L
private const val NOT_STARTED = "Script failed\nThe script engine could not start, so none of the script ran."
private const val ENGINE_STOPPED =
    "Script failed\nThe script engine stopped before the script finished. Steps it had already taken stand, values " +
        "saved with store() are lost, and the script was not run again."
