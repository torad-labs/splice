package splice.desktop

import splice.core.util.LogSink
import splice.core.util.SafeFailureText
import java.util.concurrent.ConcurrentHashMap

/** The door's failures at every beat or read, each said to [log] once: a publication or a beat's check that fails the
 *  same way each time is one line, and a success clears it, so the next failure is said again. */
public class FailureSaidOnce(private val log: LogSink) {
    /** The last failure said under each name. */
    private val failing = ConcurrentHashMap<String, String>()

    /** [outcome]'s failure, said under [what] when it is not the one said there last. */
    public fun said(what: String, outcome: Result<Unit>) {
        val failure = outcome.exceptionOrNull()
        if (failure == null) {
            failing.remove(what)
            return
        }
        val why = SafeFailureText.render(failure)
        if (failing.put(what, why) != why) log("[models] $what: $why\n")
    }
}
