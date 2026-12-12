package splice.http.ingress

import io.ktor.server.application.ApplicationCall
import java.util.concurrent.atomic.AtomicInteger

/** A route's calls, including replies Netty is still writing after the handler returned. */
public class IngressCalls {
    private val active = AtomicInteger()

    public val count: Int get() = active.get()

    /** The ingress owns completion until both the application and the socket are done. A listener without
     *  [HeapIngress] owns its own transport drain, so only the handler counts here. */
    public inline fun track(call: ApplicationCall, serve: () -> Unit) {
        val ownedByIngress = begin(call)
        try {
            serve()
        } finally {
            if (!ownedByIngress) finished()
        }
    }

    @PublishedApi
    internal fun begin(call: ApplicationCall): Boolean {
        active.incrementAndGet()
        val request = call.attributes.getOrNull(IngressLeases.key) ?: return false
        request.calls = this
        return true
    }

    @PublishedApi
    internal fun finished() {
        active.decrementAndGet()
    }
}
