package splice.head.observe

/** An Anthropic event stream of [events], each an event type and the JSON object of its fields beside `type`. */
internal fun nativeSse(vararg events: Pair<String, String>): String = events.joinToString("") { (type, fields) ->
    val tail = if (fields == "{}") "}" else ",${fields.drop(1)}"
    "event: $type\ndata: {\"type\":\"$type\"$tail\n\n"
}
