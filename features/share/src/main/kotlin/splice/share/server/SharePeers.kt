// NEW: peers on the tailnet (docs/specs/door-network.md, "7. Peers on the tailnet", Dec 21, 2026). Peer messaging, as
// the share listener reaches it: a session on another machine of this machine's Tailscale owner sends one of this
// machine's sessions a message, and reads which sessions it may address. The listener has already admitted the caller
// (TailnetOwnerCheck) and names its machine as Tailscale does; the daemon's peer routes implement this, so delivery is
// the local one, and this module depends on nothing of them.
//
//   GET  /peers         the sessions here a caller may address: name, displayName, seat, alive, transport; and for
//                       a plain Claude Code session, name, sessionId, alive, transport and source "session"
//   POST /peers/send    {"from"?, "fromSession"?, "to", "text", "id"?, "pid"?, "procStart"?}: one message to one
//                       session here. When an earlier send of it may have arrived, all but the sender is under
//                       "unconfirmed" instead, which a splice from before this shape refuses as malformed (400)
//
// Dec 21, 2026 (docs/specs/door-network.md decision 8, addendum of Dec 21, 2026): `fromSession` is a plain Claude Code
// session's id, sent with its session name as `from`, for a sender that is no named peer.
package splice.share.server

import kotlinx.serialization.json.JsonObject

/** Peer messaging, as the share listener reaches it. Each answer is the status and JSON body the local peer routes
 *  answer with: `{"msgId","status","to":{...}}`, `{"error"}`, or `{"status":"unavailable","reason"}`. */
public interface SharePeers {
    /** A message from a session on [machine], a machine of this machine's owner, as Tailscale names it. [body] is the
     *  request's JSON object, or null when it was not one. */
    public suspend fun send(machine: String, body: JsonObject?): SharePeerAnswer

    /** The sessions here a caller on [machine] may address, with nothing a caller could act on beyond a name. */
    public suspend fun list(machine: String): SharePeerAnswer
}

/** One answer of the peer routes: its [status], its JSON [body], and the `Retry-After` seconds a 429 carries. */
public data class SharePeerAnswer(val status: Int, val body: JsonObject, val retryAfter: Long? = null)
