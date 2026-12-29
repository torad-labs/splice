// NEW: a mode's handler that throws (modes/README.md, "The contract"): the model, or the route's caller, reads
// "mode <name> failed: <exception class>", with no message text, since a message can quote anything the mode held.
// Whatever it throws: a mode is code splice did not write, so every exception is the mode's own failure, and so are the
// two Errors its own code causes: a LinkageError (a mode built against another API) and a NotImplementedError (Kotlin's
// TODO()). Only a cancellation or any other Error goes on up. (Nov 21, 2026: this caught I/O, serialization and
// illegal-argument failures alone, so a handler that threw an IllegalStateException or a NullPointerException was not
// answered for, and the turn or the route failed with it.)
package splice.modeshost

import splice.core.util.Cancellables
import splice.core.util.HandledFailures
import splice.core.util.SafeFailureText

/** What a mode's handler came to: its value, or the sentence said of the exception it threw. */
internal sealed class ModeRun<out T> {
    data class Done<T>(public val value: T) : ModeRun<T>()

    data class Threw(public val said: String) : ModeRun<Nothing>()
}

/** One piece of a mode's own code: its handler answering a call or a route. */
internal fun interface ModeWork<T> {
    public fun run(): T
}

/** One piece of a suspending mode handler: its raw or streamed route answering a request. */
internal fun interface ModeSuspendWork<T> {
    public suspend fun run(): T
}

internal object ModeFailure {
    public fun <T> run(mode: String, work: ModeWork<T>): ModeRun<T> = caught({ failed(mode, it) }) { work.run() }

    public suspend fun <T> suspend(mode: String, work: ModeSuspendWork<T>): ModeRun<T> =
        caught({ failed(mode, it) }) { work.run() }

    public fun <T> hook(work: ModeWork<T>): ModeRun<T> = caught(::located) { work.run() }

    /** Records that a mode's own stream ended with [failure], naming the exception and where it was thrown, as every
     *  other failure of a mode is said: a message can quote anything the mode held, whatever the exception's type. */
    public fun recordStream(operation: String, failure: Throwable) {
        val withheld = IllegalStateException().apply { stackTrace = failure.stackTrace }
        HandledFailures.record("$operation (${located(failure)})", withheld)
    }

    /** [work]'s value, or what [says] makes of a failure that is the mode's own. */
    private inline fun <T> caught(says: (Throwable) -> String, work: () -> T): ModeRun<T> = try {
        Cancellables.runCatchingBestEffort { work() }.fold({ ModeRun.Done(it) }, { ModeRun.Threw(says(it)) })
    } catch (unlinked: LinkageError) {
        ModeRun.Threw(says(unlinked))
    } catch (unwritten: NotImplementedError) {
        ModeRun.Threw(says(unwritten))
    }

    private fun located(failure: Throwable): String = "${named(failure)}${SafeFailureText.anySite(failure)}"

    private fun failed(mode: String, failure: Throwable): String = "mode $mode failed: ${named(failure)}"

    // ast-grep-ignore: kt-no-reflection-in-production
    private fun named(failure: Throwable): String = failure.javaClass.simpleName.ifEmpty { "an exception" }
}
