// NEW: the harness's rounds and the provider's on one turn (docs/specs/harness.md, decision 12, Code mode). A turn had
// one wrapper around its rounds, and a provider's own (Codex code mode) won it: a tool splice answers was offered to
// the model and never answered. Here the harness's rounds run outside the provider's. Each request the harness sends
// goes through the wrapper the provider made for that request, so a script's call of a tool splice answers ends the
// provider's step as a client's tool call would, the harness answers it, and the request built with its result
// resumes the script through that request's own wrapper.
package splice.head.round

import splice.core.perf.TurnPerf
import splice.upstream.InterceptedRoundPost
import splice.upstream.PostingTurnRow
import splice.upstream.ReanchorRound
import splice.upstream.RedirectableRoundPost
import splice.upstream.RoundBody
import splice.upstream.RoundBodyInterceptor
import splice.upstream.RoundBodyPost
import splice.upstream.RoundInterceptor
import splice.upstream.RoundResult
import splice.upstream.sse.WireSink

/** The wrapper the provider made for the request a turn sends now: the one its first request was built with, then the
 *  one each later request the harness builds comes with. Null where the provider wraps none of that request's rounds. */
internal class ProvidedRounds(first: RoundInterceptor?) {
    @Volatile var current: RoundInterceptor? = first
}

/** [harness]'s rounds, each of whose requests passes through [provided]'s wrapper of the moment. */
internal class HarnessOverProvider(
    private val harness: RoundInterceptor,
    private val provided: ProvidedRounds,
) : RoundInterceptor, RoundBodyInterceptor {
    override fun resumesSource(): Boolean = provided.current?.resumesSource() == true

    override fun reanchor(round: ReanchorRound) {
        harness.reanchor(round)
        provided.current?.reanchor(round)
    }

    override suspend fun intercept(bodyJson: String, sink: WireSink, postRound: InterceptedRoundPost): RoundResult =
        intercept(RoundBody.Text(bodyJson), sink, postRound)

    override suspend fun intercept(body: RoundBody, sink: WireSink, postRound: InterceptedRoundPost): RoundResult {
        val through = ThroughProvider(provided, postRound, sink)
        return if (harness is RoundBodyInterceptor) {
            harness.intercept(body, sink, through)
        } else {
            harness.intercept(body.text, sink, through)
        }
    }
}

/** The post the harness's rounds are handed: [post], through the provider's wrapper where the request has one. A
 *  request sent with no sink of its own goes into [client], the turn's. */
private class ThroughProvider(
    private val provided: ProvidedRounds,
    private val post: InterceptedRoundPost,
    private val client: WireSink,
) : RedirectableRoundPost, RoundBodyPost {
    override val perf: TurnPerf? get() = post.perf

    override val postingRow: PostingTurnRow? get() = (post as? RedirectableRoundPost)?.postingRow

    override suspend fun invoke(bodyJson: String): RoundResult = post(RoundBody.Text(bodyJson))

    override suspend fun into(bodyJson: String, sink: WireSink): RoundResult = postInto(RoundBody.Text(bodyJson), sink)

    override suspend fun post(body: RoundBody): RoundResult {
        val inner = provided.current
        return when {
            inner != null -> wrapped(inner, body, client)
            post is RoundBodyPost -> post.post(body)
            else -> post(body.text)
        }
    }

    override suspend fun postInto(body: RoundBody, sink: WireSink): RoundResult {
        val inner = provided.current
        return when {
            inner != null -> wrapped(inner, body, sink)
            post is RoundBodyPost -> post.postInto(body, sink)
            post is RedirectableRoundPost -> post.into(body.text, sink)
            else -> post(body.text)
        }
    }

    /** [inner]'s rounds of [body], written into [sink]: a wrapper that posts without naming a sink still writes
     *  there, so what the harness hides from the client stays hidden. */
    private suspend fun wrapped(inner: RoundInterceptor, body: RoundBody, sink: WireSink): RoundResult {
        val into = if (sink === client) post else PostInto(post, sink)
        return if (inner is RoundBodyInterceptor) {
            inner.intercept(body, sink, into)
        } else {
            inner.intercept(body.text, sink, into)
        }
    }
}

/** [post], with [sink] as the sink of a request sent without one. */
private class PostInto(
    private val post: InterceptedRoundPost,
    private val sink: WireSink,
) : RedirectableRoundPost, RoundBodyPost {
    override val perf: TurnPerf? get() = post.perf

    override val postingRow: PostingTurnRow? get() = (post as? RedirectableRoundPost)?.postingRow

    override suspend fun invoke(bodyJson: String): RoundResult = postInto(RoundBody.Text(bodyJson), sink)

    override suspend fun into(bodyJson: String, sink: WireSink): RoundResult = postInto(RoundBody.Text(bodyJson), sink)

    override suspend fun post(body: RoundBody): RoundResult = postInto(body, sink)

    override suspend fun postInto(body: RoundBody, sink: WireSink): RoundResult = when (post) {
        is RoundBodyPost -> post.postInto(body, sink)
        is RedirectableRoundPost -> post.into(body.text, sink)
        else -> post(body.text)
    }
}
