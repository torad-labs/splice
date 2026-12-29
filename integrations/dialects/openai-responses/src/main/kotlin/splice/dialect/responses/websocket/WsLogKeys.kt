// PORT-OF: WsUpstream.kt @ 81ff23c — invariants: logKey stays a short stable digest, never the raw
// key, in every log line this transport writes.
package splice.dialect.responses.websocket

/** The operator-facing key form. The connection key deliberately concatenates the CHAIN key
 *  (the client's session id + conversation identity — raw client-derived text) with the header
 *  digest, and six log sites here once interpolated it verbatim into daemon.log (review of #72). The
 *  runner, the prefill and the transport share this one short stable digest: enough to correlate
 *  every line for one connection, nothing recoverable. */
internal class WsLogKeys {
    internal fun logKey(key: String): String = "ws-" + Integer.toHexString(key.hashCode())
}
