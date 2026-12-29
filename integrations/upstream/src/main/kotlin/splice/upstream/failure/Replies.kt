// NEW: failure-handling slice 3 (2026-10-26). A provider's reader of its own failures: the foreign-key rule every API
// type shares, then the provider's declared deviation, then its API type's standard reader. Each provider composes its
// own in its wiring (Provider.replies), so a reply is read once, at its boundary, the same way for every head of one
// API type unless that head's provider declared otherwise (final-design.md sections 6, 7 and 12).
package splice.upstream.failure

import splice.core.failure.FailureCause
import splice.core.failure.LoginOwner
import splice.core.failure.ProviderError
import splice.core.failure.ProviderErrors
import splice.core.failure.ProviderWordsFilter
import splice.core.failure.ServerFault
import splice.core.turn.Usage
import splice.core.usage.PlanLimit
import splice.core.wire.HttpStatus
import splice.topology.ERROR_MESSAGES_WHOLE

/** [standard] reads what [deviation] does not claim. [whole]: the provider's table sets `error_messages = "whole"`
 *  (custom-provider, cp-errors), so each cause quotes the provider's own message as it wrote it, whatever its reader
 *  would have kept of it. A provider setting read where the words are taken, never a vendor check. */
public class Replies(
    private val standard: ReplyReader,
    private val deviation: ProviderDeviation? = null,
    private val whole: Boolean = false,
    /** custom-provider (cp-diagnostics): the provider whose last error each failed reply is recorded as. */
    private val provider: String? = null,
) {
    /** This reading, quoting the provider's own words whole when [words] says so. */
    public fun words(words: String?): Replies =
        if (words == ERROR_MESSAGES_WHOLE) Replies(standard, deviation, whole = true, provider) else this

    /** This reading, recording each failed reply as provider [key]'s last error (ProviderErrors). */
    public fun recording(key: String): Replies = Replies(standard, deviation, whole, key)

    public fun http(reply: FailedReply): FailureCause.Provider {
        val rawMessage = reply.providerMessage
        val maskedMessage = rawMessage?.let(reply.sent::mask)
        val fallback = maskedMessage ?: reply.sent.mask(reply.body)
        val rawCause = foreignKey(reply) ?: deviation?.http(reply) ?: standard.http(reply)
        val cause = redact(quoted(rawCause, fallback), reply.sent, rawMessage, maskedMessage)
        provider?.let { key ->
            val said = cause.said?.text ?: ProviderWordsFilter.of(fallback)?.text.orEmpty()
            ProviderErrors.record(key, ProviderError(reply.answeredAt, reply.status, said))
        }
        return cause
    }

    public fun event(event: FailedEvent): FailureCause.Provider =
        quoted(deviation?.event(event) ?: standard.event(event), ErrorMessage.inObject(event.payload))

    private fun quoted(cause: FailureCause.Provider, message: String?): FailureCause.Provider =
        if (whole) ProviderWordsFilter.whole(message)?.let(cause::saying) ?: cause else cause

    /** Ensures no exact sent credential survives in a client quote or named model, whatever shape the secret has. */
    private fun redact(
        cause: FailureCause.Provider,
        sent: SentKey,
        rawMessage: String?,
        maskedMessage: String?,
    ): FailureCause.Provider {
        val cleaned = if (cause is FailureCause.Provider.ModelMissing && sent.mask(cause.model) != cause.model) {
            cause.copy(model = "")
        } else {
            cause
        }
        val current = cleaned.said ?: return cleaned
        val maskedSaid = sent.mask(current.text)
        val messageChanged = rawMessage != null && maskedMessage != rawMessage
        if (!messageChanged && maskedSaid == current.text) return cleaned
        val source = if (messageChanged) maskedMessage else maskedSaid
        val replacement = if (whole) ProviderWordsFilter.whole(source) else ProviderWordsFilter.of(source)
        return cleaned.saying(replacement)
    }

    /** Whether this provider names [reply] a dead credential though its status is not 401 (ProviderDeviation). */
    public fun deadCredential(reply: FailedReply): Boolean = deviation?.deadCredential(reply) == true

    public fun planLimit(reply: FailedReply): PlanLimit? = deviation?.planLimit(reply) ?: standard.planLimit(reply)

    /** A round [model] completed, read for a cut its standard reads as a finished round: the provider's declared
     *  deviation alone names one (ProviderDeviation.completed), and null is a round finished whole. */
    public fun completed(model: String, usage: Usage): FailureCause.Provider? = deviation?.completed(model, usage)

    /**
     * V4-242: during the Codex outage of 2026-09-25 the provider answered 401 invalid_api_key naming a masked service
     * key (`sk-svcac…fvMA`) while the account had sent its own sign-in token. Any provider can fail its own check this
     * way, so the rule holds on every API type: a 401 whose body names masked keys, none of which the sent credential
     * can be, is the provider's own server error. The login stays in the pool and no key fragment reaches a line. A
     * body that names no masked key, and a forwarded client login splice never reads, say nothing either way.
     */
    private fun foreignKey(reply: FailedReply): FailureCause.Provider? {
        if (reply.status != HttpStatus.UNAUTHORIZED || reply.owner == LoginOwner.CLIENT) return null
        val masked = MASKED.findAll(reply.body).map { it.groupValues[1] to it.groupValues[2] }.toList()
        if (masked.isEmpty() || masked.any { (head, tail) -> reply.sent.couldBe(head, tail) }) return null
        return FailureCause.Provider.ServerError(ServerFault.FOREIGN_KEY, ProviderWordsFilter.of(reply.providerMessage))
    }
}

/** A masked key as providers write one everywhere: a visible head, a run of stars, a visible tail. */
private val MASKED = Regex("""([A-Za-z0-9_-]+)\*{4,}([A-Za-z0-9_-]+)""")
