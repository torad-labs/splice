// NEW: door-default (docs/specs/door-default.md, decision 3). The door admits two callers, Claude Desktop's Code tab
// and the terminal's `claude`, each by a key of its own, and each with its own switch, its own default model, its own
// window and its own words. The door tells them apart by the key a request presents, and from then on asks the caller.
package splice.desktop

import splice.desktop.catalog.DesktopLineup
import splice.desktop.record.DesktopLastTurn
import splice.desktop.record.DesktopPickerRow
import splice.http.RefusalVoice

public abstract class DoorCaller(
    /** How the door refuses this caller, in Anthropic's error shape, with its own prefix. */
    public val voice: RefusalVoice,
    /** What a turn's row names the door this caller's turns came through. */
    public val named: String,
) {
    internal val owner = RouteOwner.Local()

    /** Whether [header], a request's Authorization, presents this caller's key, compared in constant time. */
    public abstract fun presents(header: String?): Boolean

    /** Why the door refuses this caller now, with nothing sent upstream, or null while the door is open to it. */
    public abstract fun closed(): String?

    /** The selector a session of this caller's runs when it has named none, in [lineup]; null when there is none. */
    public abstract fun default(lineup: DesktopLineup): String?

    /** A window the caller's launch configuration suggests, not a reading from this request. */
    public open fun window(): Long? = null

    /** A window the caller's launch configuration suggests for [lineup], not a reading from this request. */
    public open fun window(lineup: DesktopLineup): Long? = window()

    /** What a turn is refused with while no provider is in the door. */
    public abstract val noHead: String

    /** What a model the door does not serve is refused with, after the model's name. */
    public abstract val notInDoor: String

    /** Whether a model of Anthropic's that a request names, in a session on no provider yet, runs on the provider that serves
     *  that model and is refused by name where none does (DoorRouting). */
    public open val runsNamedModels: Boolean = false

    /** Why the door refuses this caller on the routes Claude Code speaks (messages, token counts and the model list
     *  in Anthropic's shape); null for a caller that speaks them. A caller that speaks OpenAI Responses alone is
     *  answered at the gateway's Responses route and the model list in Codex's shape (ResponsesDoor). */
    public open val notOverMessages: String? = null

    /** A turn on its way to its provider, as the door sends it. Nothing by default. */
    public open fun sending(turn: DesktopLastTurn): Unit = Unit

    /** A turn or a count this caller asked, before it is routed. Nothing by default. */
    public open fun asked(ask: DoorAsk): Unit = Unit

    /** The door's model list, as Claude Desktop's app mode was answered it ([rows], id and label, in order), on the
     *  [revision] of splice's configuration the asking Desktop loaded. Nothing by default. */
    public open fun discovered(rows: List<DesktopPickerRow>, revision: String?): Unit = Unit
}
