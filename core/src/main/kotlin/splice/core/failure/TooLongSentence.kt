// NEW: the second sentence of a line that says a request is too long. It says the request's own size beside the
// window of the model it asked, then the models its caller could ask instead, so a person can pick one and send again.
package splice.core.failure

/** A model a caller could ask this gateway for in place of the one it asked: the [model] id its client names it by
 *  and the [windowTokens] it holds. */
public data class ModelRoom(val model: String, val windowTokens: Long)

/** The other models the caller of one request could ask for. Most turns end without a line that names them, so the
 *  list is read only when one does. */
public fun interface OtherModels {
    public fun rooms(): List<ModelRoom>
}

/** What is known of a request that was too long: its input [tokens], [estimated] where splice measured them and exact
 *  where the provider stated them, and the [windowTokens] of the model it asked. */
internal data class RequestSize(val tokens: Long?, val estimated: Boolean, val windowTokens: Long?)

// why: a line has room for a few names beside two sizes.
private const val MOST_MODELS = 3

/** Says a too-long request's sizes and the models that hold it, in one sentence that fits the line. */
internal class TooLongSentence(private val spoken: Spoken) {
    /** What follows [what], the line's first sentence, on a request [head]'s model could not hold: [size], then as
     *  many of [rooms] as the line has room for, largest first. Nothing where no size is known. */
    fun next(what: String, head: String, size: RequestSize, rooms: List<ModelRoom>): Next {
        val sizes = sizes(head, size) ?: return Next.None
        val names = holding(size, rooms)
        val room = MAX_LINE - SPLICE_PREFIX.length - what.length - SENTENCE_BREAK
        val fitted = (names.size downTo 1)
            .map { count -> "$sizes${switch(size, names.take(count))}." }
            .firstOrNull { it.length <= room }
        return Next.Then(fitted ?: "$sizes.")
    }

    /** The sizes as a sentence without its period. A request that is not over the window was refused for the room the
     *  answer needs, so the window is said as holding both. */
    private fun sizes(head: String, size: RequestSize): String? {
        val tokens = size.tokens?.takeIf { it > 0 }
        val window = size.windowTokens?.takeIf { it > 0 }
        val held = window?.let(spoken::tokens)
        if (tokens == null) return held?.let { "Its model holds $it tokens" }
        val said = "It is ${if (size.estimated) "about " else ""}${spoken.tokens(tokens)} tokens"
        return when {
            window == null -> said
            tokens > window -> "$said and $head's model holds $held"
            else -> "$said, and $head's model holds $held including its answer"
        }
    }

    /** The models that hold more than the request and more than the model it asked, largest first, as a line may
     *  repeat them. */
    private fun holding(size: RequestSize, rooms: List<ModelRoom>): List<String> {
        val most = listOfNotNull(size.tokens, size.windowTokens).maxOrNull() ?: return emptyList()
        return rooms.filter { it.windowTokens > most && spoken.model(it.model) == it.model }
            .sortedByDescending { it.windowTokens }
            .map { "`${it.model}`" }
            .distinct()
            .take(MOST_MODELS)
    }

    private fun switch(size: RequestSize, names: List<String>): String =
        if (size.tokens?.takeIf { it > 0 } == null) {
            ", and ${spoken.list(names)} ${if (names.size == 1) "holds" else "hold"} more"
        } else {
            ", so switch to ${spoken.list(names, "or")}"
        }
}

// why: the period that ends the first sentence and the space before the second.
private const val SENTENCE_BREAK = 2
