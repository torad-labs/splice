// NEW: ChatGPT (Splice). The ChatGPT app as a caller of the gateway: its own key and its own words. The app runs
// Codex, so what it sends is an OpenAI Responses request and the list it reads is Codex's (ResponsesDoor); its key
// opens those two and nothing else.
//
// Never shut: the app is opened on purpose by `splice launch chatgpt-desktop`, on a home of its own, and no switch
// of Claude Desktop's is its to obey. It names no model to start on, so a new thread starts on the first model of the
// list as the gateway orders it. Its turns are rowed as the terminal's are, which is how every caller that is not
// Claude Desktop is rowed today (another machine's, a team's): a door name of its own needs a third bit in the
// usage rows.
package splice.desktop.chatgpt

import splice.core.turn.TERMINAL_DOOR
import splice.desktop.DoorCaller
import splice.desktop.catalog.DesktopLineup
import splice.http.RefusalVoice

public class ChatGptCaller(private val key: ChatGptKey) :
    DoorCaller(RefusalVoice(CHATGPT_ERROR_PREFIX), TERMINAL_DOOR) {
    override fun presents(header: String?): Boolean = key.matchesBearer(header)

    override fun closed(): String? = null

    override fun default(lineup: DesktopLineup): String? = null

    override val noHead: String =
        "no account is signed in, so the gateway serves no model; `splice status` lists the providers and their logins"

    override val notInDoor: String =
        "is not served by the Splice gateway; the app's model picker lists the models it serves"

    override val notOverMessages: String =
        "the ChatGPT app's key opens the gateway's Responses route and its model list only; " +
            "`splice launch claude` starts Claude Code on the gateway"
}

// What a refusal the gateway answers the ChatGPT app's key with starts with, where it answers in the caller's voice.
private const val CHATGPT_ERROR_PREFIX = "splice gateway: "
