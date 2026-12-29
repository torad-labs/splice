package splice.mods.events

/** What a mod can be told of an ordinary turn. */
internal object ModTurnEvents {
    val names = setOf(
        "turn.start",
        "request.send",
        "response.receive",
        "stream.event",
        "tool.call",
        "turn.complete",
    )
}
