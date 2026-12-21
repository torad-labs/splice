package splice.app.control

import splice.app.provider.codex.HeadCodeModeControls
import splice.core.client.ForegroundToolActivity
import splice.head.TurnsHead
import splice.head.live.LiveReplies
import splice.head.turn.LiveTurnsByHead

internal interface ConsoleTurnPorts {
    val providerTraces: Map<String, TurnsHead>
    val codeMode: HeadCodeModeControls?
    val foreground: ForegroundToolActivity?
    val live: LiveTurnsByHead?
    val replies: LiveReplies?
}

internal data class ConsoleTurnPortsWiring(
    override val providerTraces: Map<String, TurnsHead>,
    override val codeMode: HeadCodeModeControls,
    override val foreground: ForegroundToolActivity,
    override val live: LiveTurnsByHead,
    override val replies: LiveReplies,
) : ConsoleTurnPorts
