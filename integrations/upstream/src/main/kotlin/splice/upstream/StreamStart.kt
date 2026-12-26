// PORT-OF: splice/spi/UpstreamClient.kt (StreamStart) @ 3879c4c — invariants unchanged. Failure-handling slice 4 took DnsBackoff: RetryEngine names every wait after a path that did not answer.
//
// THE CRITERION, so the split from TurnPorts.kt is legible rather than arbitrary: TurnPorts.kt
// holds the turn-path roles that CROSS A MODULE BOUNDARY (a dialect or :daemon-head wires them), and
// its header makes a point of what is deliberately not there. The handoff notification is the upstream
// POST's own vocabulary, so it gets its own declaration file rather than diluting that one's charter.
package splice.upstream

/**
 * Fired once the upstream stream is handed off — a 2xx arrived and the body is flowing.
 *
 * The moment matters more than the notification: it is the boundary after which a retry becomes a
 * RE-ISSUE, governed by RetryEngine's fresh-reissue budget and by [ClientFrameEmitted], rather than an
 * ordinary connect-phase attempt.
 */
public fun interface StreamStart {
    public operator fun invoke()
}
