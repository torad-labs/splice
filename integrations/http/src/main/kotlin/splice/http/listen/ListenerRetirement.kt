package splice.http.listen

import io.netty.channel.ChannelFuture
import splice.core.util.HandledFailures
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap

/** The longest a pause waits for the event loop to take the listener out of its epoll set. */
private const val PAUSE_WAIT_MS = 2_000L

/** Fails unless a listener's deregistration completed: until then its engine still accepts connections. */
internal class ListenerDetach {
    fun await(future: ChannelFuture) {
        check(future.awaitUninterruptibly(PAUSE_WAIT_MS)) { "inherited listener did not detach in time" }
        check(future.isSuccess) { "inherited listener deregistration failed: ${future.cause()}" }
    }
}

/** Netty's epoll cancellation can log a failed EPOLL_CTL_DEL and still complete deregistration successfully.
 *  After starts have been fenced, /proc is the authority for every old parent, including ones whose engine closed. */
internal class ListenerRetirement(private val listeners: Map<String, Int>) {
    private val closing = ConcurrentHashMap.newKeySet<ChannelFuture>()
    private val proc = Path.of("/proc/self")
    private val detach = ListenerDetach()

    fun track(future: ChannelFuture) {
        closing.add(future)
        future.addListener { if (it.isSuccess) closing.remove(future) }
    }

    fun requireDetached() {
        closing.forEach(detach::await)
        val wanted = listeners.values.toSet()
        val attached = Files.list(proc.resolve("fd")).use { descriptors ->
            descriptors.iterator().asSequence().flatMap { registered(it, wanted).asSequence() }.toSet()
        }
        check(attached.isEmpty()) {
            "inherited listeners remain attached: ${listeners.filterValues { it in attached }.keys.joinToString()}"
        }
    }

    private fun registered(descriptor: Path, wanted: Set<Int>): Set<Int> {
        if (!isEventPoll(descriptor)) return emptySet()
        return try {
            Files.newBufferedReader(proc.resolve("fdinfo").resolve(descriptor.fileName)).use { reader ->
                reader.lineSequence().filter { it.startsWith("tfd:") }
                    .map { it.substringAfter(':').trimStart().substringBefore(' ').toInt() }
                    .filter { it in wanted }.toSet()
            }
        } catch (failure: NoSuchFileException) {
            // Missing fdinfo is evidence only if that eventpoll descriptor really closed.
            if (isEventPoll(descriptor)) throw failure
            emptySet()
        }
    }

    private fun isEventPoll(descriptor: Path): Boolean = try {
        Files.readSymbolicLink(descriptor).toString() == "anon_inode:[eventpoll]"
    } catch (failure: NoSuchFileException) {
        HandledFailures.record("http.listenerRetirement.readEventPollLink", failure)
        false
    }
}
