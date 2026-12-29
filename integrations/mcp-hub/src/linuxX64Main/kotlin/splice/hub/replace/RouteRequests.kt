package splice.hub.replace

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import splice.hub.http.Rpc
import splice.hub.http.UNAVAILABLE
import splice.hub.io.Clock
import splice.hub.lifecycle.Daemon
import splice.hub.lifecycle.Timers

/** The front's questions to the daemon, each asked again while the daemon cannot be reached, for as long as its budget
 *  lasts. A budget of [ASKED_ONCE] never repeats the question. */
internal class RouteRequests(private val daemon: Daemon, private val timers: Timers, private val clock: Clock) {
    /** Asks about [route]'s server and launch, with [extra] added to the body. */
    fun ask(
        route: Route,
        path: String,
        budget: Long,
        extra: JsonObject = JsonObject(emptyMap()),
        then: (Int, String) -> Unit,
    ) {
        val body = buildJsonObject {
            put(SERVER, route.server)
            put(LAUNCH, route.launch)
            extra.forEach { (key, value) -> put(key, value) }
        }
        post(path, body, budget, then)
    }

    fun post(path: String, body: JsonObject, budget: Long, then: (Int, String) -> Unit) =
        send(path, Rpc.encode(body), clock.now() + budget, then)

    private fun send(path: String, body: String, until: Long, then: (Int, String) -> Unit) {
        daemon.call(path, body) { status, text ->
            val unreachable = status == 0 || status == UNAVAILABLE
            if (unreachable && clock.now() < until) {
                timers.at(clock.now() + RETRY) { send(path, body, until, then) }
            } else {
                then(status, text)
            }
        }
    }
}

/** The budget of a request that must not be replayed when its answer is lost. */
internal const val ASKED_ONCE = 0L
