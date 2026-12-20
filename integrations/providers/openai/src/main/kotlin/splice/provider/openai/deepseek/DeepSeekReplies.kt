package splice.provider.openai.deepseek

import splice.core.failure.AccountBlock
import splice.core.failure.FailureCause
import splice.core.failure.OwnerStep
import splice.core.wire.HttpStatus
import splice.upstream.failure.ERROR_EVENT
import splice.upstream.failure.ErrorMessage
import splice.upstream.failure.FailedEvent
import splice.upstream.failure.FailedReply
import splice.upstream.failure.OpenAiReplies
import splice.upstream.failure.ProviderDeviation

/** DeepSeek uses OpenAI's context wording on Messages. Its balance refusal (sometimes followed by a request
 *  ID) needs a top-up, not a rate-limit wait. Leave other billing errors to the standard reader. */
public object DeepSeekReplies : ProviderDeviation {
    override fun http(reply: FailedReply): FailureCause.Provider? = when {
        reply.status == HttpStatus.BAD_REQUEST -> statedOverflow(OpenAiReplies.http(reply))
        reply.status == HttpStatus.PAYMENT_REQUIRED &&
            ErrorMessage.of(reply.body)?.startsWith("Insufficient Balance", ignoreCase = true) == true ->
            FailureCause.Provider.Forbidden(
                ErrorMessage.said(reply.body),
                AccountBlock(OwnerStep.ADD_CREDIT, "platform.deepseek.com"),
            )
        else -> null
    }

    override fun event(event: FailedEvent): FailureCause.Provider.TooLong? =
        if (event.type == ERROR_EVENT) statedOverflow(OpenAiReplies.event(event)) else null

    private fun statedOverflow(cause: FailureCause.Provider): FailureCause.Provider.TooLong? =
        (cause as? FailureCause.Provider.TooLong)?.takeIf { it.limitTokens != null }
}
