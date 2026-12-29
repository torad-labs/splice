// What a test of the live turns of a real codex head needs beside the head: the control plane's routes over that head's
// own registry, and the client whose turns it lists.
package splice.head

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.defaultRequest
import io.ktor.client.request.bearerAuth
import splice.head.turn.LiveTurns
import splice.head.turn.LiveTurnsByHead
import splice.head.turn.LiveTurnsRoutes
import splice.head.turn.LiveTurnsSource

/** The live-turn routes wired to [turns] the way the control plane wires them, over one head named codex. */
internal fun codexLiveRoutes(turns: LiveTurns): LiveTurnsRoutes = LiveTurnsRoutes(
    heads = TurnsHeadLookup { name ->
        if (name == "codex") listOf(TurnsHead("codex", NoCompaction)) else emptyList()
    },
    registry = LiveTurnsSource { LiveTurnsByHead().apply { put("codex", turns) } },
)

/** A client a launched session's key signs in, which reads a refusal as an answer. The caller closes it. */
internal fun sessionClient(): HttpClient = HttpClient(CIO) {
    defaultRequest { bearerAuth("test-inference-token") }
    expectSuccess = false
}
