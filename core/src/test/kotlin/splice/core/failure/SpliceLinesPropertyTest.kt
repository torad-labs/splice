// NEW: failure-handling slice 2. Every line a person reads comes from SpliceLines, so its properties are the person's:
// one plain [splice] line of one or two sentences within 240 characters, holding nothing a person cannot use or must
// not see, saying a reset the same way in the line and the trace, in the machine's zone with its abbreviation,
// quoting a provider only where the provider's verdict is the news, and saying Claude Code sends the turn again only
// when the answer is one the client re-sends (final-design.md section 10, the grammar). Every property runs over
// generated leaves, positions, wire answers, provider words, head commands, instants and zones, and the provider words
// are generated from the raw bodies providers send: JSON, URLs, host:port, ISO instants, em dashes, upstream, dotted
// field paths, request ids, masked keys and Claude Code's stop phrases.
package splice.core.failure

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import splice.core.turn.ErrorType
import splice.core.util.LocalTimeText
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.random.Random
import kotlin.reflect.KClass

private const val RUNS = 2_500
private const val MAX_CHARS = 240
private const val SAYS_RESEND = "Claude Code sends this turn again."
private const val COMPACT_TRIGGER = "prompt is too long"

/** What a line must not say once the person has seen the answer begin: that the provider sent nothing. */
private val SENT_NOTHING = listOf("before answering", "before sending anything", "did not start answering")

/** What a line must not say before any of the answer reached the person: that the answer they never saw was cut off,
 *  or stopped in its middle. A provider that began its stream and closed it before its text arrived left them with no
 *  answer at all (slice 2 finding 21: 105 of 120 cut-off runs said "cut off" to a client that had seen no text). */
private val ANSWER_SEEN = listOf("cut off", "mid-answer")

/** Launch commands of the shipped heads, and the ones operators named (final-design.md section 10, subject). */
private val HEADS = listOf(
    "claude-muse", "claudex", "claudeor", "claude-glml53", "claude-deepseek", "claude-kimi", "claude-splice",
    "claude-openrouter", "claude-grok",
)
private val LOGINS = listOf(null, "claudex login", "claude-muse login", "splice key set OPENROUTER_API_KEY")
private val PROVIDERS = listOf(null, "DeepSeek", "xAI", "Meta", "Anthropic", "OpenRouter")
private val MODELS = listOf("glm-5.3", "gpt-5.6", "kimi-k2-thinking", "deepseek-v4", "claude-opus-5", "qwen3:32b")
private val ZONES = listOf(
    "America/Chicago", "UTC", "Europe/Berlin", "Asia/Tokyo", "America/New_York", "Australia/Sydney", "Asia/Kolkata",
    "America/Sao_Paulo", "Pacific/Auckland",
).map(ZoneId::of)
private val STATUSES = listOf(null, 400, 401, 403, 404, 408, 413, 429, 502, 503, 529)

/** Where a provider tells an account's owner to act, and the logins a pool names such an account by. */
private val OWNER_PLACES = listOf("claude.ai", "console.anthropic.com", "platform.openai.com")
private val BLOCKED_LOGINS = listOf(null, "kestrel", "work", "max-plan")

/** Budget limits as splice spells an amount (ApiCostText.limit), which is what a Decline.Budget carries. */
private val DOLLARS = listOf("$20.00", "$1.50", "$1,234.56")

/** Plain sentences a provider writes, each long and particular enough that finding it in a line means it was quoted. */
private val PLAIN = listOf(
    "Your organization has no remaining prepaid credit",
    "The selected model is not available for this account tier",
    "This request was stopped by the content moderation system",
    "Your subscription does not include access to this model",
    "Extra inputs are not permitted on the tool definitions",
    "The model produced output that violated the usage policy",
    "Invalid value: the tool name must be shorter than this",
)

private val STOP_PHRASES = listOf(
    "service_spend_limit_reached",
    "exceeded_limit",
    "credits_required",
    "usage credits are required",
    "extra usage is required",
    "out_of_credits",
)

/** What no line may hold (the grammar's never list), each with the name a failure reports. */
private val NEVER: List<Pair<String, Regex>> = listOf(
    "an internal code" to Regex("""\[SPLICE-"""),
    "upstream" to Regex("""(?i)\bupstream\b"""),
    "Reason:" to Regex("""Reason:"""),
    "attempt" to Regex("""(?i)\battempt"""),
    "a count of tries" to Regex("""(?i)\b\d+\s*(?:x|times|tries|retries)\b|\b\d+/\d+\b"""),
    "a status or items dump" to Regex("""status=|items=\["""),
    "braces" to Regex("""[{}]"""),
    "a host" to Regex("""(?i)\b(?:(?=[a-z0-9-]*[a-z])[a-z0-9-]+\.)+[a-z]{2,24}\b"""),
    "a host and port" to Regex("""(?i)\blocalhost\b|\b[a-z0-9-]*[a-z][a-z0-9-]*:\d{2,5}\b"""),
    "a URL" to Regex("""://|\bwww\."""),
    "an ISO instant" to Regex("""\d{4}-\d{2}-\d{2}"""),
    "a field path" to Regex("""\b[A-Za-z_]\w*(?:\.\w+)*\.\d+\.\w+|\b[A-Za-z_]\w*(?:\.[A-Za-z_]\w*){2,}\b"""),
    "an em dash" to Regex("—"),
    "the word log" to Regex("""(?i)\blog\b"""),
    "a request id" to Regex("""(?i)request[ _-]?id|\b[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}\b"""),
    "a key" to Regex("""\*{4,}|\bsk-|[A-Za-z0-9]{24,}"""),
    "a stop phrase" to Regex(STOP_PHRASES.joinToString("|", prefix = "(?i)") { Regex.escape(it) }),
)

/** The leaves whose provider words a line may quote (the grammar's quote rule). */
private val QUOTED: Set<KClass<out FailureCause>> = setOf(
    FailureCause.Provider.Refused::class,
    FailureCause.Provider.Rejected::class,
    FailureCause.Provider.Forbidden::class,
    FailureCause.Provider.NeedsPayment::class,
    FailureCause.Provider.Unrecognized::class,
)

/** A provider's raw words, and the fragments of a secret they carry that no line may show. */
private data class Raw(val text: String, val secrets: List<String>)

/** A generated ending: what SpliceLines is asked to word. */
private data class LineCase(val cause: FailureCause, val at: Position, val answer: WireAnswer, val facts: LineFacts)

private fun <T> Random.pick(from: List<T>): T = from[nextInt(from.size)]

private fun Random.alnum(n: Int): String {
    val chars = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"
    return (1..n).map { chars[nextInt(chars.length)] }.joinToString("")
}

private fun Random.hex(n: Int): String = (1..n).map { "0123456789abcdef"[nextInt(16)] }.joinToString("")

/** What a provider sends, in the shapes the grammar names: a URL, a host and port, an ISO instant, an em dash. */
private fun Random.raw(): Raw {
    val plain = "${pick(PLAIN)}."
    return when (nextInt(12)) {
        0 -> Raw("""{"error":{"message":"$plain","type":"invalid_request_error"}}""", emptyList())
        1 -> Raw("$plain Add credits at https://billing.example.com/top-up?ref=${alnum(6)} now.", emptyList())
        2 -> Raw("$plain The gateway at api.provider.io:8443 answered instead.", emptyList())
        3 -> Raw("$plain Your usage window resets at 2026-10-26T05:25:35Z.", emptyList())
        4 -> Raw("${pick(PLAIN)} — contact your administrator.", emptyList())
        5 -> Raw("The upstream server returned an error. $plain", emptyList())
        else -> rawTail(plain, nextInt(6))
    }
}

/** The rest of the shapes: a field path, a request id, a masked key, a stop phrase, advice to retry, plain words. */
private fun Random.rawTail(plain: String, which: Int): Raw {
    val keyHead = "sk-test${alnum(4)}"
    val keyTail = alnum(4)
    return when (which) {
        0 -> Raw("$plain Check messages.${nextInt(900)}.content.${nextInt(4)}.text first.", emptyList())
        1 -> Raw("${pick(PLAIN)} (request_id: ${hex(8)}-${hex(4)}-${hex(4)}-${hex(4)}-${hex(12)}).", emptyList())
        2 -> Raw("Incorrect API key provided: $keyHead****************$keyTail.", listOf(keyHead, keyTail))
        3 -> Raw("$plain Reason code ${pick(STOP_PHRASES)} came back.", emptyList())
        4 -> Raw("$plain Please retry later.", emptyList())
        else -> Raw(plain, emptyList())
    }
}

private fun Random.instant(): Instant = Instant.ofEpochSecond(1_767_225_600L + nextLong(63_072_000L))

private fun Random.lift(now: Instant): Lift =
    if (nextInt(3) == 0) {
        Lift.Unstated
    } else {
        Lift.At(now.plusSeconds(nextLong(864_000L)), nextBoolean(), pick(LiftSource.entries))
    }

/** The leaves a provider reports about the turn's fate: a limit, a payment, a load, a fault, a size, a login. */
private fun Random.providerCause(now: Instant, said: ProviderWords?): FailureCause.Provider = when (nextInt(13)) {
    0 -> FailureCause.Provider.Limited(lift(now), pick(LimitWindow.entries + null), said)
    1 -> FailureCause.Provider.Overloaded(lift(now), nextBoolean(), said)
    2 -> FailureCause.Provider.ServerError(pick(ServerFault.entries), said)
    3 -> FailureCause.Provider.NeedsPayment(lift(now), nextBoolean(), said)
    4 -> FailureCause.Provider.Forbidden(said, block().takeIf { nextBoolean() })
    5 -> FailureCause.Provider.AuthRejected(pick(LoginOwner.entries), said)
    6 -> FailureCause.Provider.TooLong(pick(listOf(null, 131_072L, 262_144L)), nextBoolean(), said)
    else -> providerVerdict(nextInt(6), said)
}

/** An account its provider refuses until its owner acts: the step, where the owner takes it, and the login it met. */
private fun Random.block(): AccountBlock =
    AccountBlock(pick(OwnerStep.entries), pick(OWNER_PLACES), pick(BLOCKED_LOGINS))

/** The leaves a provider reports about the request itself, and its empty answers. */
private fun Random.providerVerdict(which: Int, said: ProviderWords?): FailureCause.Provider = when (which) {
    0 -> FailureCause.Provider.Rejected(nextBoolean(), said)
    1 -> FailureCause.Provider.ModelMissing(pick(MODELS), said)
    2 -> FailureCause.Provider.Refused(pick(RefusedBy.entries), said)
    3 -> FailureCause.Provider.Empty(nextBoolean(), said, loop().takeIf { nextBoolean() })
    4 -> FailureCause.Provider.ToolTear(nextBoolean(), nextBoolean(), said)
    else -> FailureCause.Provider.Unrecognized(nextBoolean(), said)
}

/** A run of empty reasoning splice ended: the bound's own size, a longer one, and the Nov 8 loop's 6.3 hours. */
private fun Random.loop(): ReasoningLoop =
    ReasoningLoop(pick(listOf(100, 140, 6_715)), pick(listOf(600_000L, 1_260_000L, 22_680_000L)))

private fun Random.pathCause(): FailureCause.Path = when (nextInt(3)) {
    0 -> FailureCause.Path.Unreachable(pick(Unreach.entries), nextBoolean())
    1 -> FailureCause.Path.Torn(pick(Tear.entries), nextBoolean())
    else -> FailureCause.Path.Stalled(pick(Stall.entries))
}

private fun Random.decline(now: Instant): Decline = pick(
    listOf(
        Decline.TooLarge(pick(listOf(null, 56_623_104L, 33_554_433L, 9_000_000L)), 33_554_432L),
        Decline.HeapBusy,
        Decline.Budget(limit = pick(DOLLARS), resetsAt = now.plusSeconds(nextLong(86_400L))),
        Decline.Preflight(pick(PreflightKind.entries), windowTokens = pick(listOf(131_072L, 262_144L))),
        Decline.Preflight(PreflightKind.COMPACT_OVERFLOW, 131_072L, CompactionFit(140_000L, 131_072L, 4_096L)),
        Decline.BadBody(readBytes = 12L, declaredBytes = pick(listOf(null, 12L, 40L))),
        Decline.ReadTimeout,
        Decline.UnknownModel(pick(MODELS)),
        Decline.ForeignHost,
        Decline.Unfit(weight = pick(listOf(212_992L, 96_468_992L)), limit = pick(listOf(131_072L, 67_108_864L))),
        Decline.BadLocalKey,
        Decline.SpliceKeyAsLogin(
            pick(
                listOf(
                    emptyList(),
                    listOf("ANTHROPIC_API_KEY"),
                    listOf("ANTHROPIC_AUTH_TOKEN", "ANTHROPIC_CUSTOM_HEADERS"),
                    listOf("ANTHROPIC_AUTH_TOKEN", "ANTHROPIC_API_KEY", "ANTHROPIC_CUSTOM_HEADERS"),
                ),
            ),
        ),
        Decline.LivenessProbe,
        Decline.NoSharedLogin,
        Decline.Untranslatable(pick(RequestFeature.entries)),
    ),
)

/** The leaves splice decides before or around a provider: a login, capacity, a refusal, a budget, a spent hold. */
private fun Random.spliceCause(now: Instant, said: ProviderWords?): FailureCause.Splice = when (nextInt(9)) {
    0 -> FailureCause.Splice.NoLogin(pick(LOGINS))
    1 -> FailureCause.Splice.AtCapacity(pick(listOf(1, 14, 100)))
    2 -> FailureCause.Splice.Declined(decline(now))
    3 -> FailureCause.Splice.TurnBudgetSpent(pick(listOf(900_000L, 1_800_000L, 45_000L)), nextBoolean())
    4 -> FailureCause.Splice.HoldOutlasted(pick(Outlast.entries), providerCause(now, said), maybeReset(now))
    else -> spliceStop(nextInt(4))
}

/** A next stated reset, or none. */
private fun Random.maybeReset(now: Instant): Instant? =
    if (nextBoolean()) null else now.plusSeconds(nextLong(864_000L))

/** The leaves that stop a turn inside splice. */
private fun Random.spliceStop(which: Int): FailureCause.Splice = when (which) {
    0 -> FailureCause.Splice.CompactionUnfinished
    1 -> FailureCause.Splice.Stopped(pick(StoppedBy.entries))
    2 -> FailureCause.Splice.Protocol(pick(ProtocolFault.entries))
    else -> FailureCause.Splice.Internal(nextBoolean(), nextBoolean())
}

private fun Random.cause(now: Instant, said: ProviderWords?): FailureCause = when (nextInt(3)) {
    0 -> providerCause(now, said)
    1 -> pathCause()
    else -> spliceCause(now, said)
}

private fun Random.facts(now: Instant): LineFacts = LineFacts(
    head = pick(HEADS),
    loginCommand = pick(LOGINS),
    providerName = pick(PROVIDERS),
    local = nextBoolean(),
    request = RequestFacts(
        compaction = nextInt(4) == 0,
        firstExchange = nextInt(4) == 0,
        compactionFit = CompactionFit(268_000L, 262_144L, 4_096L),
    ),
    now = now,
)

/** The answer ClientWire gives, or any answer at all: a line must be right about whichever it is handed. */
private fun Random.answer(cause: FailureCause, at: Position): WireAnswer =
    if (nextBoolean()) {
        ClientWire.answer(cause, at)
    } else {
        WireAnswer(pick(STATUSES), pick(ErrorType.entries), pick(listOf(null, true, false)))
    }

private fun Random.case(now: Instant, said: ProviderWords?): LineCase {
    val cause = cause(now, said)
    val at = Position(pick(Moment.entries), nextBoolean())
    return LineCase(cause, at, answer(cause, at), facts(now))
}

private fun Random.recovery(): Recovery = when (nextInt(4)) {
    0 -> Recovery.RetryIn(pick(listOf(0L, 400L, 15_000L, 60_000L, 600_000L, 3_600_000L, 7_728_000L)))
    1 -> Recovery.Resume
    2 -> Recovery.AskAgain
    else -> Recovery.OtherLogin
}

/** The leaves the client may send again on today's wire: family R (section 11), with the limit and payment endings
 *  slices 2 to 4 still answer that way (the interim lines). HoldOutlasted's line is the held cause's (slice 5). */
private fun resendable(cause: FailureCause): Boolean? = when (cause) {
    is FailureCause.Provider.Limited -> resendableLimit(cause)
    // A run of empty reasoning splice ended is the person's to send again, never the client's.
    is FailureCause.Provider ->
        (cause::class in RESENDABLE_PROVIDER && (cause as? FailureCause.Provider.Empty)?.loop == null) ||
            (cause is FailureCause.Provider.Unrecognized && !cause.clientError)
    is FailureCause.Path -> resendablePath(cause)
    is FailureCause.Splice.HoldOutlasted -> null
    is FailureCause.Splice -> resendableSplice(cause)
}

// custom-provider (cp-tls): a certificate no root trusts meets the same refusal on every re-send.
private fun resendablePath(cause: FailureCause.Path): Boolean =
    cause !is FailureCause.Path.Unreachable || cause.why != Unreach.UNTRUSTED

private fun resendableLimit(cause: FailureCause.Provider.Limited): Boolean =
    cause.window != LimitWindow.BILLING_CYCLE && (cause.lift !is Lift.Unstated || cause.window == null)

private val RESENDABLE_PROVIDER: Set<KClass<out FailureCause>> = setOf(
    FailureCause.Provider.Limited::class,
    FailureCause.Provider.Overloaded::class,
    FailureCause.Provider.ServerError::class,
    FailureCause.Provider.Empty::class,
    FailureCause.Provider.ToolTear::class,
)

private fun resendableSplice(cause: FailureCause.Splice): Boolean = when (cause) {
    is FailureCause.Splice.Declined -> cause.why == Decline.HeapBusy || cause.why == Decline.ReadTimeout
    is FailureCause.Splice.Stopped -> cause.by == StoppedBy.RESTART || cause.by == StoppedBy.HEAD_STOPPING
    is FailureCause.Splice.Protocol -> cause.fault == ProtocolFault.CODE_MODE_START
    is FailureCause.Splice.NoLogin -> false
    is FailureCause.Splice.AtCapacity, is FailureCause.Splice.TurnBudgetSpent, is FailureCause.Splice.HoldOutlasted,
    FailureCause.Splice.CompactionUnfinished, is FailureCause.Splice.Internal,
    -> true
}

/** Whether the line lets Claude Code compact a later turn or shorten the compaction it already tried. */
private fun compacts(cause: FailureCause, request: RequestFacts): Boolean =
    if (cause is FailureCause.Provider.TooLong) {
        !request.firstExchange
    } else {
        val preflight = (cause as? FailureCause.Splice.Declined)?.why as? Decline.Preflight
        preflight?.kind == PreflightKind.COMPACTABLE || preflight?.compactionFit != null
    }

/** The one-line, one-or-two-sentence, nothing-unusable properties every line keeps, whatever wrote it. A sentence's
 *  subject is a capital, the head's command, splice, or the provider as the provider spells itself: "xAI did not accept
 *  this session's login" opens with a name, not with our words (section 10, subject and provider). [place] is the one
 *  host a line may hold: where its provider told an account's owner to act, which the person goes to (Oct 27, the
 *  updated terms a Claude account accepts in claude.ai). */
private fun assertReadable(
    line: SpliceLine,
    facts: LineFacts,
    secrets: List<String>,
    about: String,
    place: String? = null,
) {
    val text = line.text
    assertTrue(text.startsWith(SPLICE_PREFIX), "opens with the prefix: $about -> $text")
    assertTrue(text.length <= MAX_CHARS, "${text.length} characters: $about -> $text")
    assertFalse(text.contains('\n') || text.contains('\r'), "one line: $about -> $text")
    assertTrue(text.endsWith("."), "ends a sentence: $about -> $text")
    val sentences = line.sentence.split(Regex("""(?<=[.!?])\s+"""))
    assertTrue(sentences.size in 1..2, "${sentences.size} sentences: $about -> $text")
    val names = listOfNotNull(facts.head, facts.providerName, "splice")
    sentences.forEach { sentence ->
        val opens = sentence.first().isUpperCase() || names.any(sentence::startsWith)
        assertTrue(opens, "a sentence opens with a capital, the head, splice or the provider: $about -> $text")
    }
    assertTrue(Regex(": ").findAll(text).count() <= 1, "at most one colon: $about -> $text")
    val shown = place?.let { text.replace(it, "") } ?: text
    NEVER.forEach { (what, rule) -> assertFalse(rule.containsMatchIn(shown), "holds $what: $about -> $text") }
    secrets.forEach { assertFalse(it in text, "holds a fragment of a key, $it: $about -> $text") }
}

class SpliceLinesPropertyTest {
    @Test
    fun `an unstated billing-cycle limit quotes its words and says no resend`() {
        val said = requireNotNull(
            ProviderWordsFilter.of("You've reached your monthly usage limit for this billing cycle"),
        )
        val cause = FailureCause.Provider.Limited(Lift.Unstated, LimitWindow.BILLING_CYCLE, said)
        val at = Position(Moment.BEFORE_COMMIT, streamBegan = false)
        val now = Instant.parse("2026-11-07T12:00:00Z")
        val facts = LineFacts(
            head = "claude-kimi",
            loginCommand = null,
            providerName = "Kimi",
            local = false,
            request = RequestFacts(compaction = false, firstExchange = false),
            now = now,
        )
        val answer = ClientWire.answer(cause, at)
        val text = SpliceLines(LocalTimeText(ZoneId.of("UTC"))).ending(cause, at, answer, facts).text

        assertFalse(answer.clientResends, "an unstated billing-cycle limit is terminal")
        assertFalse(SAYS_RESEND in text, text)
        assertTrue(said.text in text, text)
    }

    /** Nov 8: a claudex turn streamed nothing but empty reasoning for 6.3 hours and ended "claudex stayed overloaded".
     *  The line now says what the model did, for how long, and what the person can do. */
    @Test
    fun `a run of empty reasoning says what the model did and what to do`() {
        val cause = FailureCause.Provider.Empty(reasoningOnly = true, loop = ReasoningLoop(140, 610_000L))
        val at = Position(Moment.MID_CONTENT, streamBegan = true)
        val facts = LineFacts(
            head = "claudex",
            loginCommand = "claudex login",
            providerName = null,
            local = false,
            request = RequestFacts(compaction = false, firstExchange = false),
            now = Instant.parse("2026-11-08T22:07:00Z"),
        )
        val text = SpliceLines(LocalTimeText(ZoneId.of("UTC")))
            .ending(cause, at, ClientWire.answer(cause, at), facts).text

        assertTrue(
            "claudex's model returned 140 empty reasoning steps over 10 minutes with no text or tool call, " +
                "so splice ended this turn" in text,
            text,
        )
        assertTrue("Send the message again, or ask for a smaller step." in text, text)
        assertFalse("overloaded" in text, text)
    }

    @Test
    fun `a planned socket rotation past its count names the provider's hourly close, not an overload`() {
        val cause = FailureCause.Path.Torn(Tear.ROTATED, toolOpen = false)
        val at = Position(Moment.MID_CONTENT, streamBegan = true)
        val facts = LineFacts(
            head = "claudex",
            loginCommand = null,
            providerName = null,
            local = false,
            request = RequestFacts(compaction = false, firstExchange = false),
            now = Instant.parse("2026-11-08T22:07:00Z"),
        )
        val text = SpliceLines(LocalTimeText(ZoneId.of("UTC")))
            .ending(cause, at, ClientWire.answer(cause, at), facts).text

        assertTrue("claudex's provider closed its connection at its hourly limit" in text, text)
        assertFalse("overloaded" in text, text)
    }

    @Test
    fun `pooled handed-over limits name the spent window when known and fall back cleanly when absent`() {
        val now = Instant.parse("2026-11-08T12:00:00Z")
        val reset = now.plusSeconds(7_200L)
        val lines = SpliceLines(LocalTimeText(ZoneId.of("UTC")))
        val facts = LineFacts(
            head = "anthropic",
            loginCommand = null,
            providerName = "Anthropic",
            local = false,
            request = RequestFacts(compaction = false, firstExchange = false, otherLogin = true),
            now = now,
        )
        val at = Position(Moment.BEFORE_COMMIT, streamBegan = false)

        fun handedOver(window: LimitWindow?): String {
            val limited = FailureCause.Provider.Limited(Lift.At(reset, true, LiftSource.RESET_HEADER), window)
            val cause = FailureCause.Splice.HoldOutlasted(Outlast.WALL, limited, reset)
            val answer = ClientWire.answer(cause, at, otherLogin = true)
            return lines.ending(cause, at, answer, facts).text
        }

        val weekly = handedOver(LimitWindow.WEEKLY)
        assertTrue(
            "Every anthropic login is at its usage limit; the first reached its weekly limit, until " in weekly,
            weekly,
        )
        assertFalse("Every anthropic login reached its weekly limit" in weekly, weekly)
        assertTrue("Claude Code checks again in 30 seconds" in weekly, weekly)

        val fiveHour = handedOver(LimitWindow.FIVE_HOUR)
        assertTrue(
            "Every anthropic login is at its usage limit; the first reached its 5-hour limit, until " in fiveHour,
            fiveHour,
        )
        assertFalse("Every anthropic login reached its 5-hour limit" in fiveHour, fiveHour)
        assertTrue("Claude Code checks again in 30 seconds" in fiveHour, fiveHour)

        val unwindowed = handedOver(null)
        assertTrue("Every anthropic login is at its usage limit, the first until " in unwindowed, unwindowed)
    }

    @Test
    fun `every line is one splice line of one or two sentences within 240 characters`() {
        forEveryLine(seed = 1) { line, facts, _, about, place ->
            assertReadable(line, facts, emptyList(), about, place)
        }
    }

    @Test
    fun `no line holds a code, a count of tries, a host, a URL, an instant, a path, an id, a key or a stop phrase`() {
        forEveryLine(seed = 2) { line, facts, secrets, about, place ->
            assertReadable(line, facts, secrets, about, place)
        }
    }

    @Test
    fun `a reset reads the same in the line and the trace, in the machine's zone with its abbreviation`() {
        val random = Random(3)
        repeat(RUNS) {
            val zone = random.pick(ZONES)
            val lines = SpliceLines(LocalTimeText(zone))
            val now = random.instant()
            val reset = now.plusSeconds(random.nextLong(864_000L))
            val window = random.pick(LimitWindow.entries.filterNot { it == LimitWindow.BILLING_CYCLE } + null)
            val cause = FailureCause.Provider.Limited(Lift.At(reset, random.nextBoolean(), LiftSource.BODY), window)
            val at = Position(random.pick(Moment.entries), random.nextBoolean())
            val facts = random.facts(now)

            val line = lines.ending(cause, at, random.answer(cause, at), facts)

            val said = LocalTimeText(zone).at(reset.epochSecond)
            val abbreviation = DateTimeFormatter.ofPattern("zzz", Locale.US).withZone(zone).format(reset)
            assertTrue(said.endsWith(" $abbreviation"), said)
            assertTrue(said in line.text, "the line says the reset as $said: ${line.text}")
            assertTrue(said in line.sentence, "the trace says the reset as $said: ${line.sentence}")
            assertEquals(line.text, SPLICE_PREFIX + line.sentence)
        }
    }

    @Test
    fun `a wait of an hour or more reads as a clock time in the machine's zone`() {
        val random = Random(4)
        repeat(RUNS) {
            val zone = random.pick(ZONES)
            val now = random.instant()
            val waitMs = 3_600_000L + random.nextLong(86_400_000L)
            val facts = random.facts(now)
            val cause = random.cause(now, null)

            val line = SpliceLines(LocalTimeText(zone)).waiting(WaitLine(cause, Recovery.RetryIn(waitMs)), facts)

            val resumes = LocalTimeText(zone).at(now.plusMillis(waitMs).epochSecond)
            assertTrue(resumes in line.text, "tries again at $resumes: ${line.text}")
        }
    }

    @Test
    fun `provider words appear only in verdict, payment and terminal-limit lines`() {
        val random = Random(5)
        val lines = SpliceLines(LocalTimeText(ZoneId.of("America/Chicago")))
        repeat(RUNS) {
            val now = random.instant()
            val words = ProviderWordsFilter.of("${random.pick(PLAIN)}.")
            val case = random.case(now, words)
            val spoken = words?.text?.removeSuffix(".").orEmpty()

            val line = lines.ending(case.cause, case.at, case.answer, case.facts)

            // A block's line says its step in splice's words, so it quotes nobody either.
            val blocked = (case.cause as? FailureCause.Provider.Forbidden)?.block != null
            val limited = case.cause as? FailureCause.Provider.Limited
            val quotes = (case.cause::class in QUOTED && !blocked) || limited?.isExhausted == true
            // A hold that ended over a payment refusal may say that refusal's payment line, which quotes it.
            val payment = (case.cause as? FailureCause.Splice.HoldOutlasted)?.held is FailureCause.Provider.NeedsPayment
            if (!quotes && !payment) assertFalse(spoken in line.text, "quoted by a ${case.cause}: ${line.text}")
            val subscription = (case.cause as? FailureCause.Provider.NeedsPayment)?.subscription == true
            if (quotes && !subscription) assertTrue(spoken in line.text, "${case.cause} quotes its words: ${line.text}")
            val wait = lines.waiting(WaitLine(case.cause, random.recovery()), case.facts)
            assertFalse(spoken in wait.text, "a wait line quotes nobody: ${wait.text}")
        }
    }

    @Test
    fun `a line about an account its owner must act on names whose it is, the step and where it is taken`() {
        val random = Random(12)
        val lines = SpliceLines(LocalTimeText(ZoneId.of("America/Chicago")))
        repeat(RUNS) {
            val block = random.block()
            val cause = FailureCause.Provider.Forbidden(ProviderWordsFilter.of("${random.pick(PLAIN)}."), block)
            val at = Position(random.pick(Moment.entries), random.nextBoolean())
            val facts = random.facts(random.instant())

            val line = lines.ending(cause, at, ClientWire.answer(cause, at), facts).text

            // Oct 27: Anthropic refused a Claude account until its owner accepted updated terms, and every line said
            // the request was rejected as sent, which no one could act on.
            val whose = block.login?.let { "${facts.head}'s login $it" } ?: "${facts.head}'s account"
            assertTrue(whose in line, "names whose account: $line")
            val terms = facts.providerName?.let { "$it's updated terms" } ?: "updated terms"
            val step = when (block.step) {
                OwnerStep.ACCEPT_TERMS -> "accepts $terms"
                OwnerStep.ALLOW_SUBSCRIPTION_ACCESS -> "its organization allows subscription access"
                OwnerStep.CHANGE_PLAN -> "has no access on its current plan"
                OwnerStep.ADD_CREDIT -> "Add credit"
            }
            assertTrue(step in line, "names the step its owner takes: $line")
            assertTrue("in ${block.where} " in line, "names where its owner takes it: $line")
            assertFalse("rejected" in line, "the request is not what the provider refused: $line")
            assertFalse(SAYS_RESEND in line, "no re-send changes the account: $line")
        }
    }

    @Test
    fun `an R line says Claude Code sends the turn again only when its answer is one the client re-sends`() {
        val random = Random(6)
        val lines = SpliceLines(LocalTimeText(ZoneId.of("America/Chicago")))
        repeat(RUNS * 2) {
            val case = random.case(random.instant(), null)

            val line = lines.ending(case.cause, case.at, case.answer, case.facts)

            val says = SAYS_RESEND in line.text
            val about = "${case.cause} at ${case.at}, ${case.answer}"
            if (says) assertTrue(case.answer.clientResends, "says the client re-sends, which it does not: $about")
            when (resendable(case.cause)) {
                true -> if (case.answer.clientResends) assertTrue(says, "an R line names the re-send: $about")
                false -> assertFalse(says, "a line that stops promises no re-send: $about -> ${line.text}")
                null -> Unit
            }
            val waits = lines.waiting(WaitLine(case.cause, random.recovery()), case.facts)
            assertFalse(SAYS_RESEND in waits.text, "a wait line is the turn's own retry: ${waits.text}")
        }
    }

    @Test
    fun `only a compactable turn or a compaction that can be shortened says the prompt is too long`() {
        val random = Random(7)
        val lines = SpliceLines(LocalTimeText(ZoneId.of("America/Chicago")))
        repeat(RUNS * 2) {
            val case = random.case(random.instant(), null)

            val line = lines.ending(case.cause, case.at, case.answer, case.facts)

            assertEquals(
                compacts(case.cause, case.facts.request),
                COMPACT_TRIGGER in line.text,
                "${case.cause}, ${case.facts.request} -> ${line.text}",
            )
        }
    }

    @Test
    fun `a line said once the answer began never says the provider sent nothing`() {
        val random = Random(8)
        val lines = SpliceLines(LocalTimeText(ZoneId.of("America/Chicago")))
        val answering = Position(Moment.MID_CONTENT, streamBegan = true)
        repeat(RUNS * 2) {
            val now = random.instant()
            val cause = random.cause(now, null)
            val facts = random.facts(now)

            val ending = lines.ending(cause, answering, random.answer(cause, answering), facts)
            val resumes = lines.waiting(WaitLine(cause, Recovery.Resume), facts)

            listOf(ending, resumes).forEach { line ->
                SENT_NOTHING.forEach { said ->
                    assertFalse(said in line.text, "$cause after the answer began says \"$said\": ${line.text}")
                }
            }
        }
    }

    @Test
    fun `a path line said before any of the answer reached the client never says the answer was cut off`() {
        val random = Random(11)
        val lines = SpliceLines(LocalTimeText(ZoneId.of("America/Chicago")))
        val retries = listOf(Recovery.RetryIn(15_000L), Recovery.AskAgain, Recovery.OtherLogin)
        repeat(RUNS * 2) {
            val now = random.instant()
            val cause = random.pathCause()
            val facts = random.facts(now)
            val unseen = Position(random.pick(Moment.entries - Moment.MID_CONTENT), random.nextBoolean())

            val ending = lines.ending(cause, unseen, random.answer(cause, unseen), facts)
            val retried = lines.waiting(WaitLine(cause, random.pick(retries)), facts)

            listOf(ending, retried).forEach { line ->
                ANSWER_SEEN.forEach { said ->
                    assertFalse(said in line.text, "$cause at $unseen says \"$said\": ${line.text}")
                }
            }
        }
    }

    @Test
    fun `a size or a limit under a kilobyte is said in bytes, as it is`() {
        val random = Random(9)
        val lines = SpliceLines(LocalTimeText(ZoneId.of("America/Chicago")))
        val atAdmission = Position(Moment.ADMISSION, streamBegan = false)
        repeat(RUNS) {
            val limit = 1L + random.nextLong(1_022L)
            val bytes = random.pick(listOf(null, limit + 1L + random.nextLong(1_023L - limit)))
            val cause = FailureCause.Splice.Declined(Decline.TooLarge(bytes, limit))
            val facts = random.facts(random.instant())
            val said = lines.ending(cause, atAdmission, ClientWire.answer(cause, atAdmission), facts)
            assertTrue("the ${inBytes(limit)} splice accepts" in said.text, "a $limit-byte limit: ${said.text}")
            bytes?.let { assertTrue("is ${inBytes(it)}, more than" in said.text, "a $it-byte request: ${said.text}") }
        }
    }

    @Test
    fun `a request is said to have arrived incomplete only when fewer bytes arrived than it declared`() {
        val random = Random(10)
        val lines = SpliceLines(LocalTimeText(ZoneId.of("America/Chicago")))
        val atAdmission = Position(Moment.ADMISSION, streamBegan = false)
        repeat(RUNS) {
            val read = random.nextLong(1_000_000L)
            val declared = random.pick(listOf(null, read, read + 1L + random.nextLong(1_000_000L), read / 2))
            val cause = FailureCause.Splice.Declined(Decline.BadBody(read, declared))
            val facts = random.facts(random.instant())
            val said = lines.ending(cause, atAdmission, ClientWire.answer(cause, atAdmission), facts)
            val short = declared != null && read < declared
            assertEquals(short, "incomplete" in said.text, "$read bytes read of $declared declared: ${said.text}")
        }
    }

    private fun inBytes(n: Long): String = if (n == 1L) "1 byte" else "$n bytes"

    /** Runs [check] over endings, wait lines, quiet lines and notes built from generated inputs, with the place a line
     *  about an account its owner must act on names (assertReadable). */
    private fun forEveryLine(seed: Int, check: (SpliceLine, LineFacts, List<String>, String, String?) -> Unit) {
        val random = Random(seed)
        repeat(RUNS) {
            val lines = SpliceLines(LocalTimeText(random.pick(ZONES)))
            val now = random.instant()
            val raw = random.raw()
            val case = random.case(now, ProviderWordsFilter.of(raw.text))
            val facts = case.facts
            val about = "${case.cause} at ${case.at}, ${case.answer}, $facts"
            val place = (case.cause as? FailureCause.Provider.Forbidden)?.block?.where
            check(lines.ending(case.cause, case.at, case.answer, facts), facts, raw.secrets, about, place)
            val wait = WaitLine(case.cause, random.recovery())
            check(lines.waiting(wait, facts), facts, raw.secrets, "$wait, $facts", place)
            val quiet = QuietTurn(random.nextLong(7_200_000L), random.nextBoolean(), random.nextBoolean())
            check(lines.quiet(quiet, facts), facts, raw.secrets, "$quiet", null)
            check(lines.note(SessionNote.NEW_LOGIN, facts), facts, raw.secrets, "a note", null)
        }
    }
}
