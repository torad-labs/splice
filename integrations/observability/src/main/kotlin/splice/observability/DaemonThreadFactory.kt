package splice.observability

import java.util.concurrent.Executors
import java.util.concurrent.ThreadFactory

/** Daemon threads all named [name]: an observability worker never holds the JVM open, and a thread dump names it. */
internal class DaemonThreadFactory(private val name: String) : ThreadFactory {
    private val platform = Executors.defaultThreadFactory()

    override fun newThread(action: Runnable): Thread = platform.newThread(action).apply {
        name = this@DaemonThreadFactory.name
        isDaemon = true
    }
}
