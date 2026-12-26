package splice.share.relay

import splice.core.util.LogSink
import splice.http.relay.HttpTurnRelay
import splice.http.relay.RelaySpeaker
import splice.storage.config.TurnKey
import splice.upstream.Waiter

/** Bind the daemon's key without exposing it to a listener. */
public class AuthenticatedRelay(private val turnKey: TurnKey) {
    public fun open(machine: String, log: LogSink, speaker: RelaySpeaker, waiter: Waiter): HttpTurnRelay =
        ShareRelay(turnKey, machine, log, speaker, RelayClock(waiter))
}
