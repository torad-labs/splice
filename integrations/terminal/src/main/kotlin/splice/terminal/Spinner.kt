// NEW: one-line spinner for the CLI prompt toolkit (cli-wizard CW-2).
package splice.terminal

import splice.core.terminal.GREEN
import splice.core.terminal.RED
import splice.core.terminal.RESET
import java.util.Timer
import java.util.TimerTask

/** Starts the spinner's ticks; closing the handle stops them. */
public fun interface PulseScheduler {
    public fun start(onPulse: PulseTick): AutoCloseable
}

internal class TimerPulseScheduler(
    private val periodMs: Long = PULSE_MS,
) : PulseScheduler {
    override fun start(onPulse: PulseTick): AutoCloseable {
        val timer = Timer("splice-spinner", true)
        timer.schedule(
            object : TimerTask() {
                override fun run() = onPulse()
            },
            periodMs,
            periodMs,
        )
        return AutoCloseable { timer.cancel() }
    }
}

/** A one-line spinner; with no terminal it prints only the final line. A tick runs on the scheduler's thread, so each
 *  change is made and drawn whole under one lock, and none is drawn over the final line. */
public class Spinner(
    private val out: Appendable = System.out,
    private val tty: Boolean = System.console() != null,
    private val scheduler: PulseScheduler = TimerPulseScheduler(),
) {
    private val frames = listOf(
        "⠋", "⠙", "⠹", "⠸", "⠼",
        "⠴", "⠦", "⠧", "⠇", "⠏",
    )
    private var message = ""
    private var frame = 0
    private var running = false
    private var pulses: AutoCloseable? = null

    @Synchronized
    public fun start(message: String) {
        this.message = message
        if (!tty) return
        pulses?.close()
        running = true
        frame = 0
        redraw()
        pulses = scheduler.start { pulse() }
    }

    @Synchronized
    public fun update(message: String) {
        this.message = message
        if (tty && running) redraw()
    }

    /** The step succeeded: the line ends with a green check. */
    public fun stop(finalMessage: String) {
        finish(GREEN + CHECK, finalMessage)
    }

    /** The step failed: a red cross, so a failure never reads as done. */
    public fun fail(finalMessage: String) {
        finish(RED + CROSS, finalMessage)
    }

    @Synchronized
    private fun finish(mark: String, finalMessage: String) {
        running = false
        pulses?.close()
        pulses = null
        if (!tty) {
            out.append(finalMessage).append('\n')
            return
        }
        out.append(ERASE)
        out.append(mark).append(RESET)
        out.append(' ').append(finalMessage).append('\n')
    }

    @Synchronized
    internal fun pulse() {
        if (!running || !tty) return
        frame = (frame + 1) % frames.size
        redraw()
    }

    private fun redraw() {
        out.append(ERASE).append(frames[frame]).append(' ').append(message)
    }
}

private const val PULSE_MS = 80L
private const val CHECK = "✓"
private const val CROSS = "✗"
private const val ERASE = "\r\u001B[2K"
