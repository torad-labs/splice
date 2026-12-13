package splice.app.control

import splice.app.provider.codex.HeadCodeModeControls
import splice.core.client.ForegroundToolActivity
import splice.head.TurnsHead
import splice.head.live.LiveReplies
import splice.head.turn.LiveTurnsByHead

/** Running turn capabilities are assigned before serving and read at request time. */
internal class ConsoleTurnPorts {
    internal var providerTraces: Map<String, TurnsHead> = emptyMap()

    /** Explicit conversation interruption reaches the provider assembly's live bridges. */
    internal var codeMode: HeadCodeModeControls? = null

    /** Optional local tool callbacks retain the existing unknown or stale session policy when unwired. */
    internal var foreground: ForegroundToolActivity? = null

    /** The same live registry HeadServerFactory fills; an unwired route reports a named 503. */
    internal var live: LiveTurnsByHead? = null

    /** reply-stream: the same hub every head taps (ConsoleEventPublisher.replies); GET /api/sessions/{id}/live reads it. */
    internal var replies: LiveReplies? = null
}
